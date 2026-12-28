package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.auth.NotSignedInException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** What [PeerTunnelClient.peer] got back. */
sealed interface PeerResult {
    /** 200 with `status: ACTIVE`. [publicKey]: the phone's, as its tunnel has proven it. */
    data class Active(val publicKey: String?) : PeerResult

    /**
     * The peer is revoked (200 with another `status`) or network-access has no such peer (its own
     * 404, a JSON `{message}`): the phone must enroll again.
     */
    data class Gone(val why: String) : PeerResult

    /** 401/403, or nobody signed in: the bearer is not (or no longer) good for this call. */
    data object Unauthorized : PeerResult

    data class Failed(val reason: String) : PeerResult
}

/** What [PeerTunnelClient.tunnel] got back. */
sealed interface PeerTunnelResult {
    /** 200: the tunnel JSON, `{peerId, tunnelIp, edge}`, what `tunnel.Start` takes. */
    data class Tunnel(val tunnelJson: String) : PeerTunnelResult

    /** network-access's own 404: no such peer. */
    data object Gone : PeerTunnelResult

    /** 401/403, or nobody signed in. */
    data object Unauthorized : PeerTunnelResult

    data class Failed(val reason: String) : PeerTunnelResult
}

/**
 * qits-network-access's peer reads at `https://network-access.qits.<domain>`: `getPeer`
 * (`GET /network-access/api/peers/{peerId}`, its `status`) and `getPeerTunnel`
 * (`GET /network-access/api/peers/{peerId}/tunnel`). network-access is a private app, so [client]
 * is the proxied one with the signed-in person's bearer (`QitsApp.authenticated`).
 */
