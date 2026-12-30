package dev.cathode.bridge.mirror

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import dev.cathode.bridge.model.MirrorStartResponseDto
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Manages at most one active TV→PC `MediaProjection` + hardware `MediaCodec` encoder session.
 *
 * Accepts a single authenticated TCP `SocketChannel` from the Blood relay, echoes `KIND_PING`
 * immediately even while waiting for user consent on the TV, and writes `CMIR` headers +
 * direct `MediaCodec` output buffers with a single gathering `channel.write(arrayOf(hdr, out))`.
 */
object TvMirrorSessionManager {
    private const val TAG = "TvMirrorSession"
    private const val ACCEPT_TIMEOUT_MS = 15_000L
    private const val CONSENT_TIMEOUT_SECONDS = 35L
    private const val OUTPUT_TIMEOUT_US = 10_000L
    private const val SEND_BUFFER_BYTES = 2 * 1024 * 1024
    private const val RECEIVE_BUFFER_BYTES = 64 * 1024
    private const val DISCARD_BUF_BYTES = 4096

    private val secureRandom = SecureRandom()
    private val stateLock = Any()

    private var activeSession: Session? = null
    private var nextSessionId = 100L

    private class Session(
        val id: Long,
        val config: ValidatedMirrorTvStart,
        val token: String,
        val serverChannel: ServerSocketChannel,
        val densityDpi: Int,
    ) {
        val stopping = AtomicBoolean(false)
        val consentLatch = CountDownLatch(1)
        val consentDenied = AtomicBoolean(false)
        val txLock = Any()
        val codecRwLock = ReentrantReadWriteLock()
        val framesSent = AtomicLong(0L)
        val headerDirect: ByteBuffer = ByteBuffer.allocateDirect(MirrorProtocol.HEADER_BYTES)
        val headerScratch = ByteArray(MirrorProtocol.HEADER_BYTES)

        @Volatile
        var acceptSelector: Selector? = null

        @Volatile
        var clientChannel: SocketChannel? = null

        @Volatile
        var projection: MediaProjection? = null

        @Volatile
        var captureService: MirrorCaptureService? = null

        @Volatile
        var virtualDisplay: VirtualDisplay? = null

        @Volatile
        var inputSurface: Surface? = null

        @Volatile
        var encoder: MediaCodec? = null

        @Volatile
        var netThread: Thread? = null

        @Volatile
        var ctrlThread: Thread? = null

        fun sendControl(kind: Int, ptsUs: Long = 0L) {
            val ch = clientChannel ?: return
            synchronized(txLock) {
                try {
                    MirrorProtocol.encodeHeader(kind, 0, ptsUs, 0, headerScratch)
                    headerDirect.clear()
                    headerDirect.put(headerScratch)
                    headerDirect.flip()
                    while (headerDirect.hasRemaining()) {
                        ch.write(headerDirect)
                    }
                } catch (_: IOException) {
                }
            }
        }

        fun sendVideoBuffer(kind: Int, flags: Int, ptsUs: Long, payload: ByteBuffer): Boolean {
            val ch = clientChannel ?: return false
            val payloadLen = payload.remaining()
            if (payloadLen <= 0 || payloadLen > MirrorProtocol.MAX_PAYLOAD_BYTES) return true
            synchronized(txLock) {
                try {
                    MirrorProtocol.encodeHeader(kind, flags, ptsUs, payloadLen, headerScratch)
                    headerDirect.clear()
                    headerDirect.put(headerScratch)
                    headerDirect.flip()
                    val buffers = arrayOf(headerDirect, payload)
                    while (headerDirect.hasRemaining() || payload.hasRemaining()) {
                        val written = ch.write(buffers)
                        if (written < 0) return false
                    }
                    return true
                } catch (_: IOException) {
                    return false
                }
            }
        }

        fun requestSyncFrame() {
            val rl = codecRwLock.readLock()
            rl.lock()
            try {
                val enc = encoder ?: return
                if (stopping.get()) return
                val bundle = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                enc.setParameters(bundle)
            } catch (_: Exception) {
            } finally {
                rl.unlock()
            }
        }
    }

