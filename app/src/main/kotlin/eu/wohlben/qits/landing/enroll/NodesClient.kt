package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.auth.NotSignedInException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/** What the nodes say of this phone. */
sealed interface DeviceResult {
    data object Active : DeviceResult

    /** Its row says when it was removed. Nothing else means that, above all no 404: see [NodesClient.device]. */
    data object Removed : DeviceResult

    data class Unknown(val reason: String) : DeviceResult
}

/**
 * The devices of the nodes (qits-5348) at `https://nodes.<domain>`, asked as the signed-in person through the
 * tunnel in use: [client] is `QitsApp.authenticated`. [domain] is the app's own.
 */
class NodesClient(
    private val client: OkHttpClient,
    private val base: HttpUrl,
    private val domain: String,
    private val log: (String) -> Unit = {},
    /** The networks of the Wi-Fi the phone is in, as `192.168.1.23/24`. */
    private val wifi: () -> List<String> = { emptyList() },
) {
    private class Answer(val code: Int, val body: JsonObject?) {
        fun text(name: String): String? = body?.get(name)?.let { it as? JsonPrimitive }?.contentOrNull
        val said: String get() = "HTTP $code ${text("code").orEmpty()}".trim()
    }

    /**
     * The phone as the nodes have it. A 404 says only that this person has no such device: somebody else may
     * have signed in on the phone.
     */
    suspend fun device(id: String): DeviceResult {
        val answer = call("devices/$id") ?: return DeviceResult.Unknown("no answer")
        if (answer.code != 200 || answer.text("id") != id) return DeviceResult.Unknown(answer.said)
        return when {
            answer.body?.get("removedAt") == JsonNull -> DeviceResult.Active
            answer.text("removedAt") != null -> DeviceResult.Removed
            else -> DeviceResult.Unknown("the answer does not say whether it was removed")
        }
    }

    /** The tunnel of the phone, as the core takes it, or null: the entrance is off, or the answer is none of this platform. */
    suspend fun tunnel(id: String): String? {
        val answer = call("devices/$id/connection") ?: return null
        if (answer.code != 200 || answer.body == null) return null
        return try {
            val tunnel = TunnelJson.ofNodes(answer.body)
            if (!TunnelJson.isOfNodes(tunnel, domain)) {
                log("nodes: their config leads out of the platform; it is not taken")
                return null
            }
            tunnel.takeIf { TunnelJson.peerId(it) == id }?.let { TunnelJson.besideWifi(it, wifi(), log) }?.toString()
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private suspend fun call(path: String): Answer? = withContext(Dispatchers.IO) {
        val url = base.newBuilder().addPathSegments("nodes/api/$path").build()
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        try {
            client.newCall(request).execute().use { response ->
                val text = response.body.string()
                Answer(response.code, runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull())
            }
        } catch (e: NotSignedInException) {
            null
        } catch (e: IOException) {
            null
        }
    }

    companion object {
        fun base(domain: String): HttpUrl = "https://nodes.$domain/".toHttpUrl()
    }
}
