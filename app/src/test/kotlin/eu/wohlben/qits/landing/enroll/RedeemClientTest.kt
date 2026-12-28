package eu.wohlben.qits.landing.enroll

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RedeemClientTest {
    private val idp = FakeIdp()

    @AfterEach
    fun tearDown() = idp.close()

    private suspend fun redeem(code: Int, body: String, headers: Map<String, String> = emptyMap()): RedeemResult {
        idp.answer(code, body, headers)
        val link = ConnectLink.parse(idp.link(), Fixtures.DOMAIN) as LinkInput.Link
        return RedeemClient(idp.direct).redeem(link, Fixtures.PUBLIC_KEY, "pixel-8")
    }

    private fun error(code: String) = """{"code":"$code","message":"why"}"""

    @Test
    fun `a 201 enrolls with the tunnel that network-access answers for the same peer`() = runTest {
        val result = assertInstanceOf(RedeemResult.Enrolled::class.java, redeem(201, Fixtures.connected()))

        assertEquals(Fixtures.PEER_ID, result.peerId)
        // Equal, or the first refresh would restart the tunnel.
        assertEquals(Json.parseToJsonElement(Fixtures.tunnel()), Json.parseToJsonElement(result.tunnelJson))
        assertFalse(result.register)
    }

    @Test
    fun `an invitation's answer says that the person registers next`() = runTest {
        assertTrue(assertInstanceOf(RedeemResult.Enrolled::class.java, redeem(201, Fixtures.connected("register"))).register)
    }

    @Test
    fun `the request goes beside the link's page, the token only in its body`() = runTest {
        redeem(201, Fixtures.connected())

        val request = idp.server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/connect/redeem", request.target)
        assertEquals(Fixtures.KEY, request.headers["Qits-Key"])
        assertNull(request.headers["Authorization"])
        assertFalse(request.headers.toString().contains(Fixtures.TOKEN.substringAfter('~')))
        val sent = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.mapValues { it.value.jsonPrimitive.content }
        assertEquals(
            mapOf("token" to Fixtures.TOKEN, "publicKey" to Fixtures.PUBLIC_KEY, "name" to "pixel-8", "client" to "qits-app"),
            sent,
        )
    }

    @Test
    fun `a redirect is not followed, so the token goes nowhere else`() = runTest {
        assertInstanceOf(RedeemResult.Failed::class.java, redeem(307, "", mapOf("Location" to "/elsewhere")))
        assertEquals(1, idp.server.requestCount)
    }

    @Test
    fun `every refusal is told apart`() = runTest {
        assertEquals(RedeemResult.TokenRefused, redeem(403, error("token-refused")))
        // The public host's own answer, for the token's key.
        assertEquals(RedeemResult.TokenRefused, redeem(401, "no"))
        assertEquals(RedeemResult.UsedByAnother, redeem(409, error("used-by-another-device")))
        assertEquals(RedeemResult.NameTaken, redeem(409, error("name-taken")))
        assertEquals(RedeemResult.Removed, redeem(409, error("revoked")))
        assertEquals(RedeemResult.BadRequest("why"), redeem(400, error("bad-request")))
        assertEquals(RedeemResult.TryAgain(5), redeem(503, error("try-again"), mapOf("Retry-After" to "5")))
        assertEquals(RedeemResult.TryAgain(null), redeem(429, error("try-again")))
    }

    @Test
    fun `a network this version does not know is not stored as a tunnel`() = runTest {
        assertEquals(RedeemResult.UnknownNetwork, redeem(201, Fixtures.connected(network = "another")))
    }

    @Test
    fun `a connection of the nodes is a tunnel too`() = runTest {
        val answer = """{"connection":{"network":"nodes","id":"${Fixtures.PEER_ID}","address":"100.99.0.1","addressRange":"100.99.0.0/24",
            "dns":"10.231.0.1","domain":"wohlben.eu","mtu":1280,"server":{"publicKey":"AAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc=",
            "endpoint":"public.platform.nodes.wohlben.eu:27812","allowedIps":["10.231.0.0/16"]}},"next":{"step":"sign-in"}}"""

        val joined = assertInstanceOf(RedeemResult.Enrolled::class.java, redeem(201, answer))

        assertTrue(joined.nodes)
        assertEquals(Json.parseToJsonElement(Fixtures.nodesTunnel()), Json.parseToJsonElement(joined.tunnelJson))
        val refused = redeem(409, """{"code":"too-many-devices","message":"Remove one."}""")
        assertEquals(RedeemResult.BadRequest("Remove one."), refused)
    }

    @Test
    fun `an answer that is no connection fails, without the token in the reason`() = runTest {
        for (body in listOf(
            "<html/>",
            "{}",
            """{"connection":{"network":"qits-private"}}""",
            Fixtures.connected().replace(":47812", ""),
            Fixtures.connected().replace(Fixtures.PEER_ID, "nope"),
        )) {
            val failed = assertInstanceOf(RedeemResult.Failed::class.java, redeem(201, body), body)
            assertFalse(failed.reason.contains(Fixtures.KEY))
        }
        val other = assertInstanceOf(RedeemResult.Failed::class.java, redeem(500, ""))
        assertTrue(other.reason.contains("500"))
        assertFalse(other.reason.contains(Fixtures.KEY))
    }
}
