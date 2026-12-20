package eu.wohlben.qits.landing.enroll

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * The signed-in person's access token, for calls that need one. Sign-in (qits-4201) supplies the
 * real one; until then [NONE] answers null and nothing that needs a bearer is called.
 */
fun interface BearerSource {
    fun current(): String?

    companion object {
        val NONE = BearerSource { null }
    }
}

/** What [PeerTunnelClient.tunnel] got back. */
sealed interface PeerTunnelResult {
    /** 200: the tunnel JSON, `{peerId, tunnelIp, edge}`, what `tunnel.Start` takes. */
    data class Tunnel(val tunnelJson: String) : PeerTunnelResult

    /** 404: network-access has no such peer (or no longer an active one). */
    data object Gone : PeerTunnelResult

    /** 401/403: the bearer is not (or no longer) good for this peer. */
    data object Unauthorized : PeerTunnelResult

    data class Failed(val reason: String) : PeerTunnelResult
}

/**
 * qits-network-access's `getPeerTunnel`, `GET /network-access/api/peers/{peerId}/tunnel`, at
 * `https://network-access.qits.<domain>`. network-access is a private app: [client] is the proxied
 * one (`QitsApp.http`), and the call needs the signed-in person's bearer.
 */
class PeerTunnelClient(private val client: OkHttpClient, private val base: HttpUrl) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun tunnel(peerId: String, bearer: String): PeerTunnelResult = withContext(Dispatchers.IO) {
        val url = base.newBuilder()
            .addPathSegments("network-access/api/peers")
            .addPathSegment(peerId)
            .addPathSegment("tunnel")
            .build()
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer $bearer")
            .header("Accept", "application/json")
            .build()
        try {
            client.newCall(request).execute().use { response ->
                when (response.code) {
                    200 -> parse(response.body.string(), peerId)
                    401, 403 -> PeerTunnelResult.Unauthorized
                    404 -> PeerTunnelResult.Gone
                    else -> PeerTunnelResult.Failed("getPeerTunnel answered HTTP ${response.code}")
                }
            }
        } catch (e: IOException) {
            PeerTunnelResult.Failed("getPeerTunnel: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun parse(text: String, peerId: String): PeerTunnelResult = try {
        val tunnel = TunnelJson.of(json.parseToJsonElement(text).jsonObject)
        if (TunnelJson.peerId(tunnel) != peerId) {
            PeerTunnelResult.Failed("getPeerTunnel answered another peer")
        } else {
            PeerTunnelResult.Tunnel(tunnel.toString())
        }
    } catch (e: SerializationException) {
        PeerTunnelResult.Failed("getPeerTunnel's answer is not a tunnel: ${e.message}")
    } catch (e: IllegalArgumentException) {
        PeerTunnelResult.Failed("getPeerTunnel's answer is not a tunnel: ${e.message}")
    }

    companion object {
        fun base(domain: String): HttpUrl = "https://network-access.qits.$domain/".toHttpUrl()
    }
}

/** What one [TunnelRefresher.refresh] did. */
enum class RefreshOutcome {
    /** No signed-in bearer (sign-in is qits-4201), or not enrolled: nothing was called. */
    SKIPPED,

    /** The tunnel JSON is what was stored already. */
    UNCHANGED,

    /** A new tunnel JSON was stored and the tunnel told to restart with it. */
    UPDATED,

    /** The call failed or was refused; the stored tunnel JSON stays. */
    FAILED,
}

/**
 * Keeps the stored tunnel JSON current (an edge's new address, port or key): on each start, when
 * a bearer is available, asks network-access for the peer's tunnel and, when it changed, stores it
 * and calls [onChanged] (the controller's `credentialsChanged`). Without a bearer it calls nothing.
 */
class TunnelRefresher(
    private val client: PeerTunnelClient,
    private val store: EnrollmentStore,
    private val bearer: BearerSource,
    private val onChanged: () -> Unit,
    private val log: (String) -> Unit = {},
) {
    suspend fun refresh(): RefreshOutcome {
        val token = bearer.current() ?: return RefreshOutcome.SKIPPED
        val peerId = withContext(Dispatchers.IO) { store.peerId() } ?: return RefreshOutcome.SKIPPED
        return when (val result = client.tunnel(peerId, token)) {
            is PeerTunnelResult.Tunnel -> {
                val changed = withContext(Dispatchers.IO) { store.updateTunnel(result.tunnelJson) }
                if (!changed) {
                    RefreshOutcome.UNCHANGED
                } else {
                    log("enrollment: the tunnel of peer $peerId changed; restarting with it")
                    onChanged()
                    RefreshOutcome.UPDATED
                }
            }
            PeerTunnelResult.Gone -> {
                log("enrollment: network-access has no active peer $peerId")
                RefreshOutcome.FAILED
            }
            PeerTunnelResult.Unauthorized -> RefreshOutcome.FAILED
            is PeerTunnelResult.Failed -> {
                log("enrollment: the tunnel refresh failed: ${result.reason}")
                RefreshOutcome.FAILED
            }
        }
    }
}
