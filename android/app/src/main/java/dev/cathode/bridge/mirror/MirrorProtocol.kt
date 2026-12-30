package dev.cathode.bridge.mirror

import dev.cathode.bridge.model.MirrorStartRequestDto
import dev.cathode.bridge.model.MirrorTvStartRequestDto
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure JVM protocol helpers for the `CMIR` v1 binary mirroring wire format.
 *
 * Layout (20-byte big-endian header + raw payload):
 * - 0..4:   Magic `"CMIR"` (`0x43, 0x4D, 0x49, 0x52`)
 * - 4:      `version` (`1`)
 * - 5:      `kind` (`1..8`)
 * - 6..8:   `flags` (u16 BE; bit 0: `0` = AVC/H.264, `1` = HEVC/H.265)
 * - 8..16:  `ptsUs` (u64 BE, microseconds)
 * - 16..20: `payloadLen` (u32 BE, max 4 MiB)
 */
object MirrorProtocol {
    const val HEADER_BYTES = 20
    const val VERSION = 1

    const val KIND_VIDEO_CONFIG = 1
    const val KIND_VIDEO_KEYFRAME = 2
    const val KIND_VIDEO_DELTA = 3
    const val KIND_REQUEST_IDR = 4
    const val KIND_PING = 5
    const val KIND_PONG = 6
    const val KIND_SESSION_AUTH = 7
    const val KIND_STOP = 8
    const val KIND_AUDIO_CONFIG = 9
    const val KIND_AUDIO_FRAME = 10

    const val FLAG_CODEC_HEVC = 1
    const val FLAG_AUDIO_PCM16 = 1
    const val MAX_PAYLOAD_BYTES = 4 * 1024 * 1024
    const val MAX_AUDIO_FRAME_BYTES = 65_536
    const val AUTH_TOKEN_LEN = 32

    private const val MAGIC_0 = 0x43.toByte() // 'C'
    private const val MAGIC_1 = 0x4D.toByte() // 'M'
    private const val MAGIC_2 = 0x49.toByte() // 'I'
    private const val MAGIC_3 = 0x52.toByte() // 'R'

    data class CmirHeader(
        val kind: Int,
        val flags: Int,
        val ptsUs: Long,
        val payloadLen: Int,
    )

    fun parseHeader(buf: ByteArray, offset: Int = 0): CmirHeader? {
        if (offset < 0 || buf.size - offset < HEADER_BYTES) return null
        if (buf[offset] != MAGIC_0 ||
            buf[offset + 1] != MAGIC_1 ||
            buf[offset + 2] != MAGIC_2 ||
            buf[offset + 3] != MAGIC_3
        ) {
            return null
        }
        val version = buf[offset + 4].toInt() and 0xFF
        if (version != VERSION) return null
        val kind = buf[offset + 5].toInt() and 0xFF
        if (kind < KIND_VIDEO_CONFIG || kind > KIND_AUDIO_FRAME) return null

        val flags = ((buf[offset + 6].toInt() and 0xFF) shl 8) or
            (buf[offset + 7].toInt() and 0xFF)
        val bb = ByteBuffer.wrap(buf, offset + 8, 12).order(ByteOrder.BIG_ENDIAN)
        val ptsUs = bb.long
        val rawLen = bb.int.toLong() and 0xFFFF_FFFFL
        if (rawLen > MAX_PAYLOAD_BYTES.toLong()) return null

        return CmirHeader(
            kind = kind,
            flags = flags,
            ptsUs = ptsUs,
            payloadLen = rawLen.toInt(),
        )
    }

    fun encodeHeader(
        kind: Int,
        flags: Int,
        ptsUs: Long,
        payloadLen: Int,
        out: ByteArray = ByteArray(HEADER_BYTES),
    ): ByteArray {
        require(out.size >= HEADER_BYTES) { "Header buffer must be at least $HEADER_BYTES bytes" }
        require(kind in KIND_VIDEO_CONFIG..KIND_AUDIO_FRAME) { "Invalid CMIR kind: $kind" }
        require(payloadLen in 0..MAX_PAYLOAD_BYTES) { "Invalid CMIR payload length: $payloadLen" }

        out[0] = MAGIC_0
        out[1] = MAGIC_1
        out[2] = MAGIC_2
        out[3] = MAGIC_3
        out[4] = VERSION.toByte()
        out[5] = (kind and 0xFF).toByte()
        out[6] = ((flags ushr 8) and 0xFF).toByte()
        out[7] = (flags and 0xFF).toByte()
        val bb = ByteBuffer.wrap(out, 8, 12).order(ByteOrder.BIG_ENDIAN)
        bb.putLong(ptsUs)
        bb.putInt(payloadLen)
        return out
    }

