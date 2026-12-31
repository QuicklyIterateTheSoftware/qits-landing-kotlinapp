package eu.wohlben.qits.landing.voice

import java.io.ByteArrayOutputStream

/**
 * Pure wire-protocol codecs and parsers for `WS /workspaces/agent/{agentId}/audio` and inner
 * Antigravity `micwire` (`JETSKI-AUDIO/1`) speaker/microphone streams (qits-6084).
 *
 * Endianness contrast:
 * - Outer multiplexed audio WebSocket header: `[kind:1][streamId:4 BIG-ENDIAN uint32][payload]`
 * - Inner `JETSKI-AUDIO/1` speaker frame header: `[type:1][length:4 LITTLE-ENDIAN uint32][payload]`
 */
object AudioBridgeProtocol {
    const val FRAME_OPEN: Byte = 0x01
    const val FRAME_DATA: Byte = 0x02
    const val FRAME_CLOSE: Byte = 0x03
    const val FRAME_RESET: Byte = 0x04

    const val FRAME_HEADER_LEN = 5
    const val MAX_OUTER_PAYLOAD = 32 * 1024
    const val MAX_CONCURRENT_STREAMS = 16
    const val MAX_RESET_REASON_BYTES = 256

    const val MIC_CLASSIFICATION_DELAY_MS = 150L
    const val NO_OPEN_HINT_DELAY_MS = 5_000L

    const val MIC_SAMPLE_RATE = 16_000
    const val MIC_CHUNK_SAMPLES = 320
    const val MIC_CHUNK_BYTES = MIC_CHUNK_SAMPLES * 2

    const val MICWIRE_VERSION = "JETSKI-AUDIO/1"
    const val MICWIRE_PREFIX = "JETSKI-AUDIO/1 "
    val MICWIRE_PREFIX_BYTES: ByteArray = MICWIRE_PREFIX.toByteArray(Charsets.US_ASCII)

    const val MICWIRE_MAX_HELLO_BYTES = 1024
    const val MICWIRE_MIN_RATE = 1
    const val MICWIRE_MAX_RATE = 384_000
    const val MICWIRE_MAX_ERR_REASON_BYTES = 235

    const val MICWIRE_FRAME_HEADER_LEN = 5
    const val MICWIRE_FRAME_AUDIO: Byte = 0x41 // 'A'
    const val MICWIRE_FRAME_CLEAR: Byte = 0x43 // 'C'
    const val MICWIRE_MAX_PAYLOAD = 1_048_576 // 1 MiB

    const val MAX_UINT32 = 0xFFFF_FFFFL

    private val EMPTY_BYTES = ByteArray(0)
    private val OK_REPLY = "JETSKI-AUDIO/1 OK\n".toByteArray(Charsets.US_ASCII)
    private val ERR_PREFIX = "JETSKI-AUDIO/1 ERR ".toByteArray(Charsets.US_ASCII)
    private val NEWLINE = byteArrayOf('\n'.code.toByte())

    /** One decoded outer binary WebSocket frame. */
    class OuterFrame(
        val kind: Byte,
        val streamId: Long,
        val payload: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is OuterFrame) return false
            return kind == other.kind && streamId == other.streamId && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = kind.toInt()
            result = 31 * result + streamId.hashCode()
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    enum class PrefixMatch {
        FULL,
        PARTIAL,
        MISMATCH,
    }

    sealed interface HelloResult {
        data class Ok(val sampleRate: Int) : HelloResult
        data class Error(val reason: String) : HelloResult
    }

    sealed interface SpeakerEvent {
        data class Hello(val sampleRate: Int) : SpeakerEvent

        class Audio(val pcm16le: ByteArray) : SpeakerEvent {
            override fun equals(other: Any?): Boolean =
                this === other || (other is Audio && pcm16le.contentEquals(other.pcm16le))

            override fun hashCode(): Int = pcm16le.contentHashCode()
        }

        data object Clear : SpeakerEvent
        data class Error(val reason: String) : SpeakerEvent
    }

