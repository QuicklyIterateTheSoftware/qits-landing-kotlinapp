package eu.wohlben.qits.landing.voice

import eu.wohlben.qits.landing.agents.AgentSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

/** Identifies the agent currently connected to native Voice Live. */
data class VoiceAgentRef(
    val agentId: String,
    val title: String,
    val harness: String = AgentSummary.HARNESS_AGY,
)

/** Observable UI and service state for native Voice Live. */
sealed interface VoiceLiveState {
    val isActive: Boolean get() = this is Connecting || this is Live
    val activeAgentId: String?
        get() = when (this) {
            is Connecting -> agent.agentId
            is Live -> agent.agentId
            else -> null
        }

    data object Idle : VoiceLiveState

    data class Connecting(val agent: VoiceAgentRef) : VoiceLiveState

    data class Live(
        val agent: VoiceAgentRef,
        val muted: Boolean = false,
        val hint: String? = null,
        val activeMicStreams: Int = 0,
        val activeSpeakerStreams: Int = 0,
    ) : VoiceLiveState

    data class Error(
        val agent: VoiceAgentRef?,
        val message: String,
    ) : VoiceLiveState
}

/** One active multiplexed audio WebSocket connection. */
interface VoiceAudioSocket {
    fun sendBinary(bytes: ByteArray): Boolean
    fun close(code: Int, reason: String?)
}

/** Callbacks from [VoiceAudioSocket]. */
interface VoiceAudioSocketListener {
    fun onOpen()
    fun onBinary(bytes: ByteArray)
    fun onClosing(code: Int, reason: String)
    fun onClosed(code: Int, reason: String)
    fun onFailure(httpCode: Int?, message: String)
}

/** Opens `/workspaces/agent/{agentId}/audio` WebSockets. */
interface VoiceAudioSocketFactory {
    fun connect(agentId: String, listener: VoiceAudioSocketListener): VoiceAudioSocket
}

/**
 * Sends a slash command (`/voice live\r` / `/voice stop\r` for `AGY`, or `/voice call\r` /
 * `/voice hangup\r` for `CLAUDE`) over a short-lived `/workspaces/agent/{agentId}/terminal`
 * WebSocket WITHOUT sending any `resize` frame.
 */
interface VoiceTerminalControl {
    suspend fun sendCommand(agentId: String, command: String): Boolean
}

/** Native microphone capture and speaker playback engine. */
interface VoiceAudioEngine {
    /** Starts 16 kHz mono PCM16 capture emitting 320-sample (640-byte) chunks to [onMicFrame]. */
    fun start(onMicFrame: (ByteArray) -> Unit)

    /** Configures speaker playback at the negotiated [sampleRate] Hz (mono s16le). */
    fun configureSpeaker(sampleRate: Int)

    /** Enqueues aligned s16le PCM bytes for non-blocking playback. */
    fun writeSpeaker(pcm16le: ByteArray)

    /** Immediately flushes queued and hardware-buffered speaker playback on `'C'` barge-in. */
    fun clearSpeaker()

    /** Releases microphone, speaker, effects, and audio routing/focus; idempotent. */
    fun stop()
}

/**
 * Pure-Kotlin state machine for one native Voice Live session (qits-6084).
 *
 * Manages:
 * - Outer multiplexed binary framing (`OPEN`, `DATA`, `CLOSE`, `RESET`, max 16 streams)
 * - 150 ms role classification with jitter-safe `MIC` -> `SPEAKER` reclassification on `"JETSKI-AUDIO/1 "`
 * - Inner `JETSKI-AUDIO/1` speaker handshake, PCM playback, and `'C'` barge-in clear
 * - 16 kHz mono PCM16 microphone forwarding (and zeroed silence frames while muted)
 * - Zero-reconnect clean teardown on `1000 "superseded"`, `1001 "agent removed"`, HTTP 404/409/410,
 *   or unexpected drops.
 */
