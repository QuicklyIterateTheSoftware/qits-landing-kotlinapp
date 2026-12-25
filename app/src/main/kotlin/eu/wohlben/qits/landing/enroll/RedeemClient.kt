package eu.wohlben.qits.landing.enroll

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** What [RedeemClient.redeem] got back. */
sealed interface RedeemResult {
    /**
     * 201: the peer exists. [tunnelJson] is the network-access tunnel answer
     * (`{peerId, tunnelIp, edge}`), what `tunnel.Start` takes.
     */
    data class Enrolled(val peerId: String, val tunnelJson: String) : RedeemResult

    /** 403 token-refused: used, expired, revoked or unknown. */
    data object TokenRefused : RedeemResult

    /** 400: the server named what was wrong (the key or the name). */
    data class BadRequest(val detail: String) : RedeemResult

    /** 409: network-access already has a peer by that name. */
    data object NameTaken : RedeemResult

    /** 503 try-again: retry after [retryAfterSeconds], when the server said. */
    data class TryAgain(val retryAfterSeconds: Long?) : RedeemResult

    /** No answer, or one the app does not understand. */
    data class Failed(val reason: String) : RedeemResult
}

/**
 * qits-onboarding's public redeem, `POST https://public.qits.<domain>/onboarding/redeem` with
 * `{token, publicKey, name, client}`. Anonymous (no Authorization header: the token is the credential) and
 * direct: there is no tunnel before it answers, so [client] must not be the proxied one. The token
 * goes only into the body; it is never logged, nor put into a reason. The token's download key goes
 * into the header `Qits-Key`, which the public host asks for before it lets the request through
 * (qits-5197); a token from before that has no key, and the request carries no such header.
 */
class RedeemClient(private val client: OkHttpClient, private val url: HttpUrl) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun redeem(token: String, publicKey: String, name: String): RedeemResult = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("token", token)
            put("publicKey", publicKey)
            put("name", name)
            put("client", CLIENT)
        }.toString().toRequestBody(JSON)
        val request = Request.Builder().url(url).post(body).header("Accept", "application/json")
            .apply { EnrollmentToken.downloadKey(token)?.let { header(KEY_HEADER, it) } }
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val text = response.body.string()
                when (response.code) {
                    201 -> enrolled(text)
                    403 -> RedeemResult.TokenRefused
                    409 -> RedeemResult.NameTaken
                    400 -> RedeemResult.BadRequest(detailOf(text) ?: "the server refused the request")
                    503 -> RedeemResult.TryAgain(response.header("Retry-After")?.trim()?.toLongOrNull())
                    else -> RedeemResult.Failed("$url answered HTTP ${response.code}")
                }
            }
        } catch (e: IOException) {
            RedeemResult.Failed("$url: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** The 201's tunnel part; `kind`, `next` and any key the app does not know stay out. */
    private fun enrolled(text: String): RedeemResult = try {
        val answer = json.parseToJsonElement(text).jsonObject
        val tunnel = TunnelJson.of(answer)
        RedeemResult.Enrolled(peerId = TunnelJson.peerId(tunnel), tunnelJson = tunnel.toString())
    } catch (e: SerializationException) {
        RedeemResult.Failed("the redeem's answer is not a tunnel: ${e.message}")
    } catch (e: IllegalArgumentException) {
        RedeemResult.Failed("the redeem's answer is not a tunnel: ${e.message}")
    }

    private fun detailOf(text: String): String? = try {
        json.parseToJsonElement(text).jsonObject["detail"]?.jsonPrimitive?.content
    } catch (e: Exception) {
        null
    }

    companion object {
        /** What the app calls itself, so its peer is managed CLIENT: the app refreshes its own config. */
        const val CLIENT = "qits-app"

        /** The header the public host reads a download key from (qits-5197). */
        const val KEY_HEADER = "Qits-Key"
        private val JSON = "application/json".toMediaType()

        fun url(domain: String): HttpUrl = "https://public.qits.$domain/onboarding/redeem".toHttpUrl()
    }
}

/** The tunnel answer, `{peerId, tunnelIp, edge}`, as network-access and the redeem send it. */
object TunnelJson {
    private val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /** The tunnel keys of [answer]; throws [IllegalArgumentException] when one is missing. */
    fun of(answer: JsonObject): JsonObject {
        val peerId = answer["peerId"]?.jsonPrimitive?.content
        require(peerId != null && UUID.matches(peerId)) { "peerId is missing or not a UUID" }
        val tunnelIp = answer["tunnelIp"]?.jsonPrimitive?.content
        require(!tunnelIp.isNullOrBlank()) { "tunnelIp is missing" }
        val edge = answer["edge"] as? JsonObject
        require(edge != null) { "edge is missing" }
        for (key in listOf("publicKey", "publicAddress", "listenPort")) {
            require(edge[key] != null) { "edge.$key is missing" }
        }
        return JsonObject(mapOf("peerId" to answer.getValue("peerId"), "tunnelIp" to answer.getValue("tunnelIp"), "edge" to edge))
    }

    fun peerId(tunnel: JsonObject): String = tunnel.getValue("peerId").jsonPrimitive.content
}
