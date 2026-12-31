package eu.wohlben.qits.landing.voice

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceLiveSessionTest {

    private val agent = VoiceAgentRef("agent-1", "demo-4")

    private class FakeSocket : VoiceAudioSocket {
        val sent = mutableListOf<ByteArray>()
        val closedWith = mutableListOf<Pair<Int, String?>>()
        var listener: VoiceAudioSocketListener? = null

        override fun sendBinary(bytes: ByteArray): Boolean {
            sent += bytes.copyOf()
            return true
        }

        override fun close(code: Int, reason: String?) {
            closedWith += code to reason
        }
    }

    private class FakeSocketFactory : VoiceAudioSocketFactory {
        val connections = mutableListOf<Pair<String, FakeSocket>>()

        override fun connect(agentId: String, listener: VoiceAudioSocketListener): VoiceAudioSocket {
            val socket = FakeSocket().also { it.listener = listener }
            connections += agentId to socket
            return socket
        }

        val lastSocket: FakeSocket get() = connections.last().second
    }

    private class FakeTerminalControl : VoiceTerminalControl {
        val commands = mutableListOf<Pair<String, String>>()

        override suspend fun sendCommand(agentId: String, command: String): Boolean {
            commands += agentId to command
            return true
        }
    }

    private class FakeAudioEngine : VoiceAudioEngine {
        var started = 0
        var stopped = 0
        var micCallback: ((ByteArray) -> Unit)? = null
        val configuredRates = mutableListOf<Int>()
        val playedPcm = mutableListOf<ByteArray>()
        var clears = 0
        var failStartWith: Exception? = null

        override fun start(onMicFrame: (ByteArray) -> Unit) {
            failStartWith?.let { throw it }
            started++
            micCallback = onMicFrame
        }

        override fun configureSpeaker(sampleRate: Int) {
            configuredRates += sampleRate
        }

        override fun writeSpeaker(pcm16le: ByteArray) {
            playedPcm += pcm16le.copyOf()
        }

        override fun clearSpeaker() {
            clears++
        }

        override fun stop() {
            stopped++
            micCallback = null
        }
    }

    private class TestHarness(
        scope: TestScope,
        var onStartServiceError: RuntimeException? = null,
    ) {
        val sockets = FakeSocketFactory()
        val terminal = FakeTerminalControl()
        val engines = mutableListOf<FakeAudioEngine>()
        var keepAliveHeld = 0
        var keepAliveAcquires = 0
        var keepAliveReleases = 0
        var serviceStarts = 0
        var serviceStops = 0

        val controller = VoiceLiveController(
            socketFactory = sockets,
            terminalControl = terminal,
            audioEngineFactory = { FakeAudioEngine().also { engines += it } },
            scope = scope.backgroundScope,
            acquireKeepAlive = {
                keepAliveAcquires++
                keepAliveHeld++
                var released = false
                AutoCloseable {
                    if (!released) {
                        released = true
                        keepAliveHeld--
                        keepAliveReleases++
                    }
                }
            },
            onStartService = {
                serviceStarts++
                onStartServiceError?.let { throw it }
            },
            onStopService = { serviceStops++ },
        )

        val engine: FakeAudioEngine get() = engines.last()
    }

    @Test
    fun `full lifecycle opens socket sends voice live classifies mic and speaker mutes clears and stops`() = runTest {
        val h = TestHarness(this)

        h.controller.start(agent)
        assertEquals(VoiceLiveState.Connecting(agent), h.controller.state.value)
        assertEquals(1, h.keepAliveHeld)
        assertEquals(1, h.serviceStarts)
        assertEquals(1, h.sockets.connections.size)

        // Open /audio socket -> starts audio engine, transitions to Live, sends "/voice live\r" (no resize).
        val ws = h.sockets.lastSocket
        ws.listener!!.onOpen()
        runCurrent()

        assertEquals(1, h.engine.started)
        assertEquals(listOf("agent-1" to "/voice live\r"), h.terminal.commands)
        assertInstanceOf(VoiceLiveState.Live::class.java, h.controller.state.value)

        // Stream 1 opens and receives no bytes for 150 ms -> classified as MIC.
        ws.listener!!.onBinary(AudioBridgeProtocol.encodeOuterFrame(AudioBridgeProtocol.FRAME_OPEN, 1L))
        advanceTimeBy(AudioBridgeProtocol.MIC_CLASSIFICATION_DELAY_MS)
        runCurrent()
        assertEquals(1, (h.controller.state.value as VoiceLiveState.Live).activeMicStreams)

        // Mic emits 640-byte frame -> forwarded as DATA on stream 1.
        val liveMic = ByteArray(AudioBridgeProtocol.MIC_CHUNK_BYTES) { 0x2A }
        h.engine.micCallback!!.invoke(liveMic)
        val firstMicFrame = AudioBridgeProtocol.decodeOuterFrame(ws.sent.last())!!
        assertEquals(AudioBridgeProtocol.FRAME_DATA, firstMicFrame.kind)
        assertEquals(1L, firstMicFrame.streamId)
        assertArrayEquals(liveMic, firstMicFrame.payload)

        // Mute -> keeps session alive, transmits zeroed 640-byte silence frame instead of live samples.
        h.controller.toggleMute()
        assertTrue((h.controller.state.value as VoiceLiveState.Live).muted)
        h.engine.micCallback!!.invoke(liveMic)
        val mutedFrame = AudioBridgeProtocol.decodeOuterFrame(ws.sent.last())!!
        assertEquals(AudioBridgeProtocol.FRAME_DATA, mutedFrame.kind)
        assertEquals(1L, mutedFrame.streamId)
        assertArrayEquals(ByteArray(AudioBridgeProtocol.MIC_CHUNK_BYTES), mutedFrame.payload)

        // Stream 2 opens, times out at 150 ms into MIC (jitter), then sends split "JETSKI-AUDIO/1 speaker rate=24000\n".
        ws.listener!!.onBinary(AudioBridgeProtocol.encodeOuterFrame(AudioBridgeProtocol.FRAME_OPEN, 2L))
        advanceTimeBy(AudioBridgeProtocol.MIC_CLASSIFICATION_DELAY_MS)
        runCurrent()
        assertEquals(2, (h.controller.state.value as VoiceLiveState.Live).activeMicStreams)

        // Delayed partial prefix switches stream 2 back out of MIC.
        ws.listener!!.onBinary(
            AudioBridgeProtocol.encodeOuterFrame(
                AudioBridgeProtocol.FRAME_DATA,
                2L,
                "JETSKI-".toByteArray(Charsets.US_ASCII),
            ),
        )
        assertEquals(1, (h.controller.state.value as VoiceLiveState.Live).activeMicStreams)

        // Complete speaker hello -> replies "JETSKI-AUDIO/1 OK\n" and configures AudioTrack at 24000 Hz.
        ws.listener!!.onBinary(
            AudioBridgeProtocol.encodeOuterFrame(
                AudioBridgeProtocol.FRAME_DATA,
                2L,
                "AUDIO/1 speaker rate=24000\n".toByteArray(Charsets.US_ASCII),
            ),
        )
        assertEquals(listOf(24_000), h.engine.configuredRates)
        assertEquals(1, (h.controller.state.value as VoiceLiveState.Live).activeSpeakerStreams)
        val okReply = AudioBridgeProtocol.decodeOuterFrame(ws.sent.last())!!
        assertEquals(2L, okReply.streamId)
        assertEquals("JETSKI-AUDIO/1 OK\n", okReply.payload.toString(Charsets.US_ASCII))

        // Speaker audio frame 'A' -> written to AudioTrack; barge-in 'C' -> clearSpeaker().
        val pcm = byteArrayOf(1, 2, 3, 4)
        ws.listener!!.onBinary(
            AudioBridgeProtocol.encodeOuterFrame(AudioBridgeProtocol.FRAME_DATA, 2L, micwire('A', pcm)),
        )
        assertEquals(1, h.engine.playedPcm.size)
        assertArrayEquals(pcm, h.engine.playedPcm.single())

        ws.listener!!.onBinary(
            AudioBridgeProtocol.encodeOuterFrame(AudioBridgeProtocol.FRAME_DATA, 2L, micwire('C', ByteArray(0))),
        )
        assertEquals(1, h.engine.clears)

        // Stop -> sends "/voice stop\r", stops audio, closes WS, releases keep-alive and stops service.
        h.controller.stop(sendStopCommand = true)
        runCurrent()
        assertEquals(VoiceLiveState.Idle, h.controller.state.value)
        assertEquals(1, h.engine.stopped)
        assertEquals(0, h.keepAliveHeld)
        assertEquals(1, h.serviceStops)
        assertEquals(
            listOf("agent-1" to "/voice live\r", "agent-1" to "/voice stop\r"),
            h.terminal.commands,
        )
        assertEquals(1, h.sockets.connections.size, "must never reconnect")
    }

    @Test
    fun `tears down cleanly with zero reconnect on 1000 superseded, 1001 agent removed, and HTTP 404 or 409`() = runTest {
        // 1000 superseded
        val h1 = TestHarness(this)
        h1.controller.start(agent)
        h1.sockets.lastSocket.listener!!.onOpen()
        runCurrent()
        h1.sockets.lastSocket.listener!!.onClosing(1000, "superseded")
        h1.sockets.lastSocket.listener!!.onClosed(1000, "superseded")
        advanceTimeBy(60_000)
        runCurrent()

        val err1 = h1.controller.state.value as VoiceLiveState.Error
        assertEquals(VoiceLiveSession.SUPERSEDED_MESSAGE, err1.message)
        assertEquals(1, h1.sockets.connections.size, "zero reconnect on superseded")
        assertEquals(1, h1.engine.stopped)
        assertEquals(0, h1.keepAliveHeld)
        assertEquals(1, h1.serviceStops)

        // 1001 agent removed
        val h2 = TestHarness(this)
        h2.controller.start(agent)
        h2.sockets.lastSocket.listener!!.onOpen()
        runCurrent()
        h2.sockets.lastSocket.listener!!.onClosed(1001, "agent removed")
        advanceTimeBy(60_000)
        runCurrent()

        assertTrue((h2.controller.state.value as VoiceLiveState.Error).message.contains("removed"))
        assertEquals(1, h2.sockets.connections.size, "zero reconnect on agent removed")
        assertEquals(0, h2.keepAliveHeld)

        // HTTP 404 / 409 upgrade failures
        for (code in listOf(404, 409, 410)) {
            val h3 = TestHarness(this)
            h3.controller.start(agent)
            h3.sockets.lastSocket.listener!!.onFailure(code, "HTTP $code")
            advanceTimeBy(60_000)
            runCurrent()

            assertInstanceOf(VoiceLiveState.Error::class.java, h3.controller.state.value)
            assertEquals(1, h3.sockets.connections.size, "zero reconnect on HTTP $code")
            assertEquals(0, h3.keepAliveHeld)
            assertEquals(1, h3.serviceStops)
        }
    }

    @Test
    fun `enforces 16-stream limit with RESET and shows then clears 5s no-OPEN hint`() = runTest {
        val h = TestHarness(this)
        h.controller.start(agent)
        val ws = h.sockets.lastSocket
        ws.listener!!.onOpen()
        runCurrent()

        // 5 s with no OPEN frame surfaces non-error hint.
        advanceTimeBy(AudioBridgeProtocol.NO_OPEN_HINT_DELAY_MS)
        runCurrent()
        assertEquals(VoiceLiveSession.NO_OPEN_HINT, (h.controller.state.value as VoiceLiveState.Live).hint)

        // Open 16 streams -> clears hint; 17th stream gets RESET.
        for (id in 1L..16L) {
            ws.listener!!.onBinary(AudioBridgeProtocol.encodeOuterFrame(AudioBridgeProtocol.FRAME_OPEN, id))
        }
        assertNull((h.controller.state.value as VoiceLiveState.Live).hint)

        ws.listener!!.onBinary(AudioBridgeProtocol.encodeOuterFrame(AudioBridgeProtocol.FRAME_OPEN, 17L))
        val reset = AudioBridgeProtocol.decodeOuterFrame(ws.sent.last())!!
        assertEquals(AudioBridgeProtocol.FRAME_RESET, reset.kind)
        assertEquals(17L, reset.streamId)
        assertTrue(reset.payload.toString(Charsets.UTF_8).contains("too many"))
    }

    @Test
    fun `invalid prefix sends ERR and RESET, and lifecycle teardown releases resources without sending voice stop`() = runTest {
        val h = TestHarness(this)
        h.controller.start(agent)
        val ws = h.sockets.lastSocket
        ws.listener!!.onOpen()
        runCurrent()

        ws.listener!!.onBinary(AudioBridgeProtocol.encodeOuterFrame(AudioBridgeProtocol.FRAME_OPEN, 9L))
        ws.listener!!.onBinary(
            AudioBridgeProtocol.encodeOuterFrame(AudioBridgeProtocol.FRAME_DATA, 9L, "GARBAGE".toByteArray()),
        )
        assertEquals(2, ws.sent.size)
        val errFrame = AudioBridgeProtocol.decodeOuterFrame(ws.sent[0])!!
        val resetFrame = AudioBridgeProtocol.decodeOuterFrame(ws.sent[1])!!
        assertEquals(AudioBridgeProtocol.FRAME_DATA, errFrame.kind)
        assertTrue(errFrame.payload.toString(Charsets.US_ASCII).startsWith("JETSKI-AUDIO/1 ERR "))
        assertEquals(AudioBridgeProtocol.FRAME_RESET, resetFrame.kind)
        assertEquals(9L, resetFrame.streamId)

        // Lifecycle teardown (sign-out / edge.silent) stops cleanly without issuing "/voice stop\r".
        h.controller.stopForLifecycle()
        runCurrent()
        assertEquals(VoiceLiveState.Idle, h.controller.state.value)
        assertEquals(0, h.keepAliveHeld)
        assertEquals(1, h.engine.stopped)
        assertEquals(listOf("agent-1" to "/voice live\r"), h.terminal.commands)
    }

    @Test
    fun `foreground service start refusal releases keep-alive and surfaces Error without opening audio`() = runTest {
        val h = TestHarness(this, onStartServiceError = SecurityException("missing RECORD_AUDIO"))
        h.controller.start(agent)
        runCurrent()

        val err = h.controller.state.value as VoiceLiveState.Error
        assertTrue(err.message.contains("RECORD_AUDIO"))
        assertEquals(0, h.keepAliveHeld)
        assertEquals(0, h.sockets.connections.size)
        assertFalse(h.controller.state.value.isActive)

        h.controller.dismissError()
        assertEquals(VoiceLiveState.Idle, h.controller.state.value)
    }

    @Test
    fun `claude agent sends voice call on start, shows claude no-open hint, and sends voice hangup on stop`() = runTest {
        val claudeAgent = VoiceAgentRef("agent-claude", "other-9", harness = "CLAUDE")
        val h = TestHarness(this)

        h.controller.start(claudeAgent)
        assertEquals(VoiceLiveState.Connecting(claudeAgent), h.controller.state.value)

        val ws = h.sockets.lastSocket
        ws.listener!!.onOpen()
        runCurrent()

        assertEquals(1, h.engine.started)
        assertEquals(listOf("agent-claude" to "/voice call\r"), h.terminal.commands)
        assertInstanceOf(VoiceLiveState.Live::class.java, h.controller.state.value)

        // 5 s with no OPEN frame surfaces the Claude-specific hint.
        advanceTimeBy(AudioBridgeProtocol.NO_OPEN_HINT_DELAY_MS)
        runCurrent()
        assertEquals(VoiceLiveSession.CLAUDE_NO_OPEN_HINT, (h.controller.state.value as VoiceLiveState.Live).hint)

        // OPEN clears the hint; explicit stop sends "/voice hangup\r".
        ws.listener!!.onBinary(AudioBridgeProtocol.encodeOuterFrame(AudioBridgeProtocol.FRAME_OPEN, 1L))
        assertNull((h.controller.state.value as VoiceLiveState.Live).hint)

        h.controller.stop(sendStopCommand = true)
        runCurrent()
        assertEquals(VoiceLiveState.Idle, h.controller.state.value)
        assertEquals(
            listOf("agent-claude" to "/voice call\r", "agent-claude" to "/voice hangup\r"),
            h.terminal.commands,
        )

        // Lifecycle teardown on CLAUDE does not send "/voice hangup\r".
        val h2 = TestHarness(this)
        h2.controller.start(claudeAgent)
        h2.sockets.lastSocket.listener!!.onOpen()
        runCurrent()
        h2.controller.stopForLifecycle()
        runCurrent()
        assertEquals(listOf("agent-claude" to "/voice call\r"), h2.terminal.commands)
    }

    private fun micwire(type: Char, payload: ByteArray): ByteArray {
        val out = ByteArray(5 + payload.size)
        out[0] = type.code.toByte()
        AudioBridgeProtocol.writeUint32LE(out, 1, payload.size.toLong())
        System.arraycopy(payload, 0, out, 5, payload.size)
        return out
    }
}
