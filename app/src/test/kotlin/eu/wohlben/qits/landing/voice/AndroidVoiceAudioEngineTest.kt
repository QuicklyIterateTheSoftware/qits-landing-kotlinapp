package eu.wohlben.qits.landing.voice

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AndroidVoiceAudioEngineTest {

    private class FakeCaptureEffect(
        private val enableStatus: Int = 0,
        private val enableError: RuntimeException? = null,
        private val releaseError: RuntimeException? = null,
    ) : VoiceCaptureEffect {
        val enabledCalls = mutableListOf<Boolean>()
        var releaseCount = 0

        override fun setEnabled(enabled: Boolean): Int {
            enabledCalls += enabled
            enableError?.let { throw it }
            return enableStatus
        }

        override fun release() {
            releaseCount++
            releaseError?.let { throw it }
        }
    }

    private class FakeCaptureEffectFactory(
        private val aecAvailable: () -> Boolean = { true },
        private val aecCreate: (Int) -> VoiceCaptureEffect? = { FakeCaptureEffect() },
        private val agcAvailable: () -> Boolean = { true },
        private val agcCreate: (Int) -> VoiceCaptureEffect? = { FakeCaptureEffect() },
    ) : VoiceCaptureEffectFactory {
        val aecSessionIds = mutableListOf<Int>()
        val agcSessionIds = mutableListOf<Int>()

        override fun isAecAvailable(): Boolean = aecAvailable()

        override fun createAec(audioSessionId: Int): VoiceCaptureEffect? {
            aecSessionIds += audioSessionId
            return aecCreate(audioSessionId)
        }

        override fun isAgcAvailable(): Boolean = agcAvailable()

        override fun createAgc(audioSessionId: Int): VoiceCaptureEffect? {
            agcSessionIds += audioSessionId
            return agcCreate(audioSessionId)
        }
    }

    @Test
    fun `attaches enables and idempotently releases both AEC and AGC when available`() {
        val aec = FakeCaptureEffect()
        val agc = FakeCaptureEffect()
        val factory = FakeCaptureEffectFactory(
            aecCreate = { aec },
            agcCreate = { agc },
        )
        val logs = mutableListOf<String>()

        val effects = VoiceCaptureEffects.attach(sessionId = 42, factory = factory, log = logs::add)

        assertEquals(listOf(42), factory.aecSessionIds)
        assertEquals(listOf(42), factory.agcSessionIds)
        assertEquals(listOf(true), aec.enabledCalls)
        assertEquals(listOf(true), agc.enabledCalls)
        assertTrue(effects.hasEchoCanceler)
        assertTrue(effects.hasAutomaticGainControl)
        assertEquals(0, aec.releaseCount)
        assertEquals(0, agc.releaseCount)
        assertTrue(logs.isEmpty())

        effects.release()
        assertEquals(1, aec.releaseCount)
        assertEquals(1, agc.releaseCount)
        assertFalse(effects.hasEchoCanceler)
        assertFalse(effects.hasAutomaticGainControl)

        // Second release must be a no-op.
        effects.release()
        assertEquals(1, aec.releaseCount)
        assertEquals(1, agc.releaseCount)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `skips create when AEC or AGC is unavailable while attaching the other`() {
        val agcOnly = FakeCaptureEffect()
        val noAecFactory = FakeCaptureEffectFactory(
            aecAvailable = { false },
            aecCreate = { error("createAec must not be called when unavailable") },
            agcCreate = { agcOnly },
        )
        val logs1 = mutableListOf<String>()
        val effects1 = VoiceCaptureEffects.attach(sessionId = 7, factory = noAecFactory, log = logs1::add)

        assertTrue(noAecFactory.aecSessionIds.isEmpty())
        assertEquals(listOf(7), noAecFactory.agcSessionIds)
        assertFalse(effects1.hasEchoCanceler)
        assertTrue(effects1.hasAutomaticGainControl)
        assertEquals(listOf(true), agcOnly.enabledCalls)
        assertTrue(logs1.isEmpty())
        effects1.release()
        assertEquals(1, agcOnly.releaseCount)

        val aecOnly = FakeCaptureEffect()
        val noAgcFactory = FakeCaptureEffectFactory(
            aecCreate = { aecOnly },
            agcAvailable = { false },
            agcCreate = { error("createAgc must not be called when unavailable") },
        )
        val logs2 = mutableListOf<String>()
        val effects2 = VoiceCaptureEffects.attach(sessionId = 8, factory = noAgcFactory, log = logs2::add)

        assertEquals(listOf(8), noAgcFactory.aecSessionIds)
        assertTrue(noAgcFactory.agcSessionIds.isEmpty())
        assertTrue(effects2.hasEchoCanceler)
        assertFalse(effects2.hasAutomaticGainControl)
        assertEquals(listOf(true), aecOnly.enabledCalls)
        assertTrue(logs2.isEmpty())
        effects2.release()
        assertEquals(1, aecOnly.releaseCount)
    }

    @Test
    fun `handles null create and throwing isAvailable or create without blocking sibling effect`() {
        // createAec returns null -> logs and still attaches AGC.
        val agc1 = FakeCaptureEffect()
        val logs1 = mutableListOf<String>()
        val effects1 = VoiceCaptureEffects.attach(
            sessionId = 11,
            factory = FakeCaptureEffectFactory(aecCreate = { null }, agcCreate = { agc1 }),
            log = logs1::add,
        )
        assertFalse(effects1.hasEchoCanceler)
        assertTrue(effects1.hasAutomaticGainControl)
        assertTrue(logs1.any { it.contains("AcousticEchoCanceler") && it.contains("null") })
        effects1.release()
        assertEquals(1, agc1.releaseCount)

        // isAgcAvailable throws UnsupportedOperationException -> logs and still attaches AEC.
        val aec2 = FakeCaptureEffect()
        val logs2 = mutableListOf<String>()
        val effects2 = VoiceCaptureEffects.attach(
            sessionId = 12,
            factory = FakeCaptureEffectFactory(
                aecCreate = { aec2 },
                agcAvailable = { throw UnsupportedOperationException("no agc") },
            ),
            log = logs2::add,
        )
        assertTrue(effects2.hasEchoCanceler)
        assertFalse(effects2.hasAutomaticGainControl)
        assertTrue(logs2.any { it.contains("AutomaticGainControl") && it.contains("no agc") })
        effects2.release()
        assertEquals(1, aec2.releaseCount)

        // createAec throws IllegalStateException -> logs and still attaches AGC.
        val agc3 = FakeCaptureEffect()
        val logs3 = mutableListOf<String>()
        val effects3 = VoiceCaptureEffects.attach(
            sessionId = 13,
            factory = FakeCaptureEffectFactory(
                aecCreate = { throw IllegalStateException("hal busy") },
                agcCreate = { agc3 },
            ),
            log = logs3::add,
        )
        assertFalse(effects3.hasEchoCanceler)
        assertTrue(effects3.hasAutomaticGainControl)
        assertTrue(logs3.any { it.contains("AcousticEchoCanceler") && it.contains("hal busy") })
        effects3.release()
        assertEquals(1, agc3.releaseCount)

        // createAgc throws RuntimeException -> logs and still attaches AEC.
        val aec4 = FakeCaptureEffect()
        val logs4 = mutableListOf<String>()
        val effects4 = VoiceCaptureEffects.attach(
            sessionId = 14,
            factory = FakeCaptureEffectFactory(
                aecCreate = { aec4 },
                agcCreate = { throw RuntimeException("driver fault") },
            ),
            log = logs4::add,
        )
        assertTrue(effects4.hasEchoCanceler)
        assertFalse(effects4.hasAutomaticGainControl)
        assertTrue(logs4.any { it.contains("AutomaticGainControl") && it.contains("driver fault") })
        effects4.release()
        assertEquals(1, aec4.releaseCount)
    }

    @Test
    fun `immediately releases handle when setEnabled throws or returns non-zero without leaking`() {
        // AEC setEnabled throws -> released immediately during attach; AGC succeeds.
        val throwingAec = FakeCaptureEffect(enableError = IllegalStateException("dead object"))
        val goodAgc = FakeCaptureEffect()
        val logs1 = mutableListOf<String>()
        val effects1 = VoiceCaptureEffects.attach(
            sessionId = 21,
            factory = FakeCaptureEffectFactory(aecCreate = { throwingAec }, agcCreate = { goodAgc }),
            log = logs1::add,
        )
        assertEquals(1, throwingAec.releaseCount)
        assertFalse(effects1.hasEchoCanceler)
        assertTrue(effects1.hasAutomaticGainControl)
        assertTrue(logs1.any { it.contains("AcousticEchoCanceler") && it.contains("dead object") })
        effects1.release()
        assertEquals(1, throwingAec.releaseCount)
        assertEquals(1, goodAgc.releaseCount)

        // AGC setEnabled returns non-zero (-5 ERROR_INVALID_OPERATION) -> released immediately; AEC succeeds.
        val goodAec = FakeCaptureEffect()
        val failingStatusAgc = FakeCaptureEffect(enableStatus = -5)
        val logs2 = mutableListOf<String>()
        val effects2 = VoiceCaptureEffects.attach(
            sessionId = 22,
            factory = FakeCaptureEffectFactory(aecCreate = { goodAec }, agcCreate = { failingStatusAgc }),
            log = logs2::add,
        )
        assertEquals(1, failingStatusAgc.releaseCount)
        assertTrue(effects2.hasEchoCanceler)
        assertFalse(effects2.hasAutomaticGainControl)
        assertTrue(logs2.any { it.contains("AutomaticGainControl") && it.contains("-5") })
        effects2.release()
        assertEquals(1, goodAec.releaseCount)
        assertEquals(1, failingStatusAgc.releaseCount)

        // Even if cleanup release() throws after setEnabled failure, sibling still attaches.
        val doubleFailAec = FakeCaptureEffect(
            enableError = RuntimeException("enable failed"),
            releaseError = RuntimeException("release failed"),
        )
        val siblingAgc = FakeCaptureEffect()
        val logs3 = mutableListOf<String>()
        val effects3 = VoiceCaptureEffects.attach(
            sessionId = 23,
            factory = FakeCaptureEffectFactory(aecCreate = { doubleFailAec }, agcCreate = { siblingAgc }),
            log = logs3::add,
        )
        assertEquals(1, doubleFailAec.releaseCount)
        assertFalse(effects3.hasEchoCanceler)
        assertTrue(effects3.hasAutomaticGainControl)
        assertTrue(logs3.any { it.contains("enable failed") })
        effects3.release()
        assertEquals(1, siblingAgc.releaseCount)
    }

    @Test
    fun `releases AEC and AGC independently when either release throws`() {
        val throwingAec = FakeCaptureEffect(releaseError = IllegalStateException("aec release boom"))
        val okAgc = FakeCaptureEffect()
        val logs1 = mutableListOf<String>()
        val effects1 = VoiceCaptureEffects.attach(
            sessionId = 31,
            factory = FakeCaptureEffectFactory(aecCreate = { throwingAec }, agcCreate = { okAgc }),
            log = logs1::add,
        )
        effects1.release()
        assertEquals(1, throwingAec.releaseCount)
        assertEquals(1, okAgc.releaseCount)
        assertTrue(logs1.any { it.contains("AcousticEchoCanceler") && it.contains("aec release boom") })

        val okAec = FakeCaptureEffect()
        val throwingAgc = FakeCaptureEffect(releaseError = RuntimeException("agc release boom"))
        val logs2 = mutableListOf<String>()
        val effects2 = VoiceCaptureEffects.attach(
            sessionId = 32,
            factory = FakeCaptureEffectFactory(aecCreate = { okAec }, agcCreate = { throwingAgc }),
            log = logs2::add,
        )
        effects2.release()
        assertEquals(1, okAec.releaseCount)
        assertEquals(1, throwingAgc.releaseCount)
        assertTrue(logs2.any { it.contains("AutomaticGainControl") && it.contains("agc release boom") })

        // Repeated release does not invoke throwing handles again.
        effects2.release()
        assertEquals(1, okAec.releaseCount)
        assertEquals(1, throwingAgc.releaseCount)
    }

    @Test
    fun `computeMicBufferSizeBytes rejects non-positive minBufferSize and enforces floor and even alignment`() {
        assertThrows(IllegalStateException::class.java) { computeMicBufferSizeBytes(0) }
        assertThrows(IllegalStateException::class.java) { computeMicBufferSizeBytes(-1) }
        assertThrows(IllegalStateException::class.java) { computeMicBufferSizeBytes(-2) }

        // Below 8-chunk floor -> uses MIC_CHUNK_BYTES * 8 (5120 bytes).
        assertEquals(AudioBridgeProtocol.MIC_CHUNK_BYTES * 8, computeMicBufferSizeBytes(1280))
        // Above 8-chunk floor -> uses minBufferSize * 2.
        assertEquals(8192, computeMicBufferSizeBytes(4096))
        // Odd minBufferSize still yields even-aligned result >= max(minBuf * 2, chunkBytes * 8).
        val oddMin = computeMicBufferSizeBytes(3001)
        assertEquals(6002, oddMin)
        assertEquals(0, oddMin % 2)
        // Custom odd chunkBytes still yields even-aligned result >= chunkBytes * 8.
        val oddChunk = computeMicBufferSizeBytes(10, chunkBytes = 15)
        assertTrue(oddChunk >= 120)
        assertEquals(0, oddChunk % 2)
    }

    @Test
    fun `pumpMicCapture assembles partial reads into exact copied 640-byte frames and ignores zero reads`() {
        val frame1Expected = ByteArray(AudioBridgeProtocol.MIC_CHUNK_BYTES) { (it % 251).toByte() }
        val frame2Expected = ByteArray(AudioBridgeProtocol.MIC_CHUNK_BYTES) { ((it * 7 + 3) % 251).toByte() }
        val stream = frame1Expected + frame2Expected
        val readPlan = ArrayDeque(listOf(0, 100, 0, 200, 340, 0, 640, 128))
        var streamPos = 0
        var stopped = false
        val emitted = mutableListOf<ByteArray>()
        val logs = mutableListOf<String>()

        pumpMicCapture(
            isStopped = { stopped },
            readInto = { buffer, offset, length ->
                if (readPlan.isEmpty()) {
                    stopped = true
                    0
                } else {
                    val requested = readPlan.removeFirst()
                    if (requested == 0) {
                        0
                    } else if (streamPos >= stream.size) {
                        // Trailing partial bytes before stop must not be emitted.
                        val partial = minOf(requested, length)
                        for (i in 0 until partial) buffer[offset + i] = 0x7F
                        stopped = true
                        partial
                    } else {
                        val toCopy = minOf(requested, length, stream.size - streamPos)
                        System.arraycopy(stream, streamPos, buffer, offset, toCopy)
                        streamPos += toCopy
                        toCopy
                    }
                }
            },
            onMicFrame = { emitted += it },
            log = logs::add,
        )

        assertEquals(2, emitted.size)
        assertNotSame(emitted[0], emitted[1])
        assertArrayEquals(frame1Expected, emitted[0])
        assertArrayEquals(frame2Expected, emitted[1])
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `pumpMicCapture exits cleanly on negative read error or exception without emitting partial frame`() {
        val emittedOnError = mutableListOf<ByteArray>()
        val errorLogs = mutableListOf<String>()
        var errorStep = 0
        pumpMicCapture(
            isStopped = { false },
            readInto = { buffer, offset, _ ->
                when (errorStep++) {
                    0 -> {
                        for (i in 0 until 300) buffer[offset + i] = 0x11
                        300
                    }
                    else -> -3
                }
            },
            onMicFrame = { emittedOnError += it },
            log = errorLogs::add,
        )
        assertTrue(emittedOnError.isEmpty())
        assertTrue(errorLogs.any { it.contains("-3") })

        val emittedOnException = mutableListOf<ByteArray>()
        val exceptionLogs = mutableListOf<String>()
        var exStep = 0
        pumpMicCapture(
            isStopped = { false },
            readInto = { buffer, offset, _ ->
                when (exStep++) {
                    0 -> {
                        for (i in 0 until 200) buffer[offset + i] = 0x22
                        200
                    }
                    else -> throw IllegalStateException("audio record released")
                }
            },
            onMicFrame = { emittedOnException += it },
            log = exceptionLogs::add,
        )
        assertTrue(emittedOnException.isEmpty())
        assertTrue(exceptionLogs.any { it.contains("audio record released") })
    }
}