class PeerTunnelClient(private val client: OkHttpClient, private val base: HttpUrl) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun peer(peerId: String): PeerResult = withContext(Dispatchers.IO) {
        try {
            client.newCall(get(peerId)).execute().use { response ->
                val text = response.body.string()
                when {
                    response.code == 200 -> status(text)
                    response.code == 401 || response.code == 403 -> PeerResult.Unauthorized
                    isOwnNotFound(response, text) -> PeerResult.Gone("network-access has no peer $peerId")
                    else -> PeerResult.Failed("getPeer answered HTTP ${response.code}")
                }
            }
        } catch (e: NotSignedInException) {
            PeerResult.Unauthorized
        } catch (e: IOException) {
            PeerResult.Failed("getPeer: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    suspend fun tunnel(peerId: String): PeerTunnelResult = withContext(Dispatchers.IO) {
        try {
            client.newCall(get(peerId, "tunnel")).execute().use { response ->
                val text = response.body.string()
                when {
                    response.code == 200 -> parse(text, peerId)
                    response.code == 401 || response.code == 403 -> PeerTunnelResult.Unauthorized
                    isOwnNotFound(response, text) -> PeerTunnelResult.Gone
                    else -> PeerTunnelResult.Failed("getPeerTunnel answered HTTP ${response.code}")
                }
            }
        } catch (e: NotSignedInException) {
            PeerTunnelResult.Unauthorized
        } catch (e: IOException) {
            PeerTunnelResult.Failed("getPeerTunnel: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun get(peerId: String, vararg more: String): Request {
        val url = base.newBuilder().addPathSegments("network-access/api/peers").addPathSegment(peerId)
        more.forEach(url::addPathSegment)
        return Request.Builder().url(url.build()).header("Accept", "application/json").build()
    }

    private fun status(text: String): PeerResult = try {
        val peer = json.parseToJsonElement(text).jsonObject
        when (val status = peer["status"]?.jsonPrimitive?.content) {
            "ACTIVE" -> PeerResult.Active(peer["publicKey"]?.jsonPrimitive?.contentOrNull)
            null -> PeerResult.Failed("getPeer's answer has no status")
            else -> PeerResult.Gone("the peer is $status")
        }
    } catch (e: Exception) {
        PeerResult.Failed("getPeer's answer is not JSON")
    }

    /**
     * A 404 that network-access itself answered (`NetworkAccessExceptionMapper`: JSON with a
     * `message`), not one from a gateway or proxy on the way: only that one unenrolls the phone.
     */
    private fun isOwnNotFound(response: Response, text: String): Boolean {
        if (response.code != 404) return false
        if (response.header("Content-Type")?.startsWith("application/json") != true) return false
        return try {
            (json.parseToJsonElement(text) as? JsonObject)?.get("message") != null
        } catch (e: Exception) {
            false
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
    /** Nobody signed in, or not enrolled: nothing was called. */
    SKIPPED,

    /** The tunnel JSON is what was stored already (in any key order). */
    UNCHANGED,

    /** A new tunnel JSON was stored and the tunnel told to restart with it. */
    UPDATED,

    /** network-access says the peer is revoked or gone: the enrollment was dropped. */
    REVOKED,

    /** The call failed or was refused; the stored tunnel JSON stays, the next interval tries again. */
    FAILED,
}

/**
 * Keeps the stored tunnel JSON current, as the CLI keeps its companion's (the app's peer is
 * managed `CLIENT`): asks network-access for the peer (`getPeer`: still ACTIVE?) and its tunnel
 * (`getPeerTunnel`). A changed tunnel is stored and [onChanged] restarts the tunnel on it, while no
 * token call is under way; a revoked or unknown peer calls [onRevoked],
 * which drops the enrollment and the session. Anything else keeps the current config.
 * [signedIn] false calls nothing: both reads need the person's bearer.
 *
 * With [move] the phone goes over to the network of the nodes when it can (qits-5348). From then on the nodes
 * are asked instead, and what network-access says of the phone ends nothing by itself.
 */
class TunnelRefresher(
    private val client: PeerTunnelClient,
    private val store: EnrollmentStore,
    private val signedIn: () -> Boolean,
    private val onChanged: suspend () -> Unit,
    private val onRevoked: () -> Unit,
    private val log: (String) -> Unit = {},
    private val move: NodesMove? = null,
) {
    suspend fun refresh(): RefreshOutcome = if (move == null) round() else move.alone { round() }

    private suspend fun round(): RefreshOutcome {
        if (!signedIn()) return RefreshOutcome.SKIPPED
        val peerId = withContext(Dispatchers.IO) { store.peerId() } ?: return RefreshOutcome.SKIPPED
        if (move != null && move.onNodes()) return throughNodes(peerId, move)
        val peer = when (val peer = client.peer(peerId)) {
            is PeerResult.Active -> peer
            is PeerResult.Gone -> return gone(peerId, peer.why)
            PeerResult.Unauthorized -> return failed("getPeer refused the bearer")
            is PeerResult.Failed -> return failed(peer.reason)
        }
        val refreshed = refreshTunnel(peerId)
        val current = refreshed == RefreshOutcome.UPDATED || refreshed == RefreshOutcome.UNCHANGED
        return if (current && move != null && move.consider(peerId, peer.publicKey)) RefreshOutcome.UPDATED else refreshed
    }

    private suspend fun throughNodes(peerId: String, move: NodesMove): RefreshOutcome = when (move.refresh(peerId)) {
        NodesRefresh.UNCHANGED -> RefreshOutcome.UNCHANGED
        NodesRefresh.UPDATED -> RefreshOutcome.UPDATED
        NodesRefresh.FAILED -> RefreshOutcome.FAILED
        // Removed there. The old network may still have the phone: only when it has not either, the phone is out.
        NodesRefresh.REMOVED ->
            if (withContext(Dispatchers.IO) { store.oldTunnel() } == null || client.peer(peerId) is PeerResult.Gone) {
                revoked(peerId, "the nodes removed it")
            } else {
                move.backForGood(peerId)
                RefreshOutcome.UPDATED
            }
    }

    /** network-access has the phone no more. Whoever moved to the nodes is expected to go from there. */
    private suspend fun gone(peerId: String, why: String): RefreshOutcome =
        if (move == null || move.hasEnded(peerId)) revoked(peerId, why) else failed("$why, but the nodes do not say so")

    private suspend fun refreshTunnel(peerId: String): RefreshOutcome =
        when (val result = client.tunnel(peerId)) {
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
            PeerTunnelResult.Gone -> gone(peerId, "network-access has no peer $peerId")
            PeerTunnelResult.Unauthorized -> failed("getPeerTunnel refused the bearer")
            is PeerTunnelResult.Failed -> failed(result.reason)
        }

    /**
     * Refreshes on every change of [active] to true (the app came to the front with a session: the
     * tunnel's start, or a sign-in) and then every [interval] while it stays true. A false cancels
     * the wait. Never returns: collect it on the process scope.
     */
    suspend fun keepCurrent(active: Flow<Boolean>, interval: Duration = INTERVAL) {
        active.distinctUntilChanged().collectLatest { on ->
            while (on) {
                try {
                    if (refresh() == RefreshOutcome.REVOKED) return@collectLatest
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("enrollment: the tunnel refresh failed: ${e.javaClass.simpleName}")
                }
                delay(interval)
            }
        }
    }

    private fun revoked(peerId: String, why: String): RefreshOutcome {
        log("enrollment: peer $peerId is revoked or gone ($why); enroll again")
        onRevoked()
        return RefreshOutcome.REVOKED
    }

    private fun failed(reason: String): RefreshOutcome {
        log("enrollment: the tunnel refresh failed, keeping the current config: $reason")
        return RefreshOutcome.FAILED
    }

    companion object {
        /** How often the config is asked for while the app is in front (owner, qits-4201). */
        val INTERVAL: Duration = 15.minutes
    }
}