class VoiceLiveSession(
    val agent: VoiceAgentRef,
    private val socketFactory: VoiceAudioSocketFactory,
    private val terminalControl: VoiceTerminalControl,
    private val audioEngine: VoiceAudioEngine,
    private val scope: CoroutineScope,
    private val onStateChange: (VoiceLiveState) -> Unit,
    private val onTerminated: (VoiceLiveState) -> Unit,
    private val log: (String) -> Unit = {},
) {
    private enum class StreamRole {
        PENDING,
        MIC,
        SPEAKER,
    }

    private class StreamState(
        val id: Long,
        var role: StreamRole = StreamRole.PENDING,
        var classificationJob: Job? = null,
        val prefixBuffer: ByteArrayOutputStream = ByteArrayOutputStream(AudioBridgeProtocol.MICWIRE_PREFIX_BYTES.size),
        var speakerParser: AudioBridgeProtocol.MicwireSpeakerParser? = null,
    )

    private val lock = Any()
    private val streams = LinkedHashMap<Long, StreamState>()

    private var socket: VoiceAudioSocket? = null
    private var open = false
    private var terminated = false
    private var muted = false
    private var everSawOpen = false
    private var hint: String? = null
    private var noOpenHintJob: Job? = null
    private var audioStarted = false

    fun start() {
        val listener = object : VoiceAudioSocketListener {
            override fun onOpen() = handleOpen()
            override fun onBinary(bytes: ByteArray) = handleBinary(bytes)
            override fun onClosing(code: Int, reason: String) = handleRemoteClose(code, reason)
            override fun onClosed(code: Int, reason: String) = handleRemoteClose(code, reason)
            override fun onFailure(httpCode: Int?, message: String) = handleFailure(httpCode, message)
        }
        synchronized(lock) {
            if (terminated) return
        }
        onStateChange(VoiceLiveState.Connecting(agent))
        val ws = try {
            socketFactory.connect(agent.agentId, listener)
        } catch (e: Exception) {
            terminate(
                VoiceLiveState.Error(
                    agent,
                    e.message?.takeIf { it.isNotBlank() } ?: "Could not open voice audio socket.",
                ),
            )
            return
        }
        val shouldCloseImmediately = synchronized(lock) {
            if (terminated) {
                true
            } else {
                socket = ws
                false
            }
        }
        if (shouldCloseImmediately) {
            runCatching { ws.close(WS_NORMAL_CLOSE, "stopped") }
        }
    }

    fun toggleMute() {
        val nextState = synchronized(lock) {
            if (terminated || !open) return
            muted = !muted
            currentLiveStateLocked()
        }
        onStateChange(nextState)
    }

    fun setMuted(value: Boolean) {
        val nextState = synchronized(lock) {
            if (terminated || !open || muted == value) return
            muted = value
            currentLiveStateLocked()
        }
        onStateChange(nextState)
    }

    fun stop(sendStopCommand: Boolean) {
        val wsToClose: VoiceAudioSocket?
        val shouldStopAudio: Boolean
        synchronized(lock) {
            if (terminated) return
            terminated = true
            open = false
            wsToClose = socket
            socket = null
            shouldStopAudio = audioStarted
            audioStarted = false
            cancelAllJobsLocked()
            streams.clear()
        }
        if (shouldStopAudio) {
            runCatching { audioEngine.stop() }
        }
        runCatching { wsToClose?.close(WS_NORMAL_CLOSE, "stopped") }
        if (sendStopCommand) {
            scope.launch {
                runCatching { terminalControl.sendCommand(agent.agentId, stopCommandFor(agent.harness)) }
            }
        }
        onTerminated(VoiceLiveState.Idle)
    }

    private fun handleOpen() {
        synchronized(lock) {
            if (terminated) {
                val ws = socket
                socket = null
                runCatching { ws?.close(WS_NORMAL_CLOSE, "stopped") }
                return
            }
        }
        try {
            audioEngine.start(::handleMicFrame)
        } catch (e: Exception) {
            log("voice: audio engine start failed: ${e.javaClass.simpleName}: ${e.message}")
            terminate(
                VoiceLiveState.Error(
                    agent,
                    e.message?.takeIf { it.isNotBlank() } ?: "Could not start microphone capture.",
                ),
            )
            return
        }
        val liveState = synchronized(lock) {
            if (terminated) {
                runCatching { audioEngine.stop() }
                return
            }
            audioStarted = true
            open = true
            noOpenHintJob = scope.launch {
                delay(AudioBridgeProtocol.NO_OPEN_HINT_DELAY_MS)
                showNoOpenHintIfStillWaiting()
            }
            currentLiveStateLocked()
        }
        onStateChange(liveState)
        scope.launch {
            runCatching { terminalControl.sendCommand(agent.agentId, startCommandFor(agent.harness)) }
        }
    }

    private fun showNoOpenHintIfStillWaiting() {
        val next = synchronized(lock) {
            if (terminated || !open || everSawOpen) return
            hint = noOpenHintFor(agent.harness)
            currentLiveStateLocked()
        }
        onStateChange(next)
    }

    private fun handleBinary(raw: ByteArray) {
        val frame = AudioBridgeProtocol.decodeOuterFrame(raw) ?: return
        var stateUpdate: VoiceLiveState? = null
        val outbound = ArrayList<ByteArray>()
        var configureRate: Int? = null
        val speakerChunks = ArrayList<ByteArray>()
        var clearSpeaker = false

        synchronized(lock) {
            if (terminated || !open) return
            when (frame.kind) {
                AudioBridgeProtocol.FRAME_OPEN -> {
                    everSawOpen = true
                    noOpenHintJob?.cancel()
                    noOpenHintJob = null
                    if (hint != null) {
                        hint = null
                        stateUpdate = currentLiveStateLocked()
                    }
                    if (streams.containsKey(frame.streamId)) {
                        return
                    }
                    if (streams.size >= AudioBridgeProtocol.MAX_CONCURRENT_STREAMS) {
                        outbound += AudioBridgeProtocol.encodeOuterReset(
                            frame.streamId,
                            "too many concurrent audio streams",
                        )
                    } else {
                        val entry = StreamState(id = frame.streamId)
                        entry.classificationJob = scope.launch {
                            delay(AudioBridgeProtocol.MIC_CLASSIFICATION_DELAY_MS)
                            classifyAsMicIfPending(frame.streamId)
                        }
                        streams[frame.streamId] = entry
                    }
                }

                AudioBridgeProtocol.FRAME_DATA -> {
                    val entry = streams[frame.streamId] ?: return
                    if (frame.payload.size > AudioBridgeProtocol.MAX_OUTER_PAYLOAD) {
                        entry.classificationJob?.cancel()
                        streams.remove(frame.streamId)
                        outbound += AudioBridgeProtocol.encodeOuterReset(
                            frame.streamId,
                            "frame exceeds maximum payload",
                        )
                        stateUpdate = currentLiveStateLocked()
                    } else if (frame.payload.isNotEmpty()) {
                        when (entry.role) {
                            StreamRole.PENDING, StreamRole.MIC -> {
                                entry.prefixBuffer.write(frame.payload)
                                val buffered = entry.prefixBuffer.toByteArray()
                                when (AudioBridgeProtocol.matchMicwirePrefix(buffered)) {
                                    AudioBridgeProtocol.PrefixMatch.PARTIAL -> {
                                        entry.classificationJob?.cancel()
                                        entry.classificationJob = null
                                        if (entry.role == StreamRole.MIC) {
                                            entry.role = StreamRole.PENDING
                                            stateUpdate = currentLiveStateLocked()
                                        }
                                    }

                                    AudioBridgeProtocol.PrefixMatch.FULL -> {
                                        entry.classificationJob?.cancel()
                                        entry.classificationJob = null
                                        entry.role = StreamRole.SPEAKER
                                        entry.prefixBuffer.reset()
                                        val parser = AudioBridgeProtocol.MicwireSpeakerParser()
                                        entry.speakerParser = parser
                                        val result = processSpeakerBytesLocked(entry, parser, buffered, outbound)
                                        if (result.sampleRate != null) configureRate = result.sampleRate
                                        speakerChunks.addAll(result.audioChunks)
                                        if (result.clearSpeaker) clearSpeaker = true
                                        stateUpdate = currentLiveStateLocked()
                                    }

                                    AudioBridgeProtocol.PrefixMatch.MISMATCH -> {
                                        entry.classificationJob?.cancel()
                                        streams.remove(frame.streamId)
                                        outbound += AudioBridgeProtocol.encodeOuterDataFrames(
                                            frame.streamId,
                                            AudioBridgeProtocol.encodeMicwireErr("invalid speaker hello"),
                                        )
                                        outbound += AudioBridgeProtocol.encodeOuterReset(
                                            frame.streamId,
                                            "invalid speaker hello",
                                        )
                                        stateUpdate = currentLiveStateLocked()
                                    }
                                }
                            }

                            StreamRole.SPEAKER -> {
                                val parser = entry.speakerParser ?: return
                                val result = processSpeakerBytesLocked(entry, parser, frame.payload, outbound)
                                if (result.sampleRate != null) configureRate = result.sampleRate
                                speakerChunks.addAll(result.audioChunks)
                                if (result.clearSpeaker) clearSpeaker = true
                                if (result.streamRemoved) stateUpdate = currentLiveStateLocked()
                            }
                        }
                    }
                }

                AudioBridgeProtocol.FRAME_CLOSE -> {
                    val removed = streams.remove(frame.streamId) ?: return
                    removed.classificationJob?.cancel()
                    stateUpdate = currentLiveStateLocked()
                }

                AudioBridgeProtocol.FRAME_RESET -> {
                    val removed = streams.remove(frame.streamId) ?: return
                    removed.classificationJob?.cancel()
                    if (removed.role == StreamRole.SPEAKER) {
                        clearSpeaker = true
                    }
                    stateUpdate = currentLiveStateLocked()
                }
            }
        }

        // Apply audio engine actions outside lock to avoid blocking WebSocket/mic threads.
        val rate = configureRate
        if (rate != null) {
            try {
                audioEngine.configureSpeaker(rate)
            } catch (e: Exception) {
                log("voice: configureSpeaker($rate) failed: ${e.message}")
                sendSpeakerFailure(frame.streamId, "audio output unavailable")
                return
            }
        }
        if (clearSpeaker) {
            runCatching { audioEngine.clearSpeaker() }
        }
        for (chunk in speakerChunks) {
            runCatching { audioEngine.writeSpeaker(chunk) }
        }
        val ws = synchronized(lock) { if (terminated) null else socket }
        if (ws != null) {
            for (pkt in outbound) {
                ws.sendBinary(pkt)
            }
        }
        stateUpdate?.let(onStateChange)
    }

    private fun sendSpeakerFailure(streamId: Long, reason: String) {
        val ws: VoiceAudioSocket?
        val updated: VoiceLiveState?
        synchronized(lock) {
            if (terminated) return
            val removed = streams.remove(streamId)
            removed?.classificationJob?.cancel()
            ws = socket
            updated = if (removed != null) currentLiveStateLocked() else null
        }
        if (ws != null) {
            for (pkt in AudioBridgeProtocol.encodeOuterDataFrames(streamId, AudioBridgeProtocol.encodeMicwireErr(reason))) {
                ws.sendBinary(pkt)
            }
            ws.sendBinary(AudioBridgeProtocol.encodeOuterReset(streamId, reason))
        }
        updated?.let(onStateChange)
    }

    private class SpeakerDispatchResult(
        val sampleRate: Int? = null,
        val audioChunks: List<ByteArray> = emptyList(),
        val clearSpeaker: Boolean = false,
        val streamRemoved: Boolean = false,
    )

    private fun processSpeakerBytesLocked(
        entry: StreamState,
        parser: AudioBridgeProtocol.MicwireSpeakerParser,
        bytes: ByteArray,
        outbound: MutableList<ByteArray>,
    ): SpeakerDispatchResult {
        var sampleRate: Int? = null
        val audioChunks = ArrayList<ByteArray>()
        var clearSpeaker = false
        var streamRemoved = false

        for (event in parser.feed(bytes)) {
            when (event) {
                is AudioBridgeProtocol.SpeakerEvent.Hello -> {
                    sampleRate = event.sampleRate
                    outbound += AudioBridgeProtocol.encodeOuterDataFrames(
                        entry.id,
                        AudioBridgeProtocol.encodeMicwireOk(),
                    )
                }

                is AudioBridgeProtocol.SpeakerEvent.Audio -> {
                    audioChunks += event.pcm16le
                }

                AudioBridgeProtocol.SpeakerEvent.Clear -> {
                    // Any queued audio from before this clear in the same chunk must be dropped.
                    audioChunks.clear()
                    clearSpeaker = true
                }

                is AudioBridgeProtocol.SpeakerEvent.Error -> {
                    outbound += AudioBridgeProtocol.encodeOuterDataFrames(
                        entry.id,
                        AudioBridgeProtocol.encodeMicwireErr(event.reason),
                    )
                    outbound += AudioBridgeProtocol.encodeOuterReset(entry.id, event.reason)
                    entry.classificationJob?.cancel()
                    streams.remove(entry.id)
                    audioChunks.clear()
                    clearSpeaker = true
                    streamRemoved = true
                    break
                }
            }
        }
        return SpeakerDispatchResult(sampleRate, audioChunks, clearSpeaker, streamRemoved)
    }

    private fun classifyAsMicIfPending(streamId: Long) {
        val updated = synchronized(lock) {
            if (terminated || !open) return
            val entry = streams[streamId] ?: return
            if (entry.role != StreamRole.PENDING || entry.prefixBuffer.size() > 0) return
            entry.role = StreamRole.MIC
            entry.classificationJob = null
            currentLiveStateLocked()
        }
        onStateChange(updated)
    }

    private fun handleMicFrame(pcm16le: ByteArray) {
        if (pcm16le.isEmpty()) return
        val micStreamIds: List<Long>
        val isMuted: Boolean
        val ws: VoiceAudioSocket
        synchronized(lock) {
            if (terminated || !open) return
            ws = socket ?: return
            micStreamIds = streams.values.filter { it.role == StreamRole.MIC }.map { it.id }
            if (micStreamIds.isEmpty()) return
            isMuted = muted
        }
        val payload = if (isMuted) {
            if (pcm16le.size == AudioBridgeProtocol.MIC_CHUNK_BYTES) {
                SILENCE_FRAME
            } else {
                ByteArray(pcm16le.size)
            }
        } else {
            pcm16le
        }
        for (streamId in micStreamIds) {
            for (pkt in AudioBridgeProtocol.encodeOuterDataFrames(streamId, payload)) {
                ws.sendBinary(pkt)
            }
        }
    }

    private fun handleRemoteClose(code: Int, reason: String) {
        val trimmed = reason.trim()
        val terminalState = when {
            code == WS_NORMAL_CLOSE && trimmed.equals("superseded", ignoreCase = true) ->
                VoiceLiveState.Error(agent, SUPERSEDED_MESSAGE)

            code == WS_GOING_AWAY && trimmed.equals("agent removed", ignoreCase = true) ->
                VoiceLiveState.Error(agent, "Voice session ended: agent was removed.")

            code == WS_GOING_AWAY ->
                VoiceLiveState.Error(
                    agent,
                    if (trimmed.isNotEmpty()) "Voice session ended: $trimmed." else "Voice session ended.",
                )

            code == WS_NORMAL_CLOSE ->
                VoiceLiveState.Idle

            else ->
                VoiceLiveState.Error(
                    agent,
                    trimmed.ifEmpty { "Voice connection closed ($code)." },
                )
        }
        terminate(terminalState)
    }

    private fun handleFailure(httpCode: Int?, message: String) {
        val text = when (httpCode) {
            404 -> "Agent was not found or is no longer available."
            409 -> "Agent is not running."
            410 -> "Agent has been removed."
            401, 403 -> "Voice session was not authorized (HTTP $httpCode)."
            else -> message.trim().ifEmpty { "Voice connection failed." }
        }
        terminate(VoiceLiveState.Error(agent, text))
    }

    private fun terminate(terminalState: VoiceLiveState) {
        val wsToClose: VoiceAudioSocket?
        val shouldStopAudio: Boolean
        synchronized(lock) {
            if (terminated) return
            terminated = true
            open = false
            wsToClose = socket
            socket = null
            shouldStopAudio = audioStarted
            audioStarted = false
            cancelAllJobsLocked()
            streams.clear()
        }
        if (shouldStopAudio) {
            runCatching { audioEngine.stop() }
        }
        runCatching { wsToClose?.close(WS_NORMAL_CLOSE, "closed") }
        onTerminated(terminalState)
    }

    private fun cancelAllJobsLocked() {
        noOpenHintJob?.cancel()
        noOpenHintJob = null
        for (stream in streams.values) {
            stream.classificationJob?.cancel()
            stream.classificationJob = null
        }
    }

    private fun currentLiveStateLocked(): VoiceLiveState.Live = VoiceLiveState.Live(
        agent = agent,
        muted = muted,
        hint = hint,
        activeMicStreams = streams.values.count { it.role == StreamRole.MIC },
        activeSpeakerStreams = streams.values.count { it.role == StreamRole.SPEAKER },
    )

    companion object {
        const val WS_NORMAL_CLOSE = 1000
        const val WS_GOING_AWAY = 1001
        const val VOICE_LIVE_COMMAND = "/voice live\r"
        const val VOICE_STOP_COMMAND = "/voice stop\r"
        const val CLAUDE_VOICE_CALL_COMMAND = "/voice call\r"
        const val CLAUDE_VOICE_HANGUP_COMMAND = "/voice hangup\r"
        const val SUPERSEDED_MESSAGE = "Voice audio was taken over by another session."
        const val NO_OPEN_HINT =
            "Waiting for Antigravity audio… If a menu or compose box is open, close it or run /voice live."
        const val CLAUDE_NO_OPEN_HINT =
            "Waiting for Claude audio… If a menu or compose box is open, close it or run /voice call."

        fun startCommandFor(harness: String): String =
            if (harness == AgentSummary.HARNESS_CLAUDE) CLAUDE_VOICE_CALL_COMMAND else VOICE_LIVE_COMMAND

        fun stopCommandFor(harness: String): String =
            if (harness == AgentSummary.HARNESS_CLAUDE) CLAUDE_VOICE_HANGUP_COMMAND else VOICE_STOP_COMMAND

        fun noOpenHintFor(harness: String): String =
            if (harness == AgentSummary.HARNESS_CLAUDE) CLAUDE_NO_OPEN_HINT else NO_OPEN_HINT

        private val SILENCE_FRAME = ByteArray(AudioBridgeProtocol.MIC_CHUNK_BYTES)
    }
}
