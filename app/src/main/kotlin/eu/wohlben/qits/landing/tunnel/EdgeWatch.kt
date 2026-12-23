package eu.wohlben.qits.landing.tunnel

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Notices that the edge no longer answers this phone (qits-5026). A revoked peer is taken out of the
 * edge's configuration, so it never shakes hands again: neither network-access's REVOKED nor the
 * idp's `invalid_grant` can reach the phone, for both would come through the tunnel. What is left to
 * see is silence, and silence is also what a phone without a network sees. So [silent] ends nothing
 * by itself; the app hides what it read and lets the person decide.
 *
 * On the estate's client, below the wait for the tunnel: an answer means the edge is there; a call
 * that failed, in front and over a running tunnel without a live handshake, means silence.
 */
class EdgeWatch(private val tunnel: TunnelController, private val clock: () -> Long = System::currentTimeMillis) : Interceptor {
    private val _silent = MutableStateFlow(false)

    /** The last call found no edge. True until a call is answered or [reset]. */
    val silent: StateFlow<Boolean> = _silent.asStateFlow()

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = try {
            chain.proceed(chain.request())
        } catch (e: IOException) {
            // A cancelled call, or one the background cut off, says nothing about the edge.
            if (!chain.call().isCanceled() && tunnel.inFront.value && !hasLiveHandshake()) _silent.value = true
            throw e
        }
        _silent.value = false
        return response
    }

    /** The phone is enrolled anew, or no longer: what was seen was another peer's. */
    fun reset() {
        _silent.value = false
    }

    /** True also while no tunnel runs: then there is nothing to judge. */
    private fun hasLiveHandshake(): Boolean {
        val last = tunnel.lastHandshakeUnix ?: return true
        return last > 0 && clock() - last * 1000 < STALE.inWholeMilliseconds
    }

    private companion object {
        /** WireGuard refuses a session three minutes after its handshake. */
        val STALE: Duration = 3.minutes
    }
}
