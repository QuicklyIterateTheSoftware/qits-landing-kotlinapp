package eu.wohlben.qits.landing.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** UI- and service-facing handle for native Voice Live. */
interface VoiceLiveHandle {
    val state: StateFlow<VoiceLiveState>
    fun start(agent: VoiceAgentRef)
    fun toggleMute()
    fun setMuted(muted: Boolean)
    fun stop(sendStopCommand: Boolean = true)
    fun dismissError()
}

/**
 * Coordinates the single active [VoiceLiveSession] across the process:
 * - Holds a WireGuard tunnel keep-alive strictly while a session is active (`Connecting` or `Live`).
 * - Starts and stops the microphone foreground service cleanly.
 * - Cleanly stops any prior session before starting on a different agent.
 * - Tears down cleanly without reconnecting on sign-out, `edge.silent`, or remote close.
 */
class VoiceLiveController(
    private val socketFactory: VoiceAudioSocketFactory,
    private val terminalControl: VoiceTerminalControl,
    private val audioEngineFactory: () -> VoiceAudioEngine,
    private val scope: CoroutineScope,
    private val acquireKeepAlive: () -> AutoCloseable,
    private val onStartService: (VoiceAgentRef) -> Unit = {},
    private val onStopService: () -> Unit = {},
    private val log: (String) -> Unit = {},
) : VoiceLiveHandle {
    private val lock = Any()
    private val _state = MutableStateFlow<VoiceLiveState>(VoiceLiveState.Idle)
    override val state: StateFlow<VoiceLiveState> = _state.asStateFlow()

    private var activeSession: VoiceLiveSession? = null
    private var keepAliveHold: AutoCloseable? = null

    override fun start(agent: VoiceAgentRef) {
        val previous: VoiceLiveSession?
        val newSession: VoiceLiveSession
        synchronized(lock) {
            previous = activeSession
            activeSession = null
            if (keepAliveHold == null) {
                keepAliveHold = acquireKeepAlive()
            }
            newSession = createSessionLocked(agent)
            activeSession = newSession
        }
        // Stop any previous agent's session cleanly before launching the new one.
        previous?.stop(sendStopCommand = true)

        try {
            onStartService(agent)
        } catch (e: SecurityException) {
            failStart(newSession, agent, e.message ?: "Microphone permission is required.")
            return
        } catch (e: IllegalStateException) {
            failStart(
                newSession,
                agent,
                e.message ?: "Cannot start microphone service while the app is not in the foreground.",
            )
            return
        }

        newSession.start()
    }

    override fun toggleMute() {
        val session = synchronized(lock) { activeSession }
        session?.toggleMute()
    }

    override fun setMuted(muted: Boolean) {
        val session = synchronized(lock) { activeSession }
        session?.setMuted(muted)
    }

    override fun stop(sendStopCommand: Boolean) {
        val session: VoiceLiveSession?
        val hold: AutoCloseable?
        synchronized(lock) {
            session = activeSession
            activeSession = null
            hold = keepAliveHold
            keepAliveHold = null
            _state.value = VoiceLiveState.Idle
        }
        session?.stop(sendStopCommand = sendStopCommand)
        runCatching { hold?.close() }
        runCatching { onStopService() }
    }

    /** Tears down any active session and clears error banners on sign-out, edge silence, or unenrollment. */
    fun stopForLifecycle() {
        stop(sendStopCommand = false)
    }

    /** Called by [VoiceLiveService] if `startForeground` fails asynchronously after `startForegroundService`. */
    fun onServiceStartFailed(message: String) {
        val session: VoiceLiveSession?
        val hold: AutoCloseable?
        val agent: VoiceAgentRef?
        synchronized(lock) {
            session = activeSession
            agent = session?.agent
            activeSession = null
            hold = keepAliveHold
            keepAliveHold = null
            if (session != null) {
                _state.value = VoiceLiveState.Error(agent, message)
            }
        }
        session?.stop(sendStopCommand = false)
        runCatching { hold?.close() }
        runCatching { onStopService() }
    }

    override fun dismissError() {
        synchronized(lock) {
            if (_state.value is VoiceLiveState.Error) {
                _state.value = VoiceLiveState.Idle
            }
        }
    }

    private fun failStart(session: VoiceLiveSession, agent: VoiceAgentRef, message: String) {
        val hold: AutoCloseable?
        synchronized(lock) {
            if (activeSession !== session) return
            activeSession = null
            hold = keepAliveHold
            keepAliveHold = null
            _state.value = VoiceLiveState.Error(agent, message)
        }
        runCatching { hold?.close() }
        runCatching { onStopService() }
    }

    private fun createSessionLocked(agent: VoiceAgentRef): VoiceLiveSession {
        lateinit var created: VoiceLiveSession
        created = VoiceLiveSession(
            agent = agent,
            socketFactory = socketFactory,
            terminalControl = terminalControl,
            audioEngine = audioEngineFactory(),
            scope = scope,
            onStateChange = { next ->
                synchronized(lock) {
                    if (activeSession === created) {
                        _state.value = next
                    }
                }
            },
            onTerminated = { terminal ->
                val holdToRelease: AutoCloseable?
                val wasCurrent: Boolean
                synchronized(lock) {
                    wasCurrent = activeSession === created
                    if (wasCurrent) {
                        activeSession = null
                        holdToRelease = keepAliveHold
                        keepAliveHold = null
                        _state.value = terminal
                    } else {
                        holdToRelease = null
                    }
                }
                if (wasCurrent) {
                    runCatching { holdToRelease?.close() }
                    runCatching { onStopService() }
                }
            },
            log = log,
        )
        return created
    }
}
