package eu.wohlben.qits.landing.voice

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AudioBridgeProtocolTest {

    @Test
    fun `encodes and decodes outer frames with big-endian uint32 streamId`() {
        val largeStreamId = 0x8000_0005L
        val payload = byteArrayOf(1, 2, 3, 4)

        val open = AudioBridgeProtocol.encodeOuterFrame(AudioBridgeProtocol.FRAME_OPEN, 1L)
        assertEquals(5, open.size)
        assertArrayEquals(byteArrayOf(0x01, 0, 0, 0, 1), open)
        assertEquals(AudioBridgeProtocol.OuterFrame(AudioBridgeProtocol.FRAME_OPEN, 1L, ByteArray(0)), AudioBridgeProtocol.decodeOuterFrame(open))

        val data = AudioBridgeProtocol.encodeOuterFrame(AudioBridgeProtocol.FRAME_DATA, largeStreamId, payload)
        assertArrayEquals(
            byteArrayOf(0x02, 0x80.toByte(), 0x00, 0x00, 0x05, 1, 2, 3, 4),
            data,
        )
        assertEquals(
            AudioBridgeProtocol.OuterFrame(AudioBridgeProtocol.FRAME_DATA, largeStreamId, payload),
            AudioBridgeProtocol.decodeOuterFrame(data),
        )

        val close = AudioBridgeProtocol.encodeOuterFrame(AudioBridgeProtocol.FRAME_CLOSE, 42L)
        assertEquals(
            AudioBridgeProtocol.OuterFrame(AudioBridgeProtocol.FRAME_CLOSE, 42L, ByteArray(0)),
            AudioBridgeProtocol.decodeOuterFrame(close),
        )
    }

    @Test
    fun `rejects malformed outer frames and streamId 0`() {
        assertNull(AudioBridgeProtocol.decodeOuterFrame(ByteArray(0)))
        assertNull(AudioBridgeProtocol.decodeOuterFrame(byteArrayOf(0x01, 0, 0, 0)))
        assertNull(AudioBridgeProtocol.decodeOuterFrame(byteArrayOf(0x01, 0, 0, 0, 0)))
        assertNull(AudioBridgeProtocol.decodeOuterFrame(byteArrayOf(0x05, 0, 0, 0, 1)))
        assertNull(AudioBridgeProtocol.decodeOuterFrame(byteArrayOf(0x00, 0, 0, 0, 1)))
    }

    @Test
    fun `splits outer DATA payloads larger than 32768 bytes`() {
        val payload = ByteArray(AudioBridgeProtocol.MAX_OUTER_PAYLOAD * 2 + 17) { (it % 251).toByte() }
        val frames = AudioBridgeProtocol.encodeOuterDataFrames(7L, payload)

        assertEquals(3, frames.size)
        val decoded = frames.map { AudioBridgeProtocol.decodeOuterFrame(it)!! }
        assertEquals(listOf(32768, 32768, 17), decoded.map { it.payload.size })
        assertTrue(decoded.all { it.kind == AudioBridgeProtocol.FRAME_DATA && it.streamId == 7L })

        val reassembled = decoded.fold(ByteArray(0)) { acc, frame -> acc + frame.payload }
        assertArrayEquals(payload, reassembled)
        assertTrue(AudioBridgeProtocol.encodeOuterDataFrames(7L, ByteArray(0)).isEmpty())
    }

    @Test
    fun `truncates RESET reason safely on UTF-8 code-point boundaries and strips newlines`() {
        // 4-byte emoji repeated 70 times = 280 bytes; must fit cleanly in <= 256 bytes (64 * 4 = 256).
        val emoji = "\uD83C\uDF99" // U+1F399 (4 UTF-8 bytes, 2 UTF-16 code units)
        val reset = AudioBridgeProtocol.encodeOuterReset(3L, "line1\nline2\r\n" + emoji.repeat(70))
        val decoded = AudioBridgeProtocol.decodeOuterFrame(reset)!!

        assertEquals(AudioBridgeProtocol.FRAME_RESET, decoded.kind)
        assertEquals(3L, decoded.streamId)
        assertTrue(decoded.payload.size <= AudioBridgeProtocol.MAX_RESET_REASON_BYTES)
        val reason = decoded.payload.toString(Charsets.UTF_8)
        assertTrue(!reason.contains('\n') && !reason.contains('\r'))
        assertTrue(reason.startsWith("line1 line2"))
        // Round-tripping UTF-8 must produce identical bytes (no broken replacement chars).
        assertArrayEquals(decoded.payload, reason.toByteArray(Charsets.UTF_8))
    }

    @Test
    fun `matches JETSKI-AUDIO prefix for partial, full, and mismatching bytes`() {
        assertEquals(
            AudioBridgeProtocol.PrefixMatch.PARTIAL,
            AudioBridgeProtocol.matchMicwirePrefix("JETSKI".toByteArray(Charsets.US_ASCII)),
        )
        assertEquals(
            AudioBridgeProtocol.PrefixMatch.FULL,
            AudioBridgeProtocol.matchMicwirePrefix("JETSKI-AUDIO/1 speaker rate=24000\n".toByteArray(Charsets.US_ASCII)),
        )
        assertEquals(
            AudioBridgeProtocol.PrefixMatch.MISMATCH,
            AudioBridgeProtocol.matchMicwirePrefix("JETSKI-AUDIO/2 ".toByteArray(Charsets.US_ASCII)),
        )
        assertEquals(
            AudioBridgeProtocol.PrefixMatch.MISMATCH,
            AudioBridgeProtocol.matchMicwirePrefix(byteArrayOf(0x00, 0x01)),
        )
    }

    @Test
    fun `parses valid speaker hellos and rejects invalid ones`() {
        assertEquals(
            AudioBridgeProtocol.HelloResult.Ok(24_000),
            AudioBridgeProtocol.parseMicwireSpeakerHello("JETSKI-AUDIO/1 speaker rate=24000"),
        )
        assertEquals(
            AudioBridgeProtocol.HelloResult.Ok(1),
            AudioBridgeProtocol.parseMicwireSpeakerHello("JETSKI-AUDIO/1 speaker rate=1\r"),
        )
        assertEquals(
            AudioBridgeProtocol.HelloResult.Ok(384_000),
            AudioBridgeProtocol.parseMicwireSpeakerHello("JETSKI-AUDIO/1 speaker rate=384000"),
        )

        val invalid = listOf(
            "",
            " JETSKI-AUDIO/1 speaker rate=24000",
            "JETSKI-AUDIO/1 speaker rate=0",
            "JETSKI-AUDIO/1 speaker rate=384001",
            "JETSKI-AUDIO/1 speaker rate=-24000",
            "JETSKI-AUDIO/1 speaker rate=24k",
            "JETSKI-AUDIO/1 mic rate=16000",
            "JETSKI-AUDIO/2 speaker rate=24000",
            "JETSKI-AUDIO/1 speaker",
            "JETSKI-AUDIO/1 speaker rate=24000 extra",
            "JETSKI-AUDIO/1 speaker channels=1",
        )
        for (line in invalid) {
            assertTrue(
                AudioBridgeProtocol.parseMicwireSpeakerHello(line) is AudioBridgeProtocol.HelloResult.Error,
                "Expected error for '$line'",
            )
        }
    }

    @Test
    fun `encodes micwire OK and ERR replies with 235-byte UTF-8 reason limit`() {
        assertEquals("JETSKI-AUDIO/1 OK\n", AudioBridgeProtocol.encodeMicwireOk().toString(Charsets.US_ASCII))

        val err = AudioBridgeProtocol.encodeMicwireErr("bad\nreason " + "ü".repeat(150))
        val text = err.toString(Charsets.UTF_8)
        assertTrue(text.startsWith("JETSKI-AUDIO/1 ERR "))
        assertTrue(text.endsWith("\n"))
        val reasonPart = text.removePrefix("JETSKI-AUDIO/1 ERR ").removeSuffix("\n")
        assertTrue(!reasonPart.contains('\n'))
        assertTrue(reasonPart.toByteArray(Charsets.UTF_8).size <= AudioBridgeProtocol.MICWIRE_MAX_ERR_REASON_BYTES)
        assertArrayEquals(reasonPart.toByteArray(Charsets.UTF_8), reasonPart.toByteArray(Charsets.UTF_8))
    }

    @Test
    fun `reassembles LE audio and clear frames across arbitrary splits and carries odd PCM bytes`() {
        val parser = AudioBridgeProtocol.MicwireSpeakerParser()
        val hello = "JETSKI-AUDIO/1 speaker rate=24000\n".toByteArray(Charsets.US_ASCII)
        // Frame 1: 5 bytes of PCM -> emits 4 bytes, carries 0x55
        val frame1 = micwireFrame(AudioBridgeProtocol.MICWIRE_FRAME_AUDIO, byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55))
        // Frame 2: 3 bytes of PCM -> prepends 0x55 -> emits 4 bytes (0x55, 0x66, 0x77, 0x88)
        val frame2 = micwireFrame(AudioBridgeProtocol.MICWIRE_FRAME_AUDIO, byteArrayOf(0x66, 0x77, 0x88.toByte()))
        // Frame 3: 1 byte of PCM -> carried (0x99), emits nothing yet
        val frame3 = micwireFrame(AudioBridgeProtocol.MICWIRE_FRAME_AUDIO, byteArrayOf(0x99.toByte()))
        // Frame 4: Clear -> discards carried 0x99 and emits Clear
        val frame4 = micwireFrame(AudioBridgeProtocol.MICWIRE_FRAME_CLEAR, ByteArray(0))
        // Frame 5: 2 bytes of PCM -> starts fresh without 0x99
        val frame5 = micwireFrame(AudioBridgeProtocol.MICWIRE_FRAME_AUDIO, byteArrayOf(0xAA.toByte(), 0xBB.toByte()))

        val stream = hello + frame1 + frame2 + frame3 + frame4 + frame5
        val events = mutableListOf<AudioBridgeProtocol.SpeakerEvent>()
        // Feed 1 byte at a time to exercise every header/payload split boundary.
        for (b in stream) {
            events += parser.feed(byteArrayOf(b))
        }

        assertEquals(
            listOf(
                AudioBridgeProtocol.SpeakerEvent.Hello(24_000),
                AudioBridgeProtocol.SpeakerEvent.Audio(byteArrayOf(0x11, 0x22, 0x33, 0x44)),
                AudioBridgeProtocol.SpeakerEvent.Audio(byteArrayOf(0x55, 0x66, 0x77, 0x88.toByte())),
                AudioBridgeProtocol.SpeakerEvent.Clear,
                AudioBridgeProtocol.SpeakerEvent.Audio(byteArrayOf(0xAA.toByte(), 0xBB.toByte())),
            ),
            events,
        )
    }

    @Test
    fun `rejects oversized hello, oversized audio payload, non-empty clear, and unknown frame types`() {
        val longHelloParser = AudioBridgeProtocol.MicwireSpeakerParser()
        val tooLong = ("JETSKI-AUDIO/1 speaker rate=24000 " + "x".repeat(1025) + "\n").toByteArray(Charsets.US_ASCII)
        val longEvents = longHelloParser.feed(tooLong)
        assertTrue(longEvents.single() is AudioBridgeProtocol.SpeakerEvent.Error)

        val oversizedParser = AudioBridgeProtocol.MicwireSpeakerParser()
        val hello = "JETSKI-AUDIO/1 speaker rate=24000\n".toByteArray(Charsets.US_ASCII)
        val badLenHeader = ByteArray(5).apply {
            this[0] = AudioBridgeProtocol.MICWIRE_FRAME_AUDIO
            AudioBridgeProtocol.writeUint32LE(this, 1, AudioBridgeProtocol.MICWIRE_MAX_PAYLOAD.toLong() + 1L)
        }
        val oversizedEvents = oversizedParser.feed(hello + badLenHeader)
        assertEquals(AudioBridgeProtocol.SpeakerEvent.Hello(24_000), oversizedEvents[0])
        assertTrue(oversizedEvents[1] is AudioBridgeProtocol.SpeakerEvent.Error)

        val nonEmptyClearParser = AudioBridgeProtocol.MicwireSpeakerParser()
        val nonEmptyClear = micwireFrame(AudioBridgeProtocol.MICWIRE_FRAME_CLEAR, byteArrayOf(0x01))
        val clearEvents = nonEmptyClearParser.feed(hello + nonEmptyClear)
        assertEquals(AudioBridgeProtocol.SpeakerEvent.Hello(24_000), clearEvents[0])
        assertTrue(clearEvents[1] is AudioBridgeProtocol.SpeakerEvent.Error)

        val unknownTypeParser = AudioBridgeProtocol.MicwireSpeakerParser()
        val unknown = micwireFrame('X'.code.toByte(), ByteArray(0))
        val unknownEvents = unknownTypeParser.feed(hello + unknown)
        assertEquals(AudioBridgeProtocol.SpeakerEvent.Hello(24_000), unknownEvents[0])
        assertTrue(unknownEvents[1] is AudioBridgeProtocol.SpeakerEvent.Error)
    }

    private fun micwireFrame(type: Byte, payload: ByteArray): ByteArray {
        val out = ByteArray(5 + payload.size)
        out[0] = type
        AudioBridgeProtocol.writeUint32LE(out, 1, payload.size.toLong())
        System.arraycopy(payload, 0, out, 5, payload.size)
        return out
    }
}
