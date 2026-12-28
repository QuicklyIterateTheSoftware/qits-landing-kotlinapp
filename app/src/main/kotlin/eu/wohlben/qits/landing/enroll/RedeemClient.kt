package eu.wohlben.qits.landing.enroll

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** What [RedeemClient.redeem] got back. */
sealed interface RedeemResult {
    /**
     * 201: the phone is connected. [tunnelJson] is the connection as `tunnel.Start` takes it
     * (`{peerId, tunnelIp, edge}`). [register]: the token is an invitation, and the person has no
     * account yet. [nodes]: in the network of the nodes (qits-5348), not in the old one.
     */
    data class Enrolled(val peerId: String, val tunnelJson: String, val register: Boolean, val nodes: Boolean = false) : RedeemResult

    /** 201, but on a network this version of the app does not know. */
    data object UnknownNetwork : RedeemResult

    /** 403 token-refused, or the public host's 401 for the token's key: used, expired, revoked or unknown. */
    data object TokenRefused : RedeemResult

    /** 409 used-by-another-device. */
    data object UsedByAnother : RedeemResult

    /** 409 revoked: the phone joined with this token and was removed since. */
    data object Removed : RedeemResult

    /** 400: the server named what was wrong. */
    data class BadRequest(val detail: String) : RedeemResult

    /** 409 name-taken: the person has a device of that name. The token stays this phone's. */
    data object NameTaken : RedeemResult

    /** 503 or 429: retry after [retryAfterSeconds], when the server said. The token stays this phone's. */
    data class TryAgain(val retryAfterSeconds: Long?) : RedeemResult

    /** No answer, or one the app does not understand. */
    data class Failed(val reason: String) : RedeemResult
}

/**
 * The idp's join (`connectDevice`, qits-5479), at the address the person's link names, with
 * `{token, publicKey, name, client}`. Anonymous (no Authorization header: the token is the credential)
 * and direct: there is no tunnel before it answers, so [client] must not be the proxied one, and must
 * follow no redirect. The token goes only into the body; it is never logged, nor put into a reason.
 * Its download key goes into the header `Qits-Key`, which the public host asks for (qits-5197).
 */
class RedeemClient(private val client: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun redeem(link: LinkInput.Link, publicKey: String, name: String): RedeemResult = withContext(Dispatchers.IO) {
        val url = link.redeem
        val body = buildJsonObject {
            put("token", link.token)
            put("publicKey", publicKey)
            put("name", name)
            put("client", CLIENT)
        }.toString().toRequestBody(JSON)
        val request = Request.Builder().url(url).post(body)
            .header("Accept", "application/json")
            .header(KEY_HEADER, link.downloadKey)
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val text = response.body.string()
                val code = member(text, "code")
                when (response.code) {
                    201 -> enrolled(text)
                    401, 403 -> RedeemResult.TokenRefused
                    400, 413 -> RedeemResult.BadRequest(member(text, "message") ?: "the server refused the request")
                    429, 503 -> RedeemResult.TryAgain(response.header("Retry-After")?.trim()?.toLongOrNull())
                    409 -> when (code) {
                        "name-taken" -> RedeemResult.NameTaken
                        "used-by-another-device" -> RedeemResult.UsedByAnother
                        "revoked" -> RedeemResult.Removed
                        "too-many-devices" -> RedeemResult.BadRequest(member(text, "message") ?: "you have too many devices")
                        else -> RedeemResult.Failed("$url answered HTTP 409")
                    }
                    else -> RedeemResult.Failed("$url answered HTTP ${response.code}")
                }
            }
        } catch (e: IOException) {
            RedeemResult.Failed("$url: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun enrolled(text: String): RedeemResult = try {
        val answer = json.parseToJsonElement(text).jsonObject
        val connection = answer.getValue("connection").jsonObject
        val network = connection["network"]?.jsonPrimitive?.content
        if (network != NETWORK && network != NODES) {
            RedeemResult.UnknownNetwork
        } else {
            val tunnel = TunnelJson.ofConnection(connection)
            RedeemResult.Enrolled(
                peerId = TunnelJson.peerId(tunnel),
                tunnelJson = tunnel.toString(),
                register = answer["next"]?.jsonObject?.get("step")?.jsonPrimitive?.content == "register",
                nodes = network == NODES,
            )
        }
    } catch (e: SerializationException) {
        RedeemResult.Failed("the answer is no connection")
    } catch (e: IllegalArgumentException) {
        RedeemResult.Failed("the answer is no connection: ${e.message}")
    } catch (e: NoSuchElementException) {
        RedeemResult.Failed("the answer is no connection: ${e.message}")
    }

    private fun member(text: String, name: String): String? = try {
        json.parseToJsonElement(text).jsonObject[name]?.jsonPrimitive?.content
    } catch (e: Exception) {
        null
    }

    companion object {
        /** What the app calls itself, so its peer is managed CLIENT: the app refreshes its own config. */
        const val CLIENT = "qits-app"

        /** The header the public host reads a download key from (qits-5197). */
        const val KEY_HEADER = "Qits-Key"

        /** qits-network-access' network, the one [TunnelRefresher] keeps current. */
        const val NETWORK = "qits-private"

        /** The network of the nodes (qits-5348), which [NodesMove] keeps current. */
        const val NODES = "nodes"
        private val JSON = "application/json".toMediaType()
    }
}

/** An IPv4 network, `10.231.0.0/16`. */
private class Ipv4Network(private val address: Long, val bits: Int) {
    operator fun contains(other: Ipv4Network): Boolean =
        other.bits >= bits && (other.address shr (32 - bits)) == (address shr (32 - bits))

