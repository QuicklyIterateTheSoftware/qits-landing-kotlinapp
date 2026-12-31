package eu.wohlben.qits.landing.terminal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Identifies the agent currently attached to the native streaming terminal. */
data class TerminalAgentRef(
    val agentId: String,
    val title: String,
)

/** Connection lifecycle state for the native streaming terminal. */
sealed interface TerminalConnectionStatus {
    data object Idle : TerminalConnectionStatus
    data object Connecting : TerminalConnectionStatus
    data object Live : TerminalConnectionStatus
    data class Reconnecting(val attempt: Int) : TerminalConnectionStatus
    data object Ended : TerminalConnectionStatus
    data object Lost : TerminalConnectionStatus
    data class Error(val message: String) : TerminalConnectionStatus
}

/** Observable UI snapshot for the native streaming terminal. */
data class TerminalStreamState(
    val agent: TerminalAgentRef? = null,
    val status: TerminalConnectionStatus = TerminalConnectionStatus.Idle,
    val lines: List<TerminalLine> = emptyList(),
    val revision: Long = 0L,
)

/** UI-facing handle for the native streaming terminal. */
interface TerminalStreamHandle {
    val state: StateFlow<TerminalStreamState>
    fun attach(agent: TerminalAgentRef)
    fun detach()
    fun reconnect()
}

/**
 * Coordinates the single active read-only streaming terminal connection (qits-6085).
 *
 * - Clears/resets [AnsiTerminalBuffer] on every fresh attach/reconnect before consuming daemon
 *   replay frames so scrollback is never duplicated.
 * - Ignores binary frames safely and never sends any outbound frames (zero `resize` frames).
 * - Coalesces UI snapshot emissions ([coalesceMs]) under bursty output.
 * - Reconnect policy matches `qits-landing-app` `ReconnectingSocket`:
 *   - Clean close `1000` -> [TerminalConnectionStatus.Ended] (final; keep output visible).
 *   - HTTP `401`/`403`/`404`/`409`/`410` -> [TerminalConnectionStatus.Error] (final; manual reconnect).
 *   - Transient drops -> [TerminalConnectionStatus.Reconnecting] with backoff `[500, 1000, 2000, 4000, 4000]` ms
 *     (5 attempts), then [TerminalConnectionStatus.Lost] with manual reconnect.
 *   - Explicit [detach] cancels timers and closes cleanly with `1000`.
 */