    fun startSession(
        context: Context,
        bindHost: String,
        config: ValidatedMirrorTvStart,
    ): MirrorStartResponseDto {
        MirrorSessionManager.stopSession(notifyRemote = true)
        stopSession(notifyRemote = true)

        val serverChannel = try {
            val addr = InetSocketAddress(InetAddress.getByName(bindHost), 0)
            ServerSocketChannel.open().apply {
                setOption(StandardSocketOptions.SO_REUSEADDR, true)
                bind(addr, 1)
                configureBlocking(false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to bind TV mirror socket on $bindHost: ${e.message}")
            return MirrorStartResponseDto(ok = false, error = "bind_failed")
        }

        val token = generateTokenHex()
        val port = (serverChannel.localAddress as InetSocketAddress).port
        val densityDpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
        val session = synchronized(stateLock) {
            val s = Session(
                id = nextSessionId++,
                config = config,
                token = token,
                serverChannel = serverChannel,
                densityDpi = densityDpi,
            )
            activeSession = s
            s
        }

        try {
            val consentIntent = Intent(context, MirrorConsentActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MirrorConsentActivity.EXTRA_SESSION_ID, session.id)
            }
            context.startActivity(consentIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to launch MirrorConsentActivity: ${e.message}")
            cleanupSession(session, notifyRemote = false)
            return MirrorStartResponseDto(ok = false, error = "consent_launch_failed")
        }

        val netThread = Thread({ runSession(session) }, "cathode-mirror-tv-net").apply {
            isDaemon = true
            start()
        }
        session.netThread = netThread

        Log.i(TAG, "TV mirror session #${session.id} listening on $bindHost:$port (${config.codec} ${config.width}x${config.height}@${config.fps} ${config.bitrateBps}bps)")
        return MirrorStartResponseDto(ok = true, port = port, token = token)
    }

    fun attachProjection(sessionId: Long, projection: MediaProjection, service: MirrorCaptureService) {
        val session = synchronized(stateLock) {
            activeSession?.takeIf { it.id == sessionId && !it.stopping.get() }
        }
        if (session == null) {
            try {
                projection.stop()
            } catch (_: Exception) {
            }
            service.stopCaptureService()
            return
        }
        session.projection = projection
        session.captureService = service
        session.consentLatch.countDown()
    }

    fun onConsentDenied(sessionId: Long) {
        val session = synchronized(stateLock) {
            activeSession?.takeIf { it.id == sessionId }
        } ?: return
        session.consentDenied.set(true)
        session.consentLatch.countDown()
        cleanupSession(session, notifyRemote = true)
    }

    fun stopSession(notifyRemote: Boolean = true): Boolean {
        val session = synchronized(stateLock) {
            activeSession
        } ?: return false
        cleanupSession(session, notifyRemote = notifyRemote)
        return true
    }

    private fun acceptWithTimeout(session: Session, timeoutMs: Long): SocketChannel? {
        val selector = Selector.open()
        session.acceptSelector = selector
        try {
            session.serverChannel.register(selector, SelectionKey.OP_ACCEPT)
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (!session.stopping.get()) {
                val rem = deadline - SystemClock.elapsedRealtime()
                if (rem <= 0L) return null
                selector.select(rem)
                if (session.stopping.get()) return null
                val keys = selector.selectedKeys()
                if (keys.isNotEmpty()) {
                    keys.clear()
                    val accepted = session.serverChannel.accept()
                    if (accepted != null) return accepted
                }
            }
            return null
        } finally {
            session.acceptSelector = null
            try {
                selector.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun readFully(channel: SocketChannel, dst: ByteBuffer) {
        while (dst.hasRemaining()) {
            val n = channel.read(dst)
            if (n < 0) throw EOFException()
        }
    }

    private fun discardBytes(channel: SocketChannel, len: Int, scratch: ByteBuffer) {
        var rem = len
        while (rem > 0) {
            val chunk = minOf(rem, scratch.capacity())
            scratch.clear()
            scratch.limit(chunk)
            readFully(channel, scratch)
            rem -= chunk
        }
    }

    private fun runSession(session: Session) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Exception) {
        }

        var accepted: SocketChannel? = null
        try {
            val ch = acceptWithTimeout(session, ACCEPT_TIMEOUT_MS) ?: run {
                Log.w(TAG, "TV mirror session #${session.id} timed out waiting for relay")
                return
            }
            try {
                session.serverChannel.close()
            } catch (_: IOException) {
            }
            if (session.stopping.get()) {
                try {
                    ch.close()
                } catch (_: IOException) {
                }
                return
            }
            ch.configureBlocking(true)
            try {
                ch.setOption(StandardSocketOptions.TCP_NODELAY, true)
                ch.setOption(StandardSocketOptions.SO_SNDBUF, SEND_BUFFER_BYTES)
                ch.setOption(StandardSocketOptions.SO_RCVBUF, RECEIVE_BUFFER_BYTES)
            } catch (_: Exception) {
            }
            accepted = ch
            session.clientChannel = ch

            val rxHeader = ByteBuffer.allocateDirect(MirrorProtocol.HEADER_BYTES)
            val rxHeaderBytes = ByteArray(MirrorProtocol.HEADER_BYTES)
            rxHeader.clear()
            readFully(ch, rxHeader)
            rxHeader.flip()
            rxHeader.get(rxHeaderBytes)
            val authHeader = MirrorProtocol.parseHeader(rxHeaderBytes)
            if (authHeader == null ||
                authHeader.kind != MirrorProtocol.KIND_SESSION_AUTH ||
                authHeader.payloadLen != MirrorProtocol.AUTH_TOKEN_LEN
            ) {
                Log.w(TAG, "TV mirror session #${session.id} rejected invalid auth frame")
                return
            }
            val tokenBuf = ByteArray(MirrorProtocol.AUTH_TOKEN_LEN)
            readFully(ch, ByteBuffer.wrap(tokenBuf))
            val expectedToken = session.token.toByteArray(Charsets.US_ASCII)
            if (!MessageDigest.isEqual(expectedToken, tokenBuf)) {
                Log.w(TAG, "TV mirror session #${session.id} rejected mismatched auth token")
                return
            }

            // Start control reader immediately so PING->PONG and STOP work while awaiting consent.
            val ctrl = Thread({ runControlReader(session, ch) }, "cathode-mirror-tv-ctrl").apply {
                isDaemon = true
                start()
            }
            session.ctrlThread = ctrl

            if (!session.consentLatch.await(CONSENT_TIMEOUT_SECONDS, TimeUnit.SECONDS) ||
                session.consentDenied.get() ||
                session.stopping.get()
            ) {
                Log.i(TAG, "TV mirror session #${session.id} ended before consent granted")
                return
            }

            val projection = session.projection ?: return
            // Android 14 requires registering a MediaProjection.Callback BEFORE createVirtualDisplay.
            val mainHandler = Handler(Looper.getMainLooper())
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "TV mirror session #${session.id} MediaProjection stopped")
                    cleanupSession(session, notifyRemote = true)
                }
            }, mainHandler)

            val (encoder, encW, encH) = configureEncoder(session.config)
            val inputSurface = encoder.createInputSurface()
            session.inputSurface = inputSurface

            val wl = session.codecRwLock.writeLock()
            wl.lock()
            try {
                if (session.stopping.get()) {
                    try {
                        encoder.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        encoder.release()
                    } catch (_: Exception) {
                    }
                    return
                }
                session.encoder = encoder
            } finally {
                wl.unlock()
            }

            encoder.start()
            val vDisplay = projection.createVirtualDisplay(
                "CathodeMirrorTv",
                encW,
                encH,
                session.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface,
                null,
                mainHandler,
            )
            session.virtualDisplay = vDisplay
            Log.i(TAG, "TV mirror session #${session.id} capturing ${encW}x${encH}@${session.config.fps} via ${encoder.name}")

            runEncoderDrain(session, encoder)
        } catch (_: EOFException) {
            Log.i(TAG, "TV mirror session #${session.id} peer disconnected")
        } catch (e: Exception) {
            if (!session.stopping.get()) {
                Log.w(TAG, "TV mirror session #${session.id} error: ${e.message}")
            }
        } finally {
            try {
                accepted?.close()
            } catch (_: IOException) {
            }
            cleanupSession(session, notifyRemote = false)
        }
    }

    private fun runControlReader(session: Session, channel: SocketChannel) {
        val headerBuf = ByteBuffer.allocateDirect(MirrorProtocol.HEADER_BYTES)
        val headerBytes = ByteArray(MirrorProtocol.HEADER_BYTES)
        val discardBuf = ByteBuffer.allocateDirect(DISCARD_BUF_BYTES)
        try {
            while (!session.stopping.get()) {
                headerBuf.clear()
                readFully(channel, headerBuf)
                headerBuf.flip()
                headerBuf.get(headerBytes)
                val hdr = MirrorProtocol.parseHeader(headerBytes) ?: break
                if (hdr.payloadLen > 0) {
                    discardBytes(channel, hdr.payloadLen, discardBuf)
                }
                when (hdr.kind) {
                    MirrorProtocol.KIND_PING -> session.sendControl(MirrorProtocol.KIND_PONG, hdr.ptsUs)
                    MirrorProtocol.KIND_REQUEST_IDR -> session.requestSyncFrame()
                    MirrorProtocol.KIND_STOP -> {
                        Log.i(TAG, "TV mirror session #${session.id} received STOP")
                        cleanupSession(session, notifyRemote = false)
                        break
                    }
                    else -> Unit
                }
            }
        } catch (_: EOFException) {
            cleanupSession(session, notifyRemote = false)
        } catch (_: IOException) {
            if (!session.stopping.get()) {
                cleanupSession(session, notifyRemote = false)
            }
        }
    }

    private fun configureEncoder(config: ValidatedMirrorTvStart): Triple<MediaCodec, Int, Int> {
        val attempts = linkedSetOf(
            config.width to config.height,
            MirrorTvStartValidator.alignTo16(config.width, MirrorTvStartValidator.MIN_WIDTH, MirrorTvStartValidator.MAX_WIDTH) to
                MirrorTvStartValidator.alignTo16(config.height, MirrorTvStartValidator.MIN_HEIGHT, MirrorTvStartValidator.MAX_HEIGHT),
        )
        var lastError: Exception? = null
        for ((w, h) in attempts) {
            val encoder = MediaCodec.createEncoderByType(config.mimeType)
            try {
                val format = MediaFormat.createVideoFormat(config.mimeType, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_OPERATING_RATE, maxOf(config.fps, 60))
                }
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return Triple(encoder, w, h)
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Encoder configure failed for ${config.mimeType} ${w}x${h}: ${e.message}")
                try {
                    encoder.release()
                } catch (_: Exception) {
                }
            }
        }
        throw lastError ?: IllegalStateException("Failed to configure encoder")
    }

    private fun runEncoderDrain(session: Session, encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        val wireFlags = if (session.config.codec == "hevc") MirrorProtocol.FLAG_CODEC_HEVC else 0
        val rl = session.codecRwLock.readLock()
        while (!session.stopping.get()) {
            rl.lock()
            var outIdx: Int
            var sendOk = true
            try {
                if (session.encoder !== encoder || session.stopping.get()) return
                outIdx = try {
                    encoder.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)
                } catch (e: Exception) {
                    if (!session.stopping.get()) {
                        Log.w(TAG, "dequeueOutputBuffer failed: ${e.message}")
                    }
                    return
                }
                if (outIdx >= 0) {
                    try {
                        val outBuf = encoder.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val kind = when {
                                (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 -> MirrorProtocol.KIND_VIDEO_CONFIG
                                (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 -> MirrorProtocol.KIND_VIDEO_KEYFRAME
                                else -> MirrorProtocol.KIND_VIDEO_DELTA
                            }
                            sendOk = session.sendVideoBuffer(kind, wireFlags, info.presentationTimeUs, outBuf)
                            if (sendOk && kind != MirrorProtocol.KIND_VIDEO_CONFIG) {
                                session.framesSent.incrementAndGet()
                            }
                        }
                    } finally {
                        try {
                            encoder.releaseOutputBuffer(outIdx, false)
                        } catch (_: Exception) {
                        }
                    }
                }
            } finally {
                rl.unlock()
            }
            if (!sendOk) {
                Log.i(TAG, "TV mirror session #${session.id} relay closed while sending")
                break
            }
        }
    }

    private fun cleanupSession(session: Session, notifyRemote: Boolean) {
        if (!session.stopping.compareAndSet(false, true)) return

        if (notifyRemote) {
            session.sendControl(MirrorProtocol.KIND_STOP)
        }
        synchronized(stateLock) {
            if (activeSession === session) {
                activeSession = null
            }
        }
        session.consentLatch.countDown()
        try {
            session.acceptSelector?.wakeup()
        } catch (_: Exception) {
        }
        try {
            session.serverChannel.close()
        } catch (_: IOException) {
        }
        try {
            session.clientChannel?.close()
        } catch (_: IOException) {
        }
        session.clientChannel = null

        val vd = session.virtualDisplay
        session.virtualDisplay = null
        if (vd != null) {
            try {
                vd.release()
            } catch (_: Exception) {
            }
        }

        val wl = session.codecRwLock.writeLock()
        wl.lock()
        try {
            val enc = session.encoder
            session.encoder = null
            if (enc != null) {
                try {
                    enc.stop()
                } catch (_: Exception) {
                }
                try {
                    enc.release()
                } catch (_: Exception) {
                }
            }
        } finally {
            wl.unlock()
        }

        val surf = session.inputSurface
        session.inputSurface = null
        if (surf != null) {
            try {
                surf.release()
            } catch (_: Exception) {
            }
        }

        val proj = session.projection
        session.projection = null
        if (proj != null) {
            try {
                proj.stop()
            } catch (_: Exception) {
            }
        }

        val svc = session.captureService
        session.captureService = null
        svc?.stopCaptureService()

        Log.i(
            TAG,
            "TV mirror session #${session.id} stopped (codec=${session.config.codec}, sent=${session.framesSent.get()})",
        )
    }

    private fun generateTokenHex(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        val hex = "0123456789abcdef"
        val chars = CharArray(32)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }
}
