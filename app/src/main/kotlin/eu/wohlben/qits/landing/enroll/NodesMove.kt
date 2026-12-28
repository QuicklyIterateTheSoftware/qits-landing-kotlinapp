package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.tunnel.TunnelCredentials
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
import kotlin.time.Duration.Companion.seconds

/** What the app does with its tunnel for [NodesMove]. */
interface Ways {
    /** Whether the tunnel in use could not be started. */
    val failed: Boolean

    fun retry()

    /** Waits until no call of the app is under way; false when there is no such moment for a while. */
    suspend fun quiet(): Boolean

    /** Stores the other way with [change] and restarts the tunnel with it. */
    suspend fun switch(change: () -> Unit)
}

/** What one [NodesMove.refresh] found. */
enum class NodesRefresh { UNCHANGED, UPDATED, REMOVED, FAILED }

/**
 * Brings a phone from qits-network-access to the network of the nodes, and back when that does not work
 * (qits-5348). The phone registers with the id, name and key it has: the sign-in hangs on the id, so nobody has
 * to sign in again. Both ways stay stored, and each is tried beside the other before it is used.
 *
 * **It never ends an enrollment.** An installed app can be mended by an update only, and an update needs the sign-in.
 */
class NodesMove(
    private val nodes: NodesClient,
    private val store: EnrollmentStore,
    private val trial: WayTrial,
    private val ways: Ways,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    private val lock = Mutex()

    /** Runs [block] with nothing else here deciding about the way. */
    suspend fun <T> alone(block: suspend () -> T): T = lock.withLock { block() }

    suspend fun onNodes(): Boolean = way()?.inUse == true

    /**
     * The old way is in use and works: goes over to the nodes when they let devices in. True when it did. Until
     * the entrance is open this is one read, and nothing is stored.
     */
    suspend fun consider(peerId: String, publicKey: String?): Boolean {
        val before = way()
        if (publicKey == null || before?.removed == true || !due(before)) return false
        if (!nodes.entranceIsOpen()) return false
        val name = withContext(Dispatchers.IO) { store.load() }?.name ?: return false
        // Written before it is asked: when the answer gets lost, the phone may be registered all the same.
        change(peerId) { it.copy(asked = true) }
        when (val result = nodes.register(peerId, name, publicKey)) {
            RegisterResult.Registered -> Unit
            RegisterResult.Removed -> {
                log("nodes: this phone was removed there; it stays in the old network")
                change(peerId) { it.copy(removed = true) }
                return false
            }
            is RegisterResult.Refused -> {
                log("nodes: they do not take this phone (${result.reason}); the next try is in a day")
                change(peerId) { it.copy(asked = before?.asked == true, notBefore = tomorrow()) }
                return false
            }
            is RegisterResult.Unknown -> {
                log("nodes: whether they have this phone is not known (${result.reason})")
                return false
            }
        }
        return goThere(peerId, whenQuiet = true)
    }

    /** The nodes are in use: takes over a changed tunnel, once it has worked. */
    suspend fun refresh(peerId: String): NodesRefresh {
        when (val device = nodes.device(peerId)) {
            DeviceResult.Active -> Unit
            DeviceResult.Removed -> return NodesRefresh.REMOVED
            is DeviceResult.Unknown -> {
                log("nodes: no word about this phone (${device.reason}); keeping the current config")
                return NodesRefresh.FAILED
            }
        }
        val tunnel = nodes.tunnel(peerId) ?: return NodesRefresh.FAILED
        if (way()?.tunnelJson?.let { store.sameJson(it, tunnel) } == true) return NodesRefresh.UNCHANGED
        if (!works(tunnel)) return NodesRefresh.FAILED
        ways.switch { store.changeNodesWay(peerId) { it.copy(tunnelJson = tunnel) } }
        return NodesRefresh.UPDATED
    }

    /**
     * qits-network-access has this phone no more: whether that is the end of the enrollment. It is not while the
     * nodes have the phone, nor while they were asked to take it and do not say that it was removed.
     */
    suspend fun hasEnded(peerId: String): Boolean {
        val way = way()
        if (way?.removed == true) return true
        return when (nodes.device(peerId)) {
            DeviceResult.Removed -> true
            DeviceResult.Active -> {
                change(peerId) { it.copy(asked = true) }
                goThere(peerId, whenQuiet = false)
                false
            }
            is DeviceResult.Unknown -> way?.asked != true
        }
    }

    /** The nodes removed the phone, the old network has it still. */
    suspend fun backForGood(peerId: String) = ways.switch {
        store.changeNodesWay(peerId) { it.copy(inUse = false, removed = true, silentSince = null) }
    }

    private suspend fun goThere(peerId: String, whenQuiet: Boolean): Boolean {
        val tunnel = nodes.tunnel(peerId) ?: return false
        change(peerId) { it.copy(tunnelJson = tunnel) }
        if (!works(tunnel)) {
            log("nodes: the way through them does not work; the next try is in a day")
            change(peerId) { it.copy(notBefore = tomorrow()) }
            return false
        }
        // The switch cuts whatever is under way, a download too. The next round is soon enough.
        if (whenQuiet && !ways.quiet()) return false
        ways.switch { store.changeNodesWay(peerId) { it.copy(inUse = true, silentSince = null) } }
        log("nodes: this phone goes through them now")
        return true
    }

    /**
     * While the app is in front, also with nobody signed in: looks after the way in use, and takes the other one
     * when this one has been silent for [SILENCE] and the other one works. Never returns.
     */
    suspend fun watch(inFront: Flow<Boolean>) = inFront.distinctUntilChanged().collectLatest { front ->
        while (front) {
            val next = try {
                lock.withLock { look() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("nodes: looking after the way failed: ${e.javaClass.simpleName}")
                CALM
            }
            delay(next)
        }
    }

    /** One look at the way in use; how long to wait until the next one. */
    internal suspend fun look(): Duration {
        val way = way() ?: return CALM
        // The edge of the nodes is a name, so a start without a network fails, and nothing starts it again.
        val failed = way.inUse && ways.failed
        if (failed) ways.retry()
        val old = withContext(Dispatchers.IO) { store.oldTunnel() }
        val other = (if (way.inUse) old else way.tunnelJson.takeUnless { way.removed })
            ?: return if (failed) UNEASY else CALM
        if (trial.inUseAnswers()) {
            change(way.peerId) { it.copy(silentSince = null) }
            return CALM
        }
        // Stored, so that several short looks at the app count together.
        val now = clock()
        val since = way.silentSince?.takeIf { it <= now } ?: now
        change(way.peerId) { it.copy(silentSince = since) }
        // Asked once more at the end: the phone's own network may have come back in between.
        if (now - since >= SILENCE.inWholeMilliseconds && works(other) && !trial.inUseAnswers()) {
            log("nodes: the way in use is silent, going ${if (way.inUse) "back to the old one" else "through the nodes"}")
            ways.switch {
                store.changeNodesWay(way.peerId) {
                    it.copy(inUse = !way.inUse, silentSince = null, notBefore = if (way.inUse) tomorrow() else it.notBefore)
                }
            }
            return CALM
        }
        return UNEASY
    }

    private suspend fun works(tunnelJson: String): Boolean {
        val key = withContext(Dispatchers.IO) { store.load() }?.privateKey ?: return false
        return trial.works(TunnelCredentials(tunnelJson, key))
    }

    private suspend fun way(): NodesWay? = withContext(Dispatchers.IO) { store.nodesWay() }

    private suspend fun change(peerId: String, change: (NodesWay) -> NodesWay) =
        withContext(Dispatchers.IO) { store.changeNodesWay(peerId, change) }

    private fun tomorrow() = clock() + PAUSE.inWholeMilliseconds

    /** A time further off than a pause was written by a clock that has been set back since. */
    private fun due(way: NodesWay?): Boolean {
        val wait = (way?.notBefore ?: 0) - clock()
        return wait <= 0 || wait > PAUSE.inWholeMilliseconds
    }

    companion object {
        val SILENCE: Duration = 3.minutes
        val PAUSE: Duration = 24.hours
        internal val CALM: Duration = 1.minutes
        internal val UNEASY: Duration = 10.seconds
    }
}
