package dev.cathode.bridge.mirror

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import dev.cathode.bridge.model.MirrorStartResponseDto
import java.io.EOFException
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.Selector
import java.nio.channels.SelectionKey
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Manages at most one active PC→TV hardware-decoded mirror session.
 *
 * Accepts a single authenticated TCP `SocketChannel` on the Bridge's bound host IP, verifies
 * the ephemeral 32-char hex session token from the first `CMIR` `KIND_SESSION_AUTH` frame, and
 * reads raw delta frames straight from the socket into `MediaCodec`'s direct input `ByteBuffer`
 * attached to [MirrorActivity]'s `SurfaceView`.
 */
object MirrorSessionManager {
    private const val TAG = "MirrorSession"
    private const val ACCEPT_TIMEOUT_MS = 15_000L
    private const val SURFACE_WAIT_SECONDS = 5L
    private const val INITIAL_PAYLOAD_BUF_BYTES = 256 * 1024
    private const val DISCARD_BUF_BYTES = 64 * 1024
    private const val IDR_REQUEST_COOLDOWN_MS = 500L
    private const val INPUT_TIMEOUT_US = 25_000L
    private const val OUTPUT_TIMEOUT_US = 5_000L
    private const val RECEIVE_BUFFER_BYTES = 2 * 1024 * 1024
    private const val SEND_BUFFER_BYTES = 64 * 1024
    private const val AUDIO_SAMPLE_RATE = 48_000
    private const val AUDIO_BUFFER_BYTES = AUDIO_SAMPLE_RATE * 4 * 40 / 1000

    private val secureRandom = SecureRandom()
    private val stateLock = Any()

    private var activeSession: Session? = null
    private var activityRef: WeakReference<MirrorActivity>? = null
    private var currentSurface: Surface? = null

    private class Session(
        val id: Long,
        val config: ValidatedMirrorStart,
        val token: String,
        val serverChannel: ServerSocketChannel,
    ) {
        val stopping = AtomicBoolean(false)
        val surfaceLatch = CountDownLatch(1)
        val txLock = Any()
        val codecRwLock = ReentrantReadWriteLock()
        val framesQueued = AtomicLong(0L)
        val framesRendered = AtomicLong(0L)
        val framesDroppedStale = AtomicLong(0L)
        val audioQueue = ArrayBlockingQueue<ByteArray>(8)
        val audioStarted = AtomicBoolean(false)
        val audioPacketsPlayed = AtomicLong(0L)

        @Volatile
        var lastIdrRequestMs: Long = 0L

        @Volatile
        var acceptSelector: Selector? = null

        @Volatile
        var clientChannel: SocketChannel? = null

        @Volatile
        var surface: Surface? = null

        @Volatile
        var codec: MediaCodec? = null

        @Volatile
        var rxThread: Thread? = null

        @Volatile
        var drainThread: Thread? = null

        @Volatile
        var audioThread: Thread? = null

        @Volatile
        var audioTrack: AudioTrack? = null

        fun sendControl(kind: Int, ptsUs: Long = 0L) {
            val ch = clientChannel ?: return
            val frame = MirrorProtocol.encodeHeader(kind, 0, ptsUs, 0)
            synchronized(txLock) {
                try {
                    val bb = ByteBuffer.wrap(frame)
                    while (bb.hasRemaining()) {
                        ch.write(bb)
                    }
                } catch (_: IOException) {
                    // Best-effort control frame.
                }
            }
        }
    }

    private var nextSessionId = 1L

