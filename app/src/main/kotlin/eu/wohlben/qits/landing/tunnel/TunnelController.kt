package eu.wohlben.qits.landing.tunnel

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Binds the tunnel to the app's focus. Registered on `ProcessLifecycleOwner`: [onStart] (the
 * first activity visible) brings the tunnel up off the main thread, [onStop] (none visible) takes
 * it down. There is no foreground service and no VpnService: in the background nothing runs.
 *
 * Every start and stop runs on [scope] under one lock and makes the tunnel match the latest wish
 * (foreground or not), so repeated and out-of-order events are harmless.
 */
class TunnelController(
    private val core: TunnelCore,
    private val credentials: TunnelCredentialsSource,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = {},
    /** What an answer is still awaited for when the app leaves the front: the tunnel stays for it, up to [ANSWER_WAIT]. */
    private val beforeStop: suspend () -> Unit = {},
) : DefaultLifecycleObserver {

    sealed interface State {
        /** Down: the app is in the background, or has not been in front yet. */
        data object Stopped : State

        /** In front, but [TunnelCredentialsSource] has nothing: the phone is not enrolled. */
        data object NotEnrolled : State

        data object Starting : State

        /** Up: the core's HTTP proxy listens on 127.0.0.1:[proxyPort]. */
        data class Up(val proxyPort: Int) : State

        /** The last start threw; the next [onStart] (or [credentialsChanged]) tries again. */
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Stopped)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _foregrounds = MutableStateFlow(0L)

    /**
     * How many times the app came to the front. The visible pane collects it and refreshes on
     * every change; its calls then wait for the tunnel (see [awaitProxyPort]).
     */
    val foregrounds: StateFlow<Long> = _foregrounds.asStateFlow()

    private val _inFront = MutableStateFlow(false)

    /**
     * Whether the app is in front, the tunnel's foreground lifecycle: true from [onStart] to
     * [onStop].
     */
    val inFront: StateFlow<Boolean> = _inFront.asStateFlow()

    private val _keepAlive = MutableStateFlow(false)

    /**
     * Whether an active background session (such as Voice Live) is holding the tunnel open across
     * [onStop].
     */
    val keepAlive: StateFlow<Boolean> = _keepAlive.asStateFlow()

    /** The proxy's port while the tunnel is up, else null. */
    val proxyPort: Int? get() = (_state.value as? State.Up)?.proxyPort

    private val lock = Mutex()

    @Volatile
    private var foregrounded = false
    private val keepAliveHolds = AtomicInteger(0)
    private val wanted: Boolean get() = foregrounded || keepAliveHolds.get() > 0

    @Volatile
    private var running: RunningTunnel? = null

    /** When the running tunnel last shook hands, in Unix seconds (0: not yet); null while none runs. */
    val lastHandshakeUnix: Long? get() = running?.takeIf { it.isRunning }?.lastHandshakeUnix

    override fun onStart(owner: LifecycleOwner) {
        foregrounded = true
        reconcile(restart = false)
        _inFront.value = true
        _foregrounds.update { it + 1 }
    }

    override fun onStop(owner: LifecycleOwner) {
        foregrounded = false
        _inFront.value = false
        reconcile(restart = false)
    }

    /**
     * Holds the tunnel open while the returned handle is not closed, even after [onStop]. Closing
     * the last hold while the app is in the background reconciles and stops the tunnel immediately.
     */
    fun holdKeepAlive(): AutoCloseable {
        val count = keepAliveHolds.incrementAndGet()
        if (count == 1) {
            _keepAlive.value = true
        }
        reconcile(restart = false)
        val released = AtomicBoolean(false)
        return AutoCloseable {
            if (released.compareAndSet(false, true)) {
                val remaining = keepAliveHolds.decrementAndGet()
                if (remaining == 0) {
                    _keepAlive.value = false
                    reconcile(restart = false)
                }
            }
        }
    }

    /**
     * The credentials changed (enrollment, or a refreshed tunnel JSON): restart the tunnel with
     * them if the app is in front.
     */
    fun credentialsChanged() = reconcile(restart = true)

    /** [credentialsChanged] that returns once the tunnel has restarted, or is down in the background. */
    suspend fun restart() = lock.withLock {
        stopLocked()
        if (wanted) startLocked()
    }

    /** Runs [block] with the tunnel down, and starts it after that with the credentials there are then. */
    suspend fun <T> whileStopped(block: suspend () -> T): T = lock.withLock {
        stopLocked()
        try {
            block()
        } finally {
            if (wanted) startLocked()
        }
    }

    /** Starts a tunnel that failed to start once more. A running one stays. */
    fun retry() = reconcile(restart = false)

    /**
     * Waits until the tunnel is up and answers its proxy port, or null once [timeout] passed.
     * Every call through the proxied client waits here first.
     */
    suspend fun awaitProxyPort(timeout: Duration = CALL_WAIT): Int? =
        withTimeoutOrNull(timeout) { _state.filterIsInstance<State.Up>().first().proxyPort }

    /** [awaitProxyPort] for OkHttp's threads. Never call it on the main thread. */
    fun awaitProxyPortBlocking(timeout: Duration = CALL_WAIT): Int? = runBlocking { awaitProxyPort(timeout) }

    private fun reconcile(restart: Boolean) {
        scope.launch {
            // Without a handshake nothing has left the phone, so no answer can come either.
            if (!wanted && lastHandshakeUnix != 0L) withTimeoutOrNull(ANSWER_WAIT) { beforeStop() }
            lock.withLock {
                if (restart) stopLocked()
                if (wanted) startLocked() else stopLocked()
            }
        }
    }

    private fun startLocked() {
        val current = running
        if (current != null) {
            if (current.isRunning) return
            log("tunnel: the core stopped on its own; starting it again")
            stopLocked()
        }
        val creds = credentials.current()
        if (creds == null) {
            _state.value = State.NotEnrolled
            return
        }
        _state.value = State.Starting
        val tunnel = try {
            core.start(creds.tunnelJson, creds.privateKey)
        } catch (e: Exception) {
            log("tunnel: start failed: $e")
            _state.value = State.Failed(e.message ?: e.javaClass.simpleName)
            return
        }
        running = tunnel
        _state.value = State.Up(tunnel.proxyPort)
    }

    private fun stopLocked() {
        val tunnel = running
        running = null
        if (tunnel != null) {
            try {
                tunnel.stop()
            } catch (e: Exception) {
                log("tunnel: stop failed: $e")
            }
        }
        _state.value = State.Stopped
    }

    companion object {
        /** How long a call waits for the tunnel before it fails. */
        val CALL_WAIT: Duration = 10.seconds

        /** How long the tunnel outlives the app's time in front at most: an edge gone silent answers never. */
        val ANSWER_WAIT: Duration = 3.seconds
    }
}
