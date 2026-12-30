package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.tunnel.TunnelCredentials
import eu.wohlben.qits.landing.tunnel.TunnelThreads
import eu.wohlben.qits.landing.tunnel.WayTrial
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** What the app does with its tunnel while [TunnelRefresher] tries a changed config. */
interface Ways {
    /** Waits until no call of the app is under way; false when there is no such moment for a while. */
    suspend fun quiet(): Boolean

    /**
     * Runs [trial] with the tunnel in use down, and starts it again after that: with [change] when the trial was
     * good, else as it was. No token call can begin before that is done.
     */
    suspend fun tryInstead(trial: suspend () -> Boolean, change: () -> Unit): Boolean
}

/** What one [TunnelRefresher.refresh] did. */
enum class RefreshOutcome {
    /** Nobody signed in, or not enrolled: nothing was called. */
    SKIPPED,

    /** The tunnel JSON is what was stored already (in any key order). */
    UNCHANGED,

    /** A new tunnel JSON was stored and the tunnel told to restart with it. */
    UPDATED,

    /** The nodes say the device was removed: the enrollment was dropped. */
    REVOKED,

    /** The call failed or was refused; the stored tunnel JSON stays, the next interval tries again. */
    FAILED,
}

/**
 * Keeps the stored tunnel JSON current (the device is managed): asks `nodes-control` for the device
 * (`getDevice`: still active?) and its connection (`getDeviceConnection`). A changed connection is
 * tried with [trial] while the tunnel in use is down and no token call is under way ([ways]), and
 * stored once it has worked; a removed device calls [onRevoked], which drops the enrollment and the
 * session. Anything else keeps the current config. [signedIn] false calls nothing: both reads need
 * the person's bearer.
 */
class TunnelRefresher(
    private val nodes: NodesClient,
    private val store: EnrollmentStore,
    private val trial: WayTrial,
    private val ways: Ways,
    private val signedIn: () -> Boolean,
    private val onRevoked: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    private val lock = Mutex()
    private var refused: String? = null
    private var refusedUntil: Long = 0L

    suspend fun refresh(): RefreshOutcome = lock.withLock { round() }

    private suspend fun round(): RefreshOutcome {
        if (!signedIn()) return RefreshOutcome.SKIPPED
        val peerId = withContext(Dispatchers.IO) { store.peerId() } ?: return RefreshOutcome.SKIPPED
        when (val device = nodes.device(peerId)) {
            DeviceResult.Active -> Unit
            DeviceResult.Removed -> return revoked(peerId, "the nodes removed it")
            is DeviceResult.Unknown -> return failed("nodes: no word about this phone (${device.reason})")
        }
        val tunnel = nodes.tunnel(peerId) ?: return failed("nodes: no connection for this phone")
        val current = withContext(Dispatchers.IO) { store.tunnelJson() }
        if (current != null && store.sameJson(current, tunnel)) return RefreshOutcome.UNCHANGED
        if (refused?.let { store.sameJson(it, tunnel) } == true && !due(refusedUntil)) return RefreshOutcome.UNCHANGED
        // The trial leads to the same server with the same key, which cuts the tunnel in use.
        if (!ways.quiet()) return failed("calls are under way")
        val taken = ways.tryInstead({ works(tunnel) }) { store.updateTunnel(tunnel) }
        if (taken) {
            refused = null
            refusedUntil = 0L
            log("enrollment: the tunnel of device $peerId changed; restarting with it")
            return RefreshOutcome.UPDATED
        }
        log("nodes: the changed config does not work; keeping the current one")
        // Each trial takes the tunnel away. When the current one is silent too, the config was not at fault.
        if (trial.inUseAnswers()) {
            refused = tunnel
            refusedUntil = clock() + PAUSE.inWholeMilliseconds
        }
        return RefreshOutcome.FAILED
    }

    internal suspend fun works(tunnelJson: String): Boolean {
        val key = withContext(TunnelThreads) { store.load() }?.privateKey ?: return false
        return trial.works(TunnelCredentials(tunnelJson, key))
    }

    /**
     * Refreshes on every change of [active] to true (the app came to the front with a session: the
     * tunnel's start, or a sign-in) and then every [interval] while it stays true. A false cancels
     * the wait. Never returns: collect it on the process scope.
     */
    suspend fun keepCurrent(
        active: Flow<Boolean>,
        interval: Duration = INTERVAL,
        wait: suspend (Duration) -> Unit = { delay(it) },
    ) {
        active.distinctUntilChanged().collectLatest { on ->
            while (on) {
                try {
                    if (refresh() == RefreshOutcome.REVOKED) return@collectLatest
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("enrollment: the tunnel refresh failed: ${e.javaClass.simpleName}")
                }
                wait(interval)
            }
        }
    }

    private fun revoked(peerId: String, why: String): RefreshOutcome {
        log("enrollment: device $peerId is removed ($why); enroll again")
        onRevoked()
        return RefreshOutcome.REVOKED
    }

    private fun failed(reason: String): RefreshOutcome {
        log("enrollment: the tunnel refresh failed, keeping the current config: $reason")
        return RefreshOutcome.FAILED
    }

    /** A time further off than a pause was written by a clock that has been set back since. */
    private fun due(time: Long): Boolean {
        val wait = time - clock()
        return wait <= 0 || wait > PAUSE.inWholeMilliseconds
    }

    companion object {
        /** How often the config is asked for while the app is in front (owner, qits-4201). */
        val INTERVAL: Duration = 15.minutes

        /** How long a changed config that did not work is left alone while the current one works. */
        val PAUSE: Duration = 24.hours
    }
}