    fun startSession(
        context: Context,
        bindHost: String,
        config: ValidatedMirrorStart,
    ): MirrorStartResponseDto {
        TvMirrorSessionManager.stopSession(notifyRemote = true)
        stopSession(notifyRemote = true)

        val serverChannel = try {
            val addr = InetSocketAddress(InetAddress.getByName(bindHost), 0)
            ServerSocketChannel.open().apply {
                setOption(StandardSocketOptions.SO_REUSEADDR, true)
                bind(addr, 1)
                configureBlocking(false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to bind mirror socket on $bindHost: ${e.message}")
            return MirrorStartResponseDto(ok = false, error = "bind_failed")
        }

        val token = generateTokenHex()
        val port = (serverChannel.localAddress as InetSocketAddress).port
        val session = synchronized(stateLock) {
            val s = Session(
                id = nextSessionId++,
                config = config,
                token = token,
                serverChannel = serverChannel,
            )
            currentSurface?.takeIf { it.isValid }?.let {
                s.surface = it
                s.surfaceLatch.countDown()
            }
            activeSession = s
            s
        }

        try {
            val intent = Intent(context, MirrorActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to launch MirrorActivity: ${e.message}")
            cleanupSession(session, notifyRemote = false, finishActivity = false)
            return MirrorStartResponseDto(ok = false, error = "activity_launch_failed")
        }

        val thread = Thread({ runReceiver(session) }, "cathode-mirror-rx").apply {
            isDaemon = true
            start()
        }
        session.rxThread = thread

        Log.i(TAG, "Mirror session #${session.id} listening on $bindHost:$port (${config.codec} ${config.width}x${config.height}@${config.fps})")
        return MirrorStartResponseDto(ok = true, port = port, token = token)
    }

    fun stopSession(notifyRemote: Boolean = true): Boolean {
        val session = synchronized(stateLock) {
            activeSession
        } ?: return false
        cleanupSession(session, notifyRemote = notifyRemote, finishActivity = true)
        return true
    }

    fun registerActivity(activity: MirrorActivity) {
        synchronized(stateLock) {
            activityRef = WeakReference(activity)
        }
    }

    fun unregisterActivity(activity: MirrorActivity) {
        synchronized(stateLock) {
            if (activityRef?.get() === activity) {
                activityRef = null
            }
        }
    }

    fun attachSurface(surface: Surface) {
        synchronized(stateLock) {
            currentSurface = surface
            val s = activeSession
            if (s != null && !s.stopping.get()) {
                s.surface = surface
                s.surfaceLatch.countDown()
            }
        }
    }

    fun detachSurface(surface: Surface) {
        val sessionToStop = synchronized(stateLock) {
            if (currentSurface === surface) {
                currentSurface = null
            }
            val s = activeSession
            if (s != null && s.surface === surface) {
                s.surface = null
                s
            } else {
                null
            }
        }
        if (sessionToStop != null) {
            cleanupSession(sessionToStop, notifyRemote = true, finishActivity = false)
        }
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

    private fun readFully(channel: SocketChannel, dst: ByteArray, len: Int) {
        if (len <= 0) return
        readFully(channel, ByteBuffer.wrap(dst, 0, len))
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

    private fun runReceiver(session: Session) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Exception) {
        }

        var accepted: SocketChannel? = null
        try {
            val ch = acceptWithTimeout(session, ACCEPT_TIMEOUT_MS) ?: run {
                Log.w(TAG, "Mirror session #${session.id} timed out waiting for relay")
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
                ch.setOption(StandardSocketOptions.SO_RCVBUF, RECEIVE_BUFFER_BYTES)
                ch.setOption(StandardSocketOptions.SO_SNDBUF, SEND_BUFFER_BYTES)
            } catch (_: Exception) {
            }
            accepted = ch
            session.clientChannel = ch

            val headerBuf = ByteBuffer.allocateDirect(MirrorProtocol.HEADER_BYTES)
            val headerBytes = ByteArray(MirrorProtocol.HEADER_BYTES)
            val discardBuf = ByteBuffer.allocateDirect(DISCARD_BUF_BYTES)
            var payloadBuf = ByteArray(INITIAL_PAYLOAD_BUF_BYTES)

            // First frame MUST be authenticated CMIR KIND_SESSION_AUTH matching the ephemeral token.
            headerBuf.clear()
            readFully(ch, headerBuf)
            headerBuf.flip()
            headerBuf.get(headerBytes)
            val authHeader = MirrorProtocol.parseHeader(headerBytes)
            if (authHeader == null ||
                authHeader.kind != MirrorProtocol.KIND_SESSION_AUTH ||
                authHeader.payloadLen != MirrorProtocol.AUTH_TOKEN_LEN
            ) {
                Log.w(TAG, "Mirror session #${session.id} rejected invalid auth frame")
                return
            }
            readFully(ch, payloadBuf, authHeader.payloadLen)
            val actualToken = payloadBuf.copyOfRange(0, authHeader.payloadLen)
            val expectedToken = session.token.toByteArray(Charsets.US_ASCII)
            if (!MessageDigest.isEqual(expectedToken, actualToken)) {
                Log.w(TAG, "Mirror session #${session.id} rejected mismatched auth token")
                return
            }

            if (!session.surfaceLatch.await(SURFACE_WAIT_SECONDS, TimeUnit.SECONDS)) {
                Log.w(TAG, "Mirror session #${session.id} timed out waiting for Surface")
                return
            }
            val surface = session.surface
            if (session.stopping.get() || surface == null || !surface.isValid) {
                Log.w(TAG, "Mirror session #${session.id} surface unavailable")
                return
            }

            val codec = configureDecoder(session.config, surface)
            val writeLock = session.codecRwLock.writeLock()
            writeLock.lock()
            try {
                if (session.stopping.get()) {
                    try {
                        codec.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        codec.release()
                    } catch (_: Exception) {
                    }
                    return
                }
                session.codec = codec
            } finally {
                writeLock.unlock()
            }

            val drain = Thread({ runOutputDrain(session, codec) }, "cathode-mirror-drain").apply {
                isDaemon = true
                start()
            }
            session.drainThread = drain

            val isHevc = session.config.codec == "hevc"
            val isAnnexB = session.config.codec == "avc" || isHevc
            var hasSeenKeyframe = false
            var stallCheckQueued = 0L
            var stallCheckOut = 0L

            // Ask sender immediately for a fresh config/IDR so startup is instant.
            session.sendControl(MirrorProtocol.KIND_REQUEST_IDR)
            session.lastIdrRequestMs = SystemClock.elapsedRealtime()

            while (!session.stopping.get()) {
                headerBuf.clear()
                readFully(ch, headerBuf)
                headerBuf.flip()
                headerBuf.get(headerBytes)
                val header = MirrorProtocol.parseHeader(headerBytes)
                if (header == null) {
                    Log.w(TAG, "Mirror session #${session.id} received malformed CMIR header")
                    break
                }
                val len = header.payloadLen

                when (header.kind) {
                    MirrorProtocol.KIND_VIDEO_CONFIG -> {
                        if (len > payloadBuf.size) payloadBuf = ByteArray(len)
                        readFully(ch, payloadBuf, len)
                        queueDecoderInput(
                            session = session,
                            codec = codec,
                            data = payloadBuf,
                            len = len,
                            ptsUs = header.ptsUs,
                            flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                        )
                    }
                    MirrorProtocol.KIND_VIDEO_KEYFRAME -> {
                        if (len > payloadBuf.size) payloadBuf = ByteArray(len)
                        readFully(ch, payloadBuf, len)
                        hasSeenKeyframe = true
                        stallCheckQueued = session.framesQueued.get()
                        stallCheckOut = session.framesRendered.get() + session.framesDroppedStale.get()
                        val split = if (isAnnexB) {
                            MirrorProtocol.splitLeadingAnnexBConfig(payloadBuf, len, isHevc = isHevc)
                        } else {
                            0
                        }
                        if (split > 0) {
                            queueDecoderInput(
                                session = session,
                                codec = codec,
                                data = payloadBuf,
                                len = split,
                                ptsUs = header.ptsUs,
                                flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                                offset = 0,
                            )
                            queueDecoderInput(
                                session = session,
                                codec = codec,
                                data = payloadBuf,
                                len = len - split,
                                ptsUs = header.ptsUs,
                                flags = MediaCodec.BUFFER_FLAG_KEY_FRAME,
                                offset = split,
                            )
                        } else {
                            queueDecoderInput(
                                session = session,
                                codec = codec,
                                data = payloadBuf,
                                len = len,
                                ptsUs = header.ptsUs,
                                flags = MediaCodec.BUFFER_FLAG_KEY_FRAME,
                            )
                        }
                    }
                    MirrorProtocol.KIND_VIDEO_DELTA -> {
                        if (!hasSeenKeyframe) {
                            discardBytes(ch, len, discardBuf)
                            requestIdrWithCooldown(session)
                            continue
                        }
                        val queued = queueDecoderInputFromChannel(
                            session = session,
                            codec = codec,
                            channel = ch,
                            len = len,
                            ptsUs = header.ptsUs,
                            discardBuf = discardBuf,
                        )
                        if (!queued) {
                            // Never feed orphaned deltas into the decoder DPB after a drop.
                            hasSeenKeyframe = false
                            continue
                        }
                        val qNow = session.framesQueued.get()
                        if (qNow - stallCheckQueued >= 45L) {
                            val outNow = session.framesRendered.get() + session.framesDroppedStale.get()
                            if (outNow == stallCheckOut) {
                                Log.w(TAG, "Mirror session #${session.id} decoder output stalled; flushing and requesting IDR")
                                val wl = session.codecRwLock.writeLock()
                                wl.lock()
                                try {
                                    if (session.codec === codec && !session.stopping.get()) {
                                        codec.flush()
                                    }
                                } catch (_: Exception) {
                                } finally {
                                    wl.unlock()
                                }
                                hasSeenKeyframe = false
                                requestIdrWithCooldown(session, immediate = true)
                            }
                            stallCheckQueued = qNow
                            stallCheckOut = outNow
                        }
                    }
                    MirrorProtocol.KIND_AUDIO_FRAME -> {
                        if (len < 4 || len > MirrorProtocol.MAX_AUDIO_FRAME_BYTES || (len and 3) != 0) {
                            if (len > 0) discardBytes(ch, len, discardBuf)
                            continue
                        }
                        val pcm = ByteArray(len)
                        readFully(ch, pcm, len)
                        if (session.audioStarted.compareAndSet(false, true)) {
                            val at = Thread({ runAudioPlayer(session) }, "cathode-mirror-audio").apply {
                                isDaemon = true
                                start()
                            }
                            session.audioThread = at
                        }
                        while (!session.audioQueue.offer(pcm)) {
                            session.audioQueue.poll()
                        }
                    }
                    MirrorProtocol.KIND_PING -> {
                        if (len > 0) discardBytes(ch, len, discardBuf)
                        session.sendControl(MirrorProtocol.KIND_PONG, header.ptsUs)
                    }
                    MirrorProtocol.KIND_STOP -> {
                        Log.i(TAG, "Mirror session #${session.id} received STOP")
                        break
                    }
                    else -> {
                        if (len > 0) discardBytes(ch, len, discardBuf)
                    }
                }
            }
        } catch (_: EOFException) {
            Log.i(TAG, "Mirror session #${session.id} peer disconnected")
        } catch (e: Exception) {
            if (!session.stopping.get()) {
                Log.w(TAG, "Mirror session #${session.id} error: ${e.message}")
            }
        } finally {
            try {
                accepted?.close()
            } catch (_: IOException) {
            }
            cleanupSession(session, notifyRemote = false, finishActivity = true)
        }
    }

    private fun requestIdrWithCooldown(session: Session, immediate: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (immediate || now - session.lastIdrRequestMs >= IDR_REQUEST_COOLDOWN_MS) {
            session.lastIdrRequestMs = now
            session.sendControl(MirrorProtocol.KIND_REQUEST_IDR)
        }
    }

    private fun configureDecoder(config: ValidatedMirrorStart, surface: Surface): MediaCodec {
        if (!surface.isValid) throw IllegalStateException("Mirror surface invalid")
        val codec = MediaCodec.createDecoderByType(config.mimeType)
        val operatingRate = maxOf(config.fps * 2, 120)
        val maxInputSize = maxOf(config.width * config.height, 2 * 1024 * 1024)
        val baseFormat = MediaFormat.createVideoFormat(config.mimeType, config.width, config.height).apply {
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
            setInteger(MediaFormat.KEY_OPERATING_RATE, operatingRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val lowLatencyFormat = MediaFormat.createVideoFormat(config.mimeType, config.width, config.height).apply {
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
                    setInteger(MediaFormat.KEY_OPERATING_RATE, operatingRate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                codec.configure(lowLatencyFormat, surface, null, 0)
                codec.start()
                Log.i(TAG, "Configured ${codec.name} with KEY_LOW_LATENCY=1 (${config.width}x${config.height}@${config.fps})")
                return codec
            } catch (e: Exception) {
                if (!surface.isValid) {
                    try {
                        codec.release()
                    } catch (_: Exception) {
                    }
                    throw e
                }
                Log.w(TAG, "KEY_LOW_LATENCY rejected by ${codec.name}, retrying without it: ${e.message}")
                try {
                    codec.reset()
                } catch (_: Exception) {
                }
            }
        }
        if (!surface.isValid) {
            try {
                codec.release()
            } catch (_: Exception) {
            }
            throw IllegalStateException("Mirror surface invalid")
        }
        codec.configure(baseFormat, surface, null, 0)
        codec.start()
        Log.i(TAG, "Configured ${codec.name} (standard low-latency mode, ${config.width}x${config.height}@${config.fps})")
        return codec
    }

    /**
     * Zero-copy fast path for delta frames: reads bytes straight from the TCP [SocketChannel]
     * into `MediaCodec`'s direct input `ByteBuffer` without an intermediate heap copy.
     *
     * Returns `true` when the frame was queued cleanly, or `false` if it was dropped (in which
     * case the caller must stop feeding delta frames until a fresh keyframe arrives).
     */
    private fun queueDecoderInputFromChannel(
        session: Session,
        codec: MediaCodec,
        channel: SocketChannel,
        len: Int,
        ptsUs: Long,
        discardBuf: ByteBuffer,
    ): Boolean {
        if (len <= 0 || session.stopping.get()) return true
        var queued = false
        var needDiscard = false
        val readLock = session.codecRwLock.readLock()
        readLock.lock()
        try {
            if (session.codec !== codec || session.stopping.get()) {
                needDiscard = true
            } else {
                try {
                    var inIdx = -1
                    var attempt = 0
                    while (attempt < 4 && !session.stopping.get()) {
                        inIdx = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
                        if (inIdx >= 0) break
                        attempt++
                    }
                    if (inIdx < 0) {
                        needDiscard = true
                    } else {
                        val buf = codec.getInputBuffer(inIdx)
                        if (buf == null) {
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                            needDiscard = true
                        } else if (len > buf.capacity()) {
                            Log.w(TAG, "Dropping oversized delta frame ($len > ${buf.capacity()})")
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                            needDiscard = true
                        } else {
                            buf.clear()
                            buf.limit(len)
                            readFully(channel, buf)
                            codec.queueInputBuffer(inIdx, 0, len, ptsUs, 0)
                            session.framesQueued.incrementAndGet()
                            queued = true
                        }
                    }
                } catch (e: IOException) {
                    throw e
                } catch (e: Exception) {
                    if (!session.stopping.get()) {
                        Log.w(TAG, "zero-copy queueInputBuffer failed: ${e.message}")
                    }
                    needDiscard = true
                }
            }
        } finally {
            readLock.unlock()
        }
        if (needDiscard && !session.stopping.get()) {
            discardBytes(channel, len, discardBuf)
            requestIdrWithCooldown(session, immediate = true)
        }
        return queued
    }

    private fun queueDecoderInput(
        session: Session,
        codec: MediaCodec,
        data: ByteArray,
        len: Int,
        ptsUs: Long,
        flags: Int,
        offset: Int = 0,
    ) {
        if (len <= 0 || session.stopping.get()) return
        val isCritical = (flags and (MediaCodec.BUFFER_FLAG_CODEC_CONFIG or MediaCodec.BUFFER_FLAG_KEY_FRAME)) != 0
        var requestIdrCooldown = false
        var requestIdrImmediate = false
        val readLock = session.codecRwLock.readLock()
        readLock.lock()
        try {
            if (session.codec !== codec || session.stopping.get()) return
            try {
                val maxAttempts = if (isCritical) 8 else 1
                var inIdx = -1
                var attempt = 0
                while (attempt < maxAttempts && !session.stopping.get()) {
                    inIdx = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
                    if (inIdx >= 0) break
                    attempt++
                }
                if (inIdx < 0) {
                    if (!isCritical && !session.stopping.get()) {
                        requestIdrCooldown = true
                    }
                    return
                }
                val buf = codec.getInputBuffer(inIdx) ?: run {
                    codec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                    return
                }
                buf.clear()
                if (len > buf.capacity()) {
                    Log.w(TAG, "Dropping oversized frame ($len > ${buf.capacity()})")
                    codec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                    requestIdrImmediate = true
                    return
                }
                buf.put(data, offset, len)
                codec.queueInputBuffer(inIdx, 0, len, ptsUs, flags)
                session.framesQueued.incrementAndGet()
            } catch (e: Exception) {
                if (!session.stopping.get()) {
                    Log.w(TAG, "queueInputBuffer failed: ${e.message}")
                }
            }
        } finally {
            readLock.unlock()
        }
        if (requestIdrImmediate) {
            requestIdrWithCooldown(session, immediate = true)
        } else if (requestIdrCooldown) {
            requestIdrWithCooldown(session, immediate = false)
        }
    }

    private fun notifyFormatChanged(session: Session, codec: MediaCodec) {
        val readLock = session.codecRwLock.readLock()
        val size = run {
            readLock.lock()
            try {
                if (session.codec !== codec || session.stopping.get()) return
                val format = try {
                    codec.outputFormat
                } catch (_: Exception) {
                    null
                } ?: return@run null
                extractDisplaySize(format)
            } finally {
                readLock.unlock()
            }
        } ?: return
        val (w, h) = size
        if (w > 0 && h > 0) {
            val activity = synchronized(stateLock) { activityRef?.get() }
            activity?.updateVideoAspect(w, h)
        }
    }

    private fun runOutputDrain(session: Session, codec: MediaCodec) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Exception) {
        }

        val info = MediaCodec.BufferInfo()
        val readLock = session.codecRwLock.readLock()
        while (!session.stopping.get()) {
            val outIdx = run {
                readLock.lock()
                try {
                    if (session.codec !== codec || session.stopping.get()) return
                    try {
                        codec.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)
                    } catch (e: Exception) {
                        if (!session.stopping.get()) {
                            Log.w(TAG, "dequeueOutputBuffer failed: ${e.message}")
                        }
                        return
                    }
                } finally {
                    readLock.unlock()
                }
            }
            when {
                outIdx >= 0 -> {
                    var latestIdx = outIdx
                    var formatChanged = false
                    readLock.lock()
                    try {
                        if (session.codec !== codec || session.stopping.get()) return
                        try {
                            // Latest-frame-wins drain: drop stale queued output frames so display latency never accumulates.
                            while (!session.stopping.get()) {
                                val nextIdx = codec.dequeueOutputBuffer(info, 0L)
                                if (nextIdx >= 0) {
                                    codec.releaseOutputBuffer(latestIdx, false)
                                    session.framesDroppedStale.incrementAndGet()
                                    latestIdx = nextIdx
                                } else if (nextIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                    formatChanged = true
                                } else {
                                    break
                                }
                            }
                            codec.releaseOutputBuffer(latestIdx, true)
                            session.framesRendered.incrementAndGet()
                        } catch (e: Exception) {
                            if (!session.stopping.get()) {
                                Log.w(TAG, "releaseOutputBuffer failed: ${e.message}")
                            }
                            return
                        }
                    } finally {
                        readLock.unlock()
                    }
                    if (formatChanged) {
                        notifyFormatChanged(session, codec)
                    }
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    notifyFormatChanged(session, codec)
                }
                else -> Unit
            }
        }
    }

    private fun runAudioPlayer(session: Session) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Exception) {
        }
        var track: AudioTrack? = null
        try {
            val minBuf = AudioTrack.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                Log.w(TAG, "Mirror session #${session.id} invalid AudioTrack minBuf=$minBuf")
                return
            }
            val targetBuf = maxOf(minBuf, AUDIO_BUFFER_BYTES)
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val fmt = AudioFormat.Builder()
                .setSampleRate(AUDIO_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            val built = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(targetBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            track = built
            session.audioTrack = built
            if (session.stopping.get()) return
            built.play()
            Log.i(TAG, "Mirror session #${session.id} AudioTrack started (${AUDIO_SAMPLE_RATE}Hz stereo, buf=${targetBuf}B)")
            while (!session.stopping.get()) {
                val pkt = try {
                    session.audioQueue.poll(100L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue
                if (session.stopping.get()) break
                var off = 0
                while (off < pkt.size && !session.stopping.get()) {
                    val w = built.write(pkt, off, pkt.size - off, AudioTrack.WRITE_BLOCKING)
                    if (w <= 0) break
                    off += w
                }
                if (off == pkt.size) {
                    session.audioPacketsPlayed.incrementAndGet()
                }
            }
        } catch (e: Exception) {
            if (!session.stopping.get()) {
                Log.w(TAG, "Mirror session #${session.id} AudioTrack error: ${e.message}")
            }
        } finally {
            session.audioTrack = null
            if (track != null) {
                try {
                    track.pause()
                } catch (_: Exception) {
                }
                try {
                    track.flush()
                } catch (_: Exception) {
                }
                try {
                    track.stop()
                } catch (_: Exception) {
                }
                try {
                    track.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun extractDisplaySize(format: MediaFormat): Pair<Int, Int> {
        val hasCrop = format.containsKey("crop-left") &&
            format.containsKey("crop-right") &&
            format.containsKey("crop-top") &&
            format.containsKey("crop-bottom")
        if (hasCrop) {
            val cropW = format.getInteger("crop-right") - format.getInteger("crop-left") + 1
            val cropH = format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
            if (cropW > 0 && cropH > 0) return cropW to cropH
        }
        val w = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
        val h = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
        return w to h
    }

    private fun cleanupSession(session: Session, notifyRemote: Boolean, finishActivity: Boolean) {
        if (!session.stopping.compareAndSet(false, true)) return

        if (notifyRemote) {
            session.sendControl(MirrorProtocol.KIND_STOP)
        }
        synchronized(stateLock) {
            if (activeSession === session) {
                activeSession = null
            }
        }
        session.surfaceLatch.countDown()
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

        session.audioQueue.clear()
        session.audioThread?.interrupt()
        session.audioThread = null
        val track = session.audioTrack
        session.audioTrack = null
        if (track != null) {
            try {
                track.pause()
            } catch (_: Exception) {
            }
            try {
                track.stop()
            } catch (_: Exception) {
            }
        }

        val drain = session.drainThread
        if (drain != null && drain !== Thread.currentThread()) {
            try {
                drain.join(250L)
            } catch (_: InterruptedException) {
            }
        }

        val writeLock = session.codecRwLock.writeLock()
        writeLock.lock()
        try {
            val codec = session.codec
            session.codec = null
            if (codec != null) {
                try {
                    codec.stop()
                } catch (_: Exception) {
                }
                try {
                    codec.release()
                } catch (_: Exception) {
                }
            }
        } finally {
            writeLock.unlock()
        }

        if (finishActivity) {
            val activity = synchronized(stateLock) { activityRef?.get() }
            activity?.finishFromSession()
        }
        Log.i(
            TAG,
            "Mirror session #${session.id} stopped (codec=${session.config.codec}, queued=${session.framesQueued.get()}, rendered=${session.framesRendered.get()}, droppedStale=${session.framesDroppedStale.get()}, audio=${session.audioPacketsPlayed.get()})",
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
