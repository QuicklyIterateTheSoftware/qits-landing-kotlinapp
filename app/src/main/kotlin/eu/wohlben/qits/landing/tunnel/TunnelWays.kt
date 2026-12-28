package eu.wohlben.qits.landing.tunnel

import eu.wohlben.qits.landing.auth.AuthSession
import eu.wohlben.qits.landing.enroll.Ways
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Where a switch and a trial run. While token calls are held back each of them blocks a thread of
 * `Dispatchers.IO`, and with all of those blocked the switch that they wait for could not go on there.
 * The threads of this one are beside those.
 */
internal val TunnelThreads: CoroutineDispatcher =
    Executors.newCachedThreadPool { Thread(it, "tunnel-ways").apply { isDaemon = true } }.asCoroutineDispatcher()

/** The app's one tunnel, as `NodesMove` leads it from one way to the other. [calls] are those of the estate's client. */
class TunnelWays(
    private val tunnel: TunnelController,
    private val session: AuthSession,
    private val edge: EdgeWatch,
    private val calls: CallsUnderWay,
    private val patience: Duration = 30.seconds,
    private val onAnsweringAgain: () -> Unit = {},
) : Ways {
    override val failed: Boolean get() = tunnel.state.value is TunnelController.State.Failed

    override fun retry() = tunnel.retry()

    override suspend fun quiet(): Boolean = withTimeoutOrNull(patience) {
        while (!calls.none) delay(50.milliseconds)
        true
    } ?: false

    override suspend fun switch(change: () -> Unit) = whileNoToken {
        change()
        tunnel.restart()
    }

    override suspend fun tryInstead(trial: suspend () -> Boolean, change: () -> Unit): Boolean = whileNoToken {
        tunnel.whileStopped { (inFront(trial) == true).also { if (it) change() } }
    }

    /** What [block] answers, or null when the app leaves the front before that. */
    private suspend fun <T> inFront(block: suspend () -> T): T? = coroutineScope {
        val answer = async { block() }
        val leaving = launch {
            tunnel.inFront.first { !it }
            answer.cancel()
        }
        try {
            answer.await()
        } catch (e: CancellationException) {
            null
        } finally {
            leaving.cancel()
        }
    }

    /** Once begun it is finished, also when the app leaves the front meanwhile: then the tunnel is down after it. */
    private suspend fun <T> whileNoToken(block: suspend () -> T): T = withContext(NonCancellable + TunnelThreads) {
        val silent = edge.silent.value
        val result = session.whileIdle { runBlocking { block() } }
        edge.reset()
        if (silent) onAnsweringAgain()
        result
    }
}
