package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.auth.NotSignedInException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** What the nodes say of this phone. */
sealed interface DeviceResult {
    data object Active : DeviceResult

    /** Its row says when it was removed. Nothing else means that, above all no 404: see [NodesClient.device]. */
    data object Removed : DeviceResult

    data class Unknown(val reason: String) : DeviceResult
}

/** What [NodesClient.register] got back. */
sealed interface RegisterResult {
    data object Registered : RegisterResult

    /** `key-removed`: the phone was a device of the nodes and was removed. */
    data object Removed : RegisterResult

    /** The nodes do not take the phone. */
    data class Refused(val reason: String) : RegisterResult

    /** No answer, or none that says whether the nodes have the phone now. */
    data class Unknown(val reason: String) : RegisterResult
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

    /** Whether devices can connect. False also when the nodes know no devices, or give no answer. */
    suspend fun entranceIsOpen(): Boolean {
        val answer = call("device-entrance") ?: return false
        return answer.code == 200 && answer.body?.get("node") is JsonObject && answer.body["problem"] == JsonNull
    }

    /**
     * The phone as the nodes have it. A 404 says only that this person has no such device: somebody else may
     * have signed in on the phone since it moved, or the service may be one from before the devices.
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

    /** Adds the phone with the id it has at qits-network-access. The same phone again is no error. */
    suspend fun register(id: String, name: String, publicKey: String): RegisterResult {
        val body = buildJsonObject {
            put("id", id)
            put("name", name)
            put("publicKey", publicKey)
            put("managed", true)
        }
        val answer = call("devices", body) ?: return RegisterResult.Unknown("no answer")
        return when (answer.code) {
            200, 201 -> if (answer.text("id") == id) RegisterResult.Registered else RegisterResult.Unknown("another device was answered")
            409 -> if (answer.text("code") == "key-removed") RegisterResult.Removed else RegisterResult.Refused(answer.said)
            400, 403 -> RegisterResult.Refused(answer.said)
            else -> RegisterResult.Unknown(answer.said)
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

    private suspend fun call(path: String, body: JsonObject? = null): Answer? = withContext(Dispatchers.IO) {
        val url = base.newBuilder().addPathSegments("nodes/api/$path").build()
        val request = Request.Builder().url(url).header("Accept", "application/json")
        if (body != null) request.post(body.toString().toRequestBody(JSON))
        try {
            client.newCall(request.build()).execute().use { response ->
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
        private val JSON = "application/json".toMediaType()

        fun base(domain: String): HttpUrl = "https://nodes.$domain/".toHttpUrl()
    }
}
