package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.tunnel.TunnelCredentials
import eu.wohlben.qits.landing.tunnel.TunnelThreads
import eu.wohlben.qits.landing.tunnel.WayTrial
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

    /**
     * Runs [trial] with the tunnel in use down, and starts it again after that: with [change] when the trial was
     * good, else as it was. No token call can begin before that is done.
     */
    suspend fun tryInstead(trial: suspend () -> Boolean, change: () -> Unit): Boolean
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

    /** There is a network again: something to do for a [watch] that waits. */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** How long to wait after the next trial that fails, and until when after the last one. */
    private var pause = CALM
    private var trialAt = 0L

    /** The phone's network came back. The pauses between trials were for a phone without one. */
    fun networkBack() {
        wake.trySend(Unit)
    }

    /** Runs [block] with nothing else here deciding about the way. */
    suspend fun <T> alone(block: suspend () -> T): T = lock.withLock { block() }

    suspend fun onNodes(): Boolean = way()?.inUse == true

    /**
     * The old way is in use and works: goes over to the nodes when they let devices in. True when it did. Until
     * the entrance is open this is one read, and nothing is stored.
     */
    suspend fun consider(peerId: String, publicKey: String?): Boolean {
        val before = way()
        if (publicKey == null || before?.removed == true || !due(before?.notBefore ?: 0)) return false
        if (!nodes.entranceIsOpen()) return false
        val name = withContext(Dispatchers.IO) { store.load() }?.name ?: return false
        // Written before it is asked: when the answer gets lost, the phone may be registered all the same.
        if (!change(peerId) { it.copy(asked = true) }) return false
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
        val way = way()
        if (way?.tunnelJson?.let { store.sameJson(it, tunnel) } == true) return NodesRefresh.UNCHANGED
        if (way?.refused?.let { store.sameJson(it, tunnel) } == true && !due(way.refusedUntil)) return NodesRefresh.UNCHANGED
        // The trial leads to the same server with the same key, which cuts the tunnel in use.
        if (!ways.quiet()) return NodesRefresh.FAILED
        val taken = ways.tryInstead({ works(tunnel) }) { store.changeNodesWay(peerId) { it.copy(tunnelJson = tunnel, refused = null, refusedUntil = 0) } }
        if (taken) return NodesRefresh.UPDATED
        log("nodes: the changed config does not work; keeping the current one")
        // Each trial takes the tunnel away. When the current one is silent too, the config was not at fault.
        if (trial.inUseAnswers()) change(peerId) { it.copy(refused = tunnel, refusedUntil = tomorrow()) }
        return NodesRefresh.FAILED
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
            if (withTimeoutOrNull(next) { wake.receive() } != null) trialsAnew()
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
            trialsAnew()
            return CALM
        }
        // Stored, so that several short looks at the app count together.
        val now = clock()
        val since = way.silentSince?.takeIf { it <= now } ?: now
        change(way.peerId) { it.copy(silentSince = since) }
        if (now - since < SILENCE.inWholeMilliseconds || trialAt - now in 1..LONGEST.inWholeMilliseconds) return UNEASY
        if (!works(other)) {
            // Most likely the phone has no network, and each trial is a tunnel.
            trialAt = clock() + pause.inWholeMilliseconds
            pause = minOf(pause * 2, LONGEST)
            return UNEASY
        }
        // Asked once more: the phone's own network may have come back in between.
        if (!trial.inUseAnswers()) {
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

    private fun trialsAnew() {
        pause = CALM
        trialAt = 0
    }

    internal suspend fun works(tunnelJson: String): Boolean {
        val key = withContext(TunnelThreads) { store.load() }?.privateKey ?: return false
        return trial.works(TunnelCredentials(tunnelJson, key))
    }

    private suspend fun way(): NodesWay? = withContext(Dispatchers.IO) { store.nodesWay() }

    private suspend fun change(peerId: String, change: (NodesWay) -> NodesWay): Boolean =
        withContext(Dispatchers.IO) { store.changeNodesWay(peerId, change) }

    private fun tomorrow() = clock() + PAUSE.inWholeMilliseconds

    /** A time further off than a pause was written by a clock that has been set back since. */
    private fun due(time: Long): Boolean {
        val wait = time - clock()
        return wait <= 0 || wait > PAUSE.inWholeMilliseconds
    }

    companion object {
        val SILENCE: Duration = 3.minutes
        val PAUSE: Duration = 24.hours
        internal val CALM: Duration = 1.minutes

        /** The longest pause between two trials while nothing answers. */
        internal val LONGEST: Duration = 5.minutes
        internal val UNEASY: Duration = 10.seconds
    }
}
