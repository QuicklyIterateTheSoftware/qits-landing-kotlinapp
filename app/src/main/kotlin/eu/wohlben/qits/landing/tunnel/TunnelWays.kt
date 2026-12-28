package eu.wohlben.qits.landing.tunnel

import eu.wohlben.qits.landing.auth.AuthSession
import eu.wohlben.qits.landing.enroll.Ways
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The app's one tunnel, as `NodesMove` leads it from one way to the other. [http] is the estate's client. */
class TunnelWays(
    private val tunnel: TunnelController,
    private val session: AuthSession,
    private val edge: EdgeWatch,
    private val http: OkHttpClient,
    private val patience: Duration = 30.seconds,
    private val onAnsweringAgain: () -> Unit = {},
) : Ways {
    override val failed: Boolean get() = tunnel.state.value is TunnelController.State.Failed

    override fun retry() = tunnel.retry()

    override suspend fun quiet(): Boolean = withTimeoutOrNull(patience) {
        while (http.dispatcher.runningCallsCount() + http.dispatcher.queuedCallsCount() > 0) delay(50.milliseconds)
        true
    } ?: false

    /** Once begun it is finished, also when the app leaves the front meanwhile: then the tunnel is down after it. */
    override suspend fun switch(change: () -> Unit) = withContext(NonCancellable + Dispatchers.IO) {
        val silent = edge.silent.value
        session.whileIdle {
            change()
            runBlocking { tunnel.restart() }
        }
        edge.reset()
        if (silent) onAnsweringAgain()
    }
}
