package eu.wohlben.qits.landing.tunnel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Whether a way into the network works. */
interface WayTrial {
    /**
     * Tries [credentials] in a tunnel of its own. The tunnel in use goes on beside it, unless both lead to the same
     * server: that knows the phone by its key, and answers only the tunnel that called last.
     */
    suspend fun works(credentials: TunnelCredentials): Boolean

    /** Whether the tunnel in use gets an answer. */
    suspend fun inUseAnswers(): Boolean
}

/**
 * Tries a way with a second tunnel and real HTTPS calls to [urls], each of which has to answer within [limit].
 * Any status is an answer: TLS has shown that it is the platform's.
 *
 * It never sends the session's tokens. A refresh whose answer is lost in a tunnel that does not work ends the
 * sign-in.
 */
class HttpsWayTrial(
    private val core: TunnelCore,
    private val base: OkHttpClient,
    tunnel: TunnelController,
    private val urls: List<HttpUrl>,
    private val limit: Duration = LIMIT,
    private val log: (String) -> Unit = {},
) : WayTrial {
    private val inUse = TunnelHttp.client(tunnel, base)

    override suspend fun works(credentials: TunnelCredentials): Boolean {
        // Set where it starts: a cancelled withContext throws its result away, and nobody would stop the tunnel.
        var started: RunningTunnel? = null
        val connections = ConnectionPool()
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    started = core.start(credentials.tunnelJson, credentials.privateKey)
                } catch (e: Exception) {
                    log("tunnel: the trial could not start: ${e.message}")
                }
            }
            val port = started?.proxyPort ?: return false
            val client = TunnelHttp.client(base.newBuilder().connectionPool(connections).build(), { port }, { port })
            return withTimeoutOrNull(limit) {
                urls.forEach { while (!client.answers(it)) delay(AGAIN) }
                true
            } ?: false
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    started?.stop()
                } catch (e: Exception) {
                    log("tunnel: the trial could not be stopped: ${e.message}")
                }
                connections.evictAll()
            }
        }
    }

    override suspend fun inUseAnswers(): Boolean = withTimeoutOrNull(limit) { inUse.answers(urls.first()) } ?: false

    private suspend fun OkHttpClient.answers(url: HttpUrl): Boolean = suspendCancellableCoroutine { waiting ->
        val call = newCall(Request.Builder().url(url).build())
        waiting.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (waiting.isActive) waiting.resume(false)
            }

            override fun onResponse(call: Call, response: Response) {
                response.close()
                if (waiting.isActive) waiting.resume(true)
            }
        })
    }

    companion object {
        /** The design's bound (qits-5348). */
        val LIMIT: Duration = 20.seconds
        private val AGAIN = 500.milliseconds

        /** What a phone cannot do without: the sign-in and the service that keeps its config. Both without a sign-in. */
        fun urls(domain: String): List<HttpUrl> = listOf(
            "https://idp.qits.$domain/idp/jwks".toHttpUrl(),
            "https://nodes.$domain/nodes/api/device-entrance".toHttpUrl(),
        )
    }
}