    /**
     * If [data]`[0..len)` begins with one or more Annex-B config NAL units (AVC SPS 7 / PPS 8, or
     * HEVC VPS 32 / SPS 33 / PPS 34) followed by a non-config NAL unit (such as IDR or SEI),
     * returns the start-code offset where the trailing frame data begins so the decoder receives
     * `BUFFER_FLAG_CODEC_CONFIG` first. Returns `0` otherwise.
     */
    fun splitLeadingAnnexBConfig(data: ByteArray, len: Int, isHevc: Boolean = false): Int {
        if (len <= 4 || len > data.size) return 0
        val firstScLen = startCodeLenAt(data, 0, len)
        if (firstScLen == 0) return 0

        var scPos = 0
        var scLen = firstScLen
        var seenConfig = false
        while (scPos < len) {
            val nalPos = scPos + scLen
            if (nalPos >= len) return 0
            val isCfg = if (isHevc) {
                val nalType = (data[nalPos].toInt() ushr 1) and 0x3F
                nalType in 32..34
            } else {
                val nalType = data[nalPos].toInt() and 0x1F
                nalType == 7 || nalType == 8
            }
            if (!isCfg) {
                return if (seenConfig) scPos else 0
            }
            seenConfig = true

            var nextPos = -1
            var nextLen = 0
            var i = nalPos + 1
            while (i + 2 < len) {
                val found = startCodeLenAt(data, i, len)
                if (found != 0) {
                    nextPos = i
                    nextLen = found
                    break
                }
                i++
            }
            if (nextPos < 0) return 0
            scPos = nextPos
            scLen = nextLen
        }
        return 0
    }

    private fun startCodeLenAt(data: ByteArray, pos: Int, len: Int): Int {
        if (pos + 3 < len &&
            data[pos] == 0.toByte() &&
            data[pos + 1] == 0.toByte() &&
            data[pos + 2] == 0.toByte() &&
            data[pos + 3] == 1.toByte()
        ) {
            return 4
        }
        if (pos + 2 < len &&
            data[pos] == 0.toByte() &&
            data[pos + 1] == 0.toByte() &&
            data[pos + 2] == 1.toByte()
        ) {
            return 3
        }
        return 0
    }
}

data class ValidatedMirrorStart(
    val codec: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val fps: Int,
)

object MirrorStartValidator {
    const val MIN_WIDTH = 320
    const val MAX_WIDTH = 3840
    const val MIN_HEIGHT = 240
    const val MAX_HEIGHT = 2160
    const val MIN_FPS = 15
    const val MAX_FPS = 120

    fun validate(request: MirrorStartRequestDto): ValidatedMirrorStart? {
        val rawCodec = (request.codec ?: "avc").trim().lowercase()
        val (normalizedCodec, mimeType) = when (rawCodec) {
            "avc", "h264" -> "avc" to "video/avc"
            "hevc", "h265" -> "hevc" to "video/hevc"
            "vp9" -> "vp9" to "video/x-vnd.on2.vp9"
            "av1" -> "av1" to "video/av01"
            else -> return null
        }
        val width = request.width
        val height = request.height
        val fps = request.fps
        if (width !in MIN_WIDTH..MAX_WIDTH) return null
        if (height !in MIN_HEIGHT..MAX_HEIGHT) return null
        if (fps !in MIN_FPS..MAX_FPS) return null

        return ValidatedMirrorStart(
            codec = normalizedCodec,
            mimeType = mimeType,
            width = width,
            height = height,
            fps = fps,
        )
    }
}

data class ValidatedMirrorTvStart(
    val codec: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val audio: Boolean = true,
)

object MirrorTvStartValidator {
    const val MIN_WIDTH = 320
    const val MAX_WIDTH = 1920
    const val MIN_HEIGHT = 240
    const val MAX_HEIGHT = 1088
    const val MIN_FPS = 15
    const val MAX_FPS = 60
    const val MIN_BITRATE_BPS = 500_000
    const val MAX_AVC_BITRATE_BPS = 20_000_000
    const val MAX_HEVC_BITRATE_BPS = 10_000_000

    fun validate(request: MirrorTvStartRequestDto): ValidatedMirrorTvStart? {
        val rawCodec = (request.codec ?: "avc").trim().lowercase()
        val (normalizedCodec, mimeType, maxBitrate) = when (rawCodec) {
            "avc", "h264" -> Triple("avc", "video/avc", MAX_AVC_BITRATE_BPS)
            "hevc", "h265" -> Triple("hevc", "video/hevc", MAX_HEVC_BITRATE_BPS)
            else -> return null
        }
        if (request.width !in MIN_WIDTH..MAX_WIDTH) return null
        if (request.height !in MIN_HEIGHT..MAX_HEIGHT) return null
        if (request.fps !in MIN_FPS..MAX_FPS) return null
        if (request.bitrateBps !in MIN_BITRATE_BPS..maxBitrate) return null
        return ValidatedMirrorTvStart(
            codec = normalizedCodec,
            mimeType = mimeType,
            width = request.width,
            height = request.height,
            fps = request.fps,
            bitrateBps = request.bitrateBps,
            audio = request.audio,
        )
    }

    fun alignTo16(value: Int, min: Int, max: Int): Int {
        val clamped = value.coerceIn(min, max)
        val aligned = clamped and 15.inv()
        return if (aligned < min) (min + 15) and 15.inv() else aligned
    }
}