class TerminalStreamController(
    private val socketFactory: TerminalStreamSocketFactory,
    private val scope: CoroutineScope,
    private val coalesceMs: Long = DEFAULT_COALESCE_MS,
    private val backoffMs: List<Long> = DEFAULT_BACKOFF_MS,
    private val log: (String) -> Unit = {},
) : TerminalStreamHandle {
    private val lock = Any()
    private val buffer = AnsiTerminalBuffer()
    private val _state = MutableStateFlow(TerminalStreamState())
    override val state: StateFlow<TerminalStreamState> = _state.asStateFlow()

    private var generation = 0L
    private var currentAgent: TerminalAgentRef? = null
    private var activeSocket: TerminalStreamSocket? = null
    private var activeConnHandledClose = false
    private var reconnectAttempt = 0
    private var reconnectJob: Job? = null
    private var flushJob: Job? = null
    private var dirty = false
    private var revision = 0L

    override fun attach(agent: TerminalAgentRef) {
        val previousSocket: TerminalStreamSocket?
        val connGen: Long
        synchronized(lock) {
            val existing = currentAgent
            val status = _state.value.status
            if (existing?.agentId == agent.agentId && status.isActiveOrRetrying()) {
                if (existing.title != agent.title) {
                    currentAgent = agent
                    _state.value = _state.value.copy(agent = agent)
                }
                return
            }
            previousSocket = cancelCurrentLocked()
            currentAgent = agent
            reconnectAttempt = 0
            buffer.reset()
            dirty = false
            generation++
            connGen = generation
            revision++
            _state.value = TerminalStreamState(
                agent = agent,
                status = TerminalConnectionStatus.Connecting,
                lines = emptyList(),
                revision = revision,
            )
        }
        runCatching { previousSocket?.close(WS_NORMAL_CLOSE, "detached") }
        openSocket(connGen, agent)
    }

    override fun detach() {
        val previousSocket: TerminalStreamSocket?
        synchronized(lock) {
            if (currentAgent == null && activeSocket == null && _state.value.status == TerminalConnectionStatus.Idle) {
                return
            }
            previousSocket = cancelCurrentLocked()
            currentAgent = null
            reconnectAttempt = 0
            buffer.reset()
            dirty = false
            generation++
            revision++
            _state.value = TerminalStreamState(revision = revision)
        }
        runCatching { previousSocket?.close(WS_NORMAL_CLOSE, "detached") }
    }

    override fun reconnect() {
        val agent: TerminalAgentRef
        val previousSocket: TerminalStreamSocket?
        val connGen: Long
        synchronized(lock) {
            agent = currentAgent ?: return
            previousSocket = cancelCurrentLocked()
            reconnectAttempt = 0
            buffer.reset()
            dirty = false
            generation++
            connGen = generation
            revision++
            _state.value = TerminalStreamState(
                agent = agent,
                status = TerminalConnectionStatus.Connecting,
                lines = emptyList(),
                revision = revision,
            )
        }
        runCatching { previousSocket?.close(WS_NORMAL_CLOSE, "reconnecting") }
        openSocket(connGen, agent)
    }

    private fun openSocket(connGen: Long, agent: TerminalAgentRef) {
        val listener = object : TerminalStreamSocketListener {
            override fun onOpen() = handleOpen(connGen)
            override fun onText(text: String) = handleText(connGen, text)
            override fun onBinary(bytes: ByteArray) {
                // Only emitted for prompt-watch subscribers; safely ignored for read-only viewing.
            }
            override fun onClosing(code: Int, reason: String) = handleClose(connGen, code, reason)
            override fun onClosed(code: Int, reason: String) = handleClose(connGen, code, reason)
            override fun onFailure(httpCode: Int?, message: String) = handleFailure(connGen, httpCode, message)
        }

        val socket = try {
            socketFactory.connect(agent.agentId, listener)
        } catch (e: Exception) {
            log("terminal: connect failed: ${e.javaClass.simpleName}: ${e.message}")
            handleFailure(connGen, null, e.message ?: "Could not open terminal stream.")
            return
        }

        val stale = synchronized(lock) {
            if (connGen != generation) {
                true
            } else {
                activeSocket = socket
                activeConnHandledClose = false
                false
            }
        }
        if (stale) {
            runCatching { socket.close(WS_NORMAL_CLOSE, "detached") }
        }
    }

    private fun handleOpen(connGen: Long) {
        synchronized(lock) {
            if (connGen != generation) return
            val agent = currentAgent ?: return
            reconnectAttempt = 0
            flushJob?.cancel()
            flushJob = null
            // Reset buffer before daemon replay frames arrive so scrollback is never duplicated.
            buffer.reset()
            dirty = false
            revision++
            _state.value = TerminalStreamState(
                agent = agent,
                status = TerminalConnectionStatus.Live,
                lines = emptyList(),
                revision = revision,
            )
        }
    }

    private fun handleText(connGen: Long, text: String) {
        if (text.isEmpty()) return
        synchronized(lock) {
            if (connGen != generation) return
            buffer.feed(text)
            dirty = true
            if (coalesceMs <= 0L) {
                flushLocked()
            } else if (flushJob == null) {
                flushJob = scope.launch {
                    delay(coalesceMs)
                    synchronized(lock) {
                        flushJob = null
                        if (connGen == generation && dirty) {
                            flushLocked()
                        }
                    }
                }
            }
        }
    }

    private fun handleClose(connGen: Long, code: Int, reason: String) {
        synchronized(lock) {
            if (connGen != generation || activeConnHandledClose) return
            activeConnHandledClose = true
            activeSocket = null
            flushNowLocked()
            if (code == WS_NORMAL_CLOSE) {
                val agent = currentAgent ?: return
                revision++
                _state.value = _state.value.copy(
                    agent = agent,
                    status = TerminalConnectionStatus.Ended,
                    revision = revision,
                )
            } else {
                log("terminal: unexpected close ($code: $reason)")
                scheduleReconnectLocked()
            }
        }
    }

    private fun handleFailure(connGen: Long, httpCode: Int?, message: String) {
        synchronized(lock) {
            if (connGen != generation || activeConnHandledClose) return
            activeConnHandledClose = true
            activeSocket = null
            flushNowLocked()
            if (httpCode != null && httpCode in TERMINAL_HTTP_ERRORS) {
                val agent = currentAgent ?: return
                revision++
                _state.value = _state.value.copy(
                    agent = agent,
                    status = TerminalConnectionStatus.Error(httpErrorMessage(httpCode, message)),
                    revision = revision,
                )
            } else {
                log("terminal: transient failure (http=$httpCode): $message")
                scheduleReconnectLocked()
            }
        }
    }

    private fun scheduleReconnectLocked() {
        val agent = currentAgent ?: return
        if (reconnectAttempt >= backoffMs.size) {
            revision++
            _state.value = _state.value.copy(
                agent = agent,
                status = TerminalConnectionStatus.Lost,
                revision = revision,
            )
            return
        }
        val waitMs = backoffMs[reconnectAttempt]
        reconnectAttempt++
        val attempt = reconnectAttempt
        generation++
        val retryGen = generation
        revision++
        _state.value = _state.value.copy(
            agent = agent,
            status = TerminalConnectionStatus.Reconnecting(attempt),
            revision = revision,
        )
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(waitMs)
            val shouldOpen = synchronized(lock) {
                reconnectJob = null
                retryGen == generation && currentAgent?.agentId == agent.agentId
            }
            if (shouldOpen) {
                openSocket(retryGen, agent)
            }
        }
    }

    private fun flushNowLocked() {
        flushJob?.cancel()
        flushJob = null
        if (dirty) {
            flushLocked()
        }
    }

    private fun flushLocked() {
        dirty = false
        revision++
        _state.value = _state.value.copy(
            lines = buffer.snapshot(),
            revision = revision,
        )
    }

    private fun cancelCurrentLocked(): TerminalStreamSocket? {
        reconnectJob?.cancel()
        reconnectJob = null
        flushJob?.cancel()
        flushJob = null
        val previous = activeSocket
        activeSocket = null
        activeConnHandledClose = true
        return previous
    }

    private fun TerminalConnectionStatus.isActiveOrRetrying(): Boolean =
        this is TerminalConnectionStatus.Connecting ||
            this is TerminalConnectionStatus.Live ||
            this is TerminalConnectionStatus.Reconnecting

    private fun httpErrorMessage(httpCode: Int, fallback: String): String = when (httpCode) {
        409 -> "Agent is not running."
        404 -> "Agent was not found or is no longer available."
        410 -> "Agent has been removed."
        401, 403 -> "Terminal stream was not authorized (HTTP $httpCode)."
        else -> fallback.trim().ifEmpty { "Terminal connection failed (HTTP $httpCode)." }
    }

    companion object {
        const val WS_NORMAL_CLOSE = 1000
        const val DEFAULT_COALESCE_MS = 50L
        val DEFAULT_BACKOFF_MS: List<Long> = listOf(500L, 1_000L, 2_000L, 4_000L, 4_000L)
        private val TERMINAL_HTTP_ERRORS = setOf(401, 403, 404, 409, 410)
    }
}
