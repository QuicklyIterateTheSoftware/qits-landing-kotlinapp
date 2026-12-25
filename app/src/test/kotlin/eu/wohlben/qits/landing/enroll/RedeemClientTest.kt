package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.update.ApkStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class RedeemClientTest {
    private val server = MockWebServer()

    @BeforeEach
    fun setUp() = server.start()

    @AfterEach
    fun tearDown() = server.close()

    private suspend fun redeem(
        code: Int,
        body: String,
        headers: Map<String, String> = emptyMap(),
        token: String = Fixtures.TOKEN,
    ): RedeemResult {
        server.enqueue(
            MockResponse.Builder().code(code).body(body).apply { headers.forEach { (k, v) -> addHeader(k, v) } }.build(),
        )
        return RedeemClient(ApkStore.directClient(OkHttpClient()), server.url("/onboarding/redeem"))
            .redeem(token, Fixtures.PUBLIC_KEY, "pixel-8")
    }

    @Test
    fun `a 201 enrolls with the tunnel part of the answer`() = runTest {
        val result = assertInstanceOf(RedeemResult.Enrolled::class.java, redeem(201, Fixtures.REDEEMED))

        assertEquals(Fixtures.PEER_ID, result.peerId)
        val tunnel = Json.parseToJsonElement(result.tunnelJson).jsonObject
        assertEquals(setOf("peerId", "tunnelIp", "edge"), tunnel.keys)
        assertEquals(Json.parseToJsonElement(Fixtures.EDGE), tunnel["edge"])
    }

    @Test
    fun `the request is the token, the public key and the name, with no Authorization`() = runTest {
        redeem(201, Fixtures.REDEEMED)

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/onboarding/redeem", request.url.encodedPath)
        assertNull(request.headers["Authorization"])
        assertTrue(request.headers["Content-Type"]!!.startsWith("application/json"))
        val sent = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
        assertEquals(setOf("token", "publicKey", "name", "client"), sent.keys)
        assertEquals(Fixtures.TOKEN, sent["token"]!!.jsonPrimitive.content)
        assertEquals(Fixtures.PUBLIC_KEY, sent["publicKey"]!!.jsonPrimitive.content)
        assertEquals("pixel-8", sent["name"]!!.jsonPrimitive.content)
        assertEquals("qits-app", sent["client"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a token with a download key sends it as Qits-Key, and the whole token in the body`() = runTest {
        redeem(201, Fixtures.REDEEMED, token = Fixtures.KEYED_TOKEN)

        val request = server.takeRequest()
        assertEquals(Fixtures.KEY, request.headers["Qits-Key"])
        assertNull(request.headers["Authorization"])
        assertNull(request.url.queryParameter("k"))
        val sent = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
        assertEquals(Fixtures.KEYED_TOKEN, sent["token"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a token from before download keys sends no Qits-Key`() = runTest {
        redeem(201, Fixtures.REDEEMED)

        assertNull(server.takeRequest().headers["Qits-Key"])
    }

    @Test
    fun `a 403 is a refused token`() = runTest {
        assertEquals(RedeemResult.TokenRefused, redeem(403, """{"error":"token-refused"}"""))
    }

    @Test
    fun `a 409 is a taken name`() = runTest {
        assertEquals(RedeemResult.NameTaken, redeem(409, """{"error":"name-taken"}"""))
    }

    @Test
    fun `a 503 says when to try again`() = runTest {
        assertEquals(RedeemResult.TryAgain(5), redeem(503, """{"error":"try-again"}""", mapOf("Retry-After" to "5")))
        assertEquals(RedeemResult.TryAgain(null), redeem(503, """{"error":"try-again"}"""))
    }

    @Test
    fun `a 400 carries the server's detail`() = runTest {
        val detail = "name must be a DNS label: lower-case letters, digits and inner dashes, at most 63"
        assertEquals(RedeemResult.BadRequest(detail), redeem(400, """{"error":"bad-request","detail":"$detail"}"""))
    }

    @Test
    fun `an answer that is no tunnel fails, without the token in the reason`() = runTest {
        for (body in listOf("<html/>", """{"kind":"DEVICE"}""", """{"peerId":"nope","tunnelIp":"x","edge":{}}""")) {
            val failed = assertInstanceOf(RedeemResult.Failed::class.java, redeem(201, body))
            assertFalse(failed.reason.contains(Fixtures.TOKEN))
        }
        val other = assertInstanceOf(RedeemResult.Failed::class.java, redeem(500, ""))
        assertTrue(other.reason.contains("500"))
    }

    @Test
    fun `the redeem is the estate's public host`() {
        assertEquals("https://public.qits.wohlben.eu/onboarding/redeem", RedeemClient.url("wohlben.eu").toString())
    }
}