    companion object {
        private val FORM = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})/(\\d{1,2})$")

        fun parse(text: String): Ipv4Network? {
            val numbers = FORM.matchEntire(text)?.groupValues?.drop(1)?.map(String::toInt) ?: return null
            if (numbers.take(4).any { it > 255 } || numbers[4] > 32) return null
            return Ipv4Network(numbers.take(4).fold(0L) { all, part -> all * 256 + part }, numbers[4])
        }
    }
}

/** The tunnel as the core takes it, `{peerId, tunnelIp, edge}`: network-access's own form. */
object TunnelJson {
    private val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /**
     * The idp's `connection`, which names no service's form, as the tunnel. It has to be what
     * network-access answers for the same peer, or the first refresh would restart the tunnel.
     */
    fun ofConnection(connection: JsonObject): JsonObject {
        val server = requireNotNull(connection["server"]) { "server is missing" }.jsonObject
        return build(connection, text(connection, "id"), text(server, "publicKey"), text(server, "endpoint"), server["allowedIps"])
    }

    /** The answer of the nodes to `getDeviceConnection`, as the tunnel (qits-5348). */
    fun ofNodes(connection: JsonObject): JsonObject = build(
        connection, text(connection, "device"), text(connection, "publicKey"), text(connection, "endpoint"), connection["allowedIps"],
    )

    private fun text(from: JsonObject, name: String): String =
        requireNotNull(from[name]?.jsonPrimitive?.contentOrNull) { "$name is missing" }

    private fun build(connection: JsonObject, id: String, publicKey: String, endpoint: String, allowedIps: JsonElement?): JsonObject {
        val port = requireNotNull(endpoint.substringAfterLast(':', "").toIntOrNull()) { "server.endpoint has no port" }
        val dns = text(connection, "dns")
        return of(
            buildJsonObject {
                put("peerId", id)
                put("tunnelIp", text(connection, "address"))
                putJsonObject("edge") {
                    put("publicKey", publicKey)
                    put("publicAddress", endpoint.substringBeforeLast(':').removeSurrounding("[", "]"))
                    put("listenPort", port)
                    put("dnsAddress", dns)
                    put("tunnelCidr", text(connection, "addressRange"))
                    put("mtu", requireNotNull(connection["mtu"]) { "mtu is missing" }.jsonPrimitive.int)
                    put("domain", text(connection, "domain"))
                    // The server's own address is in allowedIps too; the core adds it itself.
                    put("routedCidrs", JsonArray(allowedIps?.jsonArray.orEmpty().filter { it.jsonPrimitive.content != "$dns/32" }))
                }
            },
        )
    }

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

    /** The addresses of the devices (qits-5348, design 3.1). */
    private val DEVICES = Ipv4Network.parse("100.99.0.0/16")!!

    /** Where a shared network of the platform can be: a new one must not need a new app. */
    private val PRIVATE = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10").map { Ipv4Network.parse(it)!! }
    private const val WIDEST = 16
    private const val MOST_ROUTES = 16

    /**
     * Whether a tunnel through the nodes stays within the platform at [domain]: its server is
     * `public.<node>.nodes.<domain>` or the domain itself, and it takes over the names of that domain and a
     * few private networks only. A config cannot be corrected from outside, so a wrong one must not get in.
     */
    fun isOfNodes(tunnel: JsonObject, domain: String): Boolean {
        val edge = tunnel.getValue("edge").jsonObject
        fun text(name: String) = (edge[name] as? JsonPrimitive)?.contentOrNull.orEmpty().lowercase()
        val own = domain.lowercase()
        val node = text("publicAddress").removeSuffix(".nodes.$own").removePrefix("public.")
        val server = text("publicAddress") == own || (NODE.matches(node) && text("publicAddress") == "public.$node.nodes.$own")
        val routes = routes(edge).map(Ipv4Network::parse)
        return server && text("domain") == own && Ipv4Network.parse(text("tunnelCidr"))?.let { it in DEVICES } == true &&
            routes.size <= MOST_ROUTES && routes.all { route -> route != null && route.bits >= WIDEST && PRIVATE.any { route in it } }
    }

    /**
     * [tunnel] without the routes that cover a network of [wifi], where the phone is now (`192.168.1.23/24`), or null
     * when its DNS server cannot be reached without them. Elsewhere the next refresh brings them back.
     */
    fun besideWifi(tunnel: JsonObject, wifi: List<String>, log: (String) -> Unit = {}): JsonObject? {
        val edge = tunnel.getValue("edge").jsonObject
        val here = wifi.mapNotNull(Ipv4Network::parse)
        val (covering, kept) = routes(edge).partition { route -> Ipv4Network.parse(route)?.let { net -> here.any { it in net } } == true }
        if (covering.isEmpty()) return tunnel
        log("nodes: not taken, as this Wi-Fi uses the same addresses: ${covering.joinToString()}")
        val dns = Ipv4Network.parse("${(edge["dnsAddress"] as? JsonPrimitive)?.contentOrNull}/32") ?: return null
        val tunnelCidr = (edge["tunnelCidr"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if ((kept + tunnelCidr).none { route -> Ipv4Network.parse(route)?.let { dns in it } == true }) return null
        return JsonObject(tunnel + ("edge" to JsonObject(edge + ("routedCidrs" to JsonArray(kept.map(::JsonPrimitive))))))
    }

    private fun routes(edge: JsonObject): List<String> =
        (edge["routedCidrs"] as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }

    private val NODE = Regex("^[a-z0-9-]+(\\.[a-z0-9-]+)*$")

    fun peerId(tunnel: JsonObject): String = tunnel.getValue("peerId").jsonPrimitive.content
}