    /** Encodes a single outer frame with 4-byte BIG-ENDIAN unsigned [streamId]. */
    fun encodeOuterFrame(kind: Byte, streamId: Long, payload: ByteArray = EMPTY_BYTES): ByteArray {
        require(streamId in 1L..MAX_UINT32) { "streamId must be in 1..$MAX_UINT32, got $streamId" }
        require(payload.size <= MAX_OUTER_PAYLOAD) {
            "outer payload exceeds $MAX_OUTER_PAYLOAD bytes: ${payload.size}"
        }
        val out = ByteArray(FRAME_HEADER_LEN + payload.size)
        out[0] = kind
        writeUint32BE(out, 1, streamId)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, FRAME_HEADER_LEN, payload.size)
        }
        return out
    }

    /** Splits [payload] into outer `DATA` frames of at most [MAX_OUTER_PAYLOAD] bytes each. */
    fun encodeOuterDataFrames(streamId: Long, payload: ByteArray): List<ByteArray> {
        require(streamId in 1L..MAX_UINT32) { "streamId must be in 1..$MAX_UINT32, got $streamId" }
        if (payload.isEmpty()) return emptyList()
        if (payload.size <= MAX_OUTER_PAYLOAD) {
            return listOf(encodeOuterFrame(FRAME_DATA, streamId, payload))
        }
        val frames = ArrayList<ByteArray>((payload.size + MAX_OUTER_PAYLOAD - 1) / MAX_OUTER_PAYLOAD)
        var offset = 0
        while (offset < payload.size) {
            val end = minOf(offset + MAX_OUTER_PAYLOAD, payload.size)
            frames += encodeOuterFrame(FRAME_DATA, streamId, payload.copyOfRange(offset, end))
            offset = end
        }
        return frames
    }

    /** Encodes an outer `RESET` frame with a single-line UTF-8 reason truncated to <= 256 bytes. */
    fun encodeOuterReset(streamId: Long, reason: String): ByteArray {
        val reasonBytes = sanitizeReason(reason, MAX_RESET_REASON_BYTES)
        return encodeOuterFrame(FRAME_RESET, streamId, reasonBytes)
    }

    /**
     * Decodes an outer frame. Returns null for malformed frames (shorter than 5 bytes, `streamId == 0`,
     * or unknown frame kind).
     */
    fun decodeOuterFrame(raw: ByteArray): OuterFrame? {
        if (raw.size < FRAME_HEADER_LEN) return null
        val kind = raw[0]
        if (kind != FRAME_OPEN && kind != FRAME_DATA && kind != FRAME_CLOSE && kind != FRAME_RESET) {
            return null
        }
        val streamId = readUint32BE(raw, 1)
        if (streamId == 0L) return null
        val payload = if (raw.size == FRAME_HEADER_LEN) {
            EMPTY_BYTES
        } else {
            raw.copyOfRange(FRAME_HEADER_LEN, raw.size)
        }
        return OuterFrame(kind, streamId, payload)
    }

    /** Matches buffered leading bytes of a stream against `"JETSKI-AUDIO/1 "`. */
    fun matchMicwirePrefix(buffer: ByteArray, length: Int = buffer.size): PrefixMatch {
        val checkLen = minOf(length, MICWIRE_PREFIX_BYTES.size)
        for (i in 0 until checkLen) {
            if (buffer[i] != MICWIRE_PREFIX_BYTES[i]) return PrefixMatch.MISMATCH
        }
        return if (length >= MICWIRE_PREFIX_BYTES.size) PrefixMatch.FULL else PrefixMatch.PARTIAL
    }

    /** Encodes `"JETSKI-AUDIO/1 OK\n"`. */
    fun encodeMicwireOk(): ByteArray = OK_REPLY.copyOf()

    /** Encodes `"JETSKI-AUDIO/1 ERR <single-line reason <= 235 UTF-8 bytes>\n"`. */
    fun encodeMicwireErr(reason: String): ByteArray {
        val safe = sanitizeReason(reason, MICWIRE_MAX_ERR_REASON_BYTES)
        val out = ByteArray(ERR_PREFIX.size + safe.size + NEWLINE.size)
        System.arraycopy(ERR_PREFIX, 0, out, 0, ERR_PREFIX.size)
        System.arraycopy(safe, 0, out, ERR_PREFIX.size, safe.size)
        System.arraycopy(NEWLINE, 0, out, ERR_PREFIX.size + safe.size, NEWLINE.size)
        return out
    }

    /**
     * Parses a speaker hello line (without trailing `\n`):
     * `JETSKI-AUDIO/1 speaker rate=<N>` where `1 <= N <= 384000`.
     */
    fun parseMicwireSpeakerHello(line: String): HelloResult {
        val cleaned = line.removeSuffix("\r")
        if (cleaned.isEmpty() || cleaned[0].isWhitespace()) {
            return HelloResult.Error("invalid speaker hello")
        }
        val tokens = cleaned.trimEnd().split(Regex("[ \\t]+"))
        if (tokens.size != 3) {
            return HelloResult.Error("invalid speaker hello")
        }
        if (tokens[0] != MICWIRE_VERSION || tokens[1] != "speaker") {
            return HelloResult.Error("invalid speaker hello")
        }
        val rateToken = tokens[2]
        if (!rateToken.startsWith("rate=")) {
            return HelloResult.Error("missing speaker sample rate")
        }
        val digits = rateToken.removePrefix("rate=")
        if (digits.isEmpty() || !digits.all { it in '0'..'9' }) {
            return HelloResult.Error("invalid speaker sample rate")
        }
        val rate = digits.toIntOrNull()
        if (rate == null || rate < MICWIRE_MIN_RATE || rate > MICWIRE_MAX_RATE) {
            return HelloResult.Error("speaker sample rate out of range")
        }
        return HelloResult.Ok(rate)
    }

    /**
     * Sanitizes [reason] to a single line and truncates safely on UTF-8 code-point boundaries so the
     * resulting byte array is at most [maxBytes] bytes long.
     */
    fun sanitizeReason(reason: String, maxBytes: Int): ByteArray {
        val singleLine = reason.replace('\r', ' ').replace('\n', ' ').trim()
        return truncateUtf8(singleLine, maxBytes)
    }

    /** Truncates [text] to at most [maxBytes] UTF-8 bytes without splitting code points or surrogates. */
    fun truncateUtf8(text: String, maxBytes: Int): ByteArray {
        if (maxBytes <= 0 || text.isEmpty()) return EMPTY_BYTES
        val full = text.toByteArray(Charsets.UTF_8)
        if (full.size <= maxBytes) return full
        val out = ByteArrayOutputStream(maxBytes)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val encoded = text.substring(i, i + charCount).toByteArray(Charsets.UTF_8)
            if (out.size() + encoded.size > maxBytes) break
            out.write(encoded)
            i += charCount
        }
        return out.toByteArray()
    }

    fun writeUint32BE(dest: ByteArray, offset: Int, value: Long) {
        dest[offset] = ((value ushr 24) and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        dest[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 3] = (value and 0xFF).toByte()
    }

    fun readUint32BE(src: ByteArray, offset: Int): Long =
        ((src[offset].toLong() and 0xFF) shl 24) or
            ((src[offset + 1].toLong() and 0xFF) shl 16) or
            ((src[offset + 2].toLong() and 0xFF) shl 8) or
            (src[offset + 3].toLong() and 0xFF)

    fun writeUint32LE(dest: ByteArray, offset: Int, value: Long) {
        dest[offset] = (value and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dest[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    fun readUint32LE(src: ByteArray, offset: Int): Long =
        (src[offset].toLong() and 0xFF) or
            ((src[offset + 1].toLong() and 0xFF) shl 8) or
            ((src[offset + 2].toLong() and 0xFF) shl 16) or
            ((src[offset + 3].toLong() and 0xFF) shl 24)

    /**
     * Stateful streaming parser for one `JETSKI-AUDIO/1` speaker stream:
     * 1. Reads the ASCII hello line terminated by `\n` (<= 1024 bytes).
     * 2. Reassembles binary frames `[type:1][length:4 LE uint32][payload]` across arbitrary chunk splits.
     * 3. Carries any odd trailing PCM byte across consecutive `'A'` frames and clears it on `'C'`.
     */
    class MicwireSpeakerParser {
        private enum class Stage {
            WAITING_HELLO,
            READING_FRAMES,
            FAILED,
        }

        private var stage = Stage.WAITING_HELLO
        private val helloBuf = ByteArrayOutputStream(64)

        private val headerBuf = ByteArray(MICWIRE_FRAME_HEADER_LEN)
        private var headerFilled = 0
        private var currentFrameType: Byte = 0
        private var payloadBuf: ByteArray? = null
        private var payloadFilled = 0

        /** Carried trailing odd byte (`0..255`), or `-1` when aligned. */
        private var oddPcmByte: Int = -1

        fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): List<SpeakerEvent> {
            if (stage == Stage.FAILED || length <= 0) return emptyList()
            val events = ArrayList<SpeakerEvent>(2)
            var pos = offset
            val end = offset + length

            while (pos < end && stage != Stage.FAILED) {
                when (stage) {
                    Stage.WAITING_HELLO -> {
                        var newlineIndex = -1
                        for (i in pos until end) {
                            if (bytes[i] == '\n'.code.toByte()) {
                                newlineIndex = i
                                break
                            }
                        }
                        if (newlineIndex == -1) {
                            val chunkLen = end - pos
                            if (helloBuf.size() + chunkLen > MICWIRE_MAX_HELLO_BYTES) {
                                stage = Stage.FAILED
                                events += SpeakerEvent.Error("speaker hello exceeds $MICWIRE_MAX_HELLO_BYTES bytes")
                                break
                            }
                            helloBuf.write(bytes, pos, chunkLen)
                            pos = end
                        } else {
                            val linePartLen = newlineIndex - pos
                            // Include the newline in the 1024-byte limit check.
                            if (helloBuf.size() + linePartLen + 1 > MICWIRE_MAX_HELLO_BYTES) {
                                stage = Stage.FAILED
                                events += SpeakerEvent.Error("speaker hello exceeds $MICWIRE_MAX_HELLO_BYTES bytes")
                                break
                            }
                            helloBuf.write(bytes, pos, linePartLen)
                            pos = newlineIndex + 1
                            val line = helloBuf.toByteArray().toString(Charsets.UTF_8)
                            helloBuf.reset()
                            when (val parsed = parseMicwireSpeakerHello(line)) {
                                is HelloResult.Ok -> {
                                    stage = Stage.READING_FRAMES
                                    events += SpeakerEvent.Hello(parsed.sampleRate)
                                }
                                is HelloResult.Error -> {
                                    stage = Stage.FAILED
                                    events += SpeakerEvent.Error(parsed.reason)
                                }
                            }
                        }
                    }

                    Stage.READING_FRAMES -> {
                        val activePayload = payloadBuf
                        if (activePayload == null) {
                            val need = MICWIRE_FRAME_HEADER_LEN - headerFilled
                            val take = minOf(need, end - pos)
                            System.arraycopy(bytes, pos, headerBuf, headerFilled, take)
                            headerFilled += take
                            pos += take
                            if (headerFilled == MICWIRE_FRAME_HEADER_LEN) {
                                val type = headerBuf[0]
                                val payloadLen = readUint32LE(headerBuf, 1)
                                headerFilled = 0
                                when (type) {
                                    MICWIRE_FRAME_AUDIO -> {
                                        if (payloadLen > MICWIRE_MAX_PAYLOAD) {
                                            stage = Stage.FAILED
                                            events += SpeakerEvent.Error("audio frame exceeds maximum payload")
                                        } else if (payloadLen > 0L) {
                                            currentFrameType = type
                                            payloadBuf = ByteArray(payloadLen.toInt())
                                            payloadFilled = 0
                                        }
                                    }

                                    MICWIRE_FRAME_CLEAR -> {
                                        if (payloadLen != 0L) {
                                            stage = Stage.FAILED
                                            events += SpeakerEvent.Error("clear frame must have empty payload")
                                        } else {
                                            oddPcmByte = -1
                                            events += SpeakerEvent.Clear
                                        }
                                    }

                                    else -> {
                                        stage = Stage.FAILED
                                        val hex = (type.toInt() and 0xFF).toString(16).padStart(2, '0')
                                        events += SpeakerEvent.Error("unknown speaker frame type 0x$hex")
                                    }
                                }
                            }
                        } else {
                            val need = activePayload.size - payloadFilled
                            val take = minOf(need, end - pos)
                            System.arraycopy(bytes, pos, activePayload, payloadFilled, take)
                            payloadFilled += take
                            pos += take
                            if (payloadFilled == activePayload.size) {
                                payloadBuf = null
                                payloadFilled = 0
                                if (currentFrameType == MICWIRE_FRAME_AUDIO) {
                                    alignPcm(activePayload)?.let { events += SpeakerEvent.Audio(it) }
                                }
                            }
                        }
                    }

                    Stage.FAILED -> break
                }
            }
            return events
        }

        private fun alignPcm(raw: ByteArray): ByteArray? {
            if (raw.isEmpty()) return null
            val hasCarry = oddPcmByte >= 0
            val total = raw.size + if (hasCarry) 1 else 0
            val alignedLen = total and 1.inv()
            val newOdd = if ((total and 1) == 1) (raw[raw.size - 1].toInt() and 0xFF) else -1
            if (alignedLen == 0) {
                oddPcmByte = newOdd
                return null
            }
            val out = ByteArray(alignedLen)
            var outOffset = 0
            if (hasCarry) {
                out[0] = oddPcmByte.toByte()
                outOffset = 1
            }
            val copyFromRaw = alignedLen - outOffset
            System.arraycopy(raw, 0, out, outOffset, copyFromRaw)
            oddPcmByte = newOdd
            return out
        }
    }
}
