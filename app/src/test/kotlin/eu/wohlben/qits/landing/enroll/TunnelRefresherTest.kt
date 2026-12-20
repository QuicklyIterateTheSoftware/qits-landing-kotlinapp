package eu.wohlben.qits.landing.enroll

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class TunnelRefresherTest {
    @TempDir
    lateinit var dir: File

    private val server = MockWebServer()
    private lateinit var store: EnrollmentStore
    private var bearer: String? = "access-token"
    private var restarts = 0

    @BeforeEach
    fun setUp() {
        server.start()
        store = EnrollmentStore(File(dir, "enrollment.json"), FakeKeyWrapper())
        store.save(Enrollment(Fixtures.PEER_ID, "pixel-8", Fixtures.tunnel(), Fixtures.PRIVATE_KEY))
    }

    @AfterEach
    fun tearDown() = server.close()

    private fun refresher() = TunnelRefresher(
        client = PeerTunnelClient(OkHttpClient(), server.url("/")),
        store = store,
        bearer = { bearer },
        onChanged = { restarts++ },
    )

    private fun answer(code: Int, body: String = "") = server.enqueue(MockResponse.Builder().code(code).body(body).build())

    @Test
    fun `without a bearer nothing is called`() = runTest {
        bearer = null

        assertEquals(RefreshOutcome.SKIPPED, refresher().refresh())
        assertEquals(0, server.requestCount)
        assertEquals(0, restarts)
    }

    @Test
    fun `without an enrollment nothing is called`() = runTest {
        store.clear()

        assertEquals(RefreshOutcome.SKIPPED, refresher().refresh())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a changed tunnel is stored and restarts the tunnel`() = runTest {
        answer(200, Fixtures.tunnel(publicAddress = "203.0.113.7"))

        assertEquals(RefreshOutcome.UPDATED, refresher().refresh())

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/network-access/api/peers/${Fixtures.PEER_ID}/tunnel", request.url.encodedPath)
        assertEquals("Bearer access-token", request.headers["Authorization"])
        assertEquals(1, restarts)
        assertEquals(
            Json.parseToJsonElement(Fixtures.tunnel(publicAddress = "203.0.113.7")),
            Json.parseToJsonElement(store.load()!!.tunnelJson),
        )
    }

    @Test
    fun `the same tunnel changes nothing`() = runTest {
        answer(200, Fixtures.tunnel())

        assertEquals(RefreshOutcome.UNCHANGED, refresher().refresh())
        assertEquals(0, restarts)
    }

    @Test
    fun `a refusal, a gone peer or another peer's tunnel keep what is stored`() = runTest {
        answer(401)
        answer(404)
        answer(200, Fixtures.tunnel().replace(Fixtures.PEER_ID, "00000000-0000-4000-8000-000000000002"))
        answer(200, "{}")

        repeat(4) { assertEquals(RefreshOutcome.FAILED, refresher().refresh()) }
        assertEquals(0, restarts)
        assertEquals(Fixtures.tunnel(), store.load()!!.tunnelJson)
    }

    @Test
    fun `network-access is the estate's private host`() {
        assertEquals("https://network-access.qits.wohlben.eu/", PeerTunnelClient.base("wohlben.eu").toString())
    }
}
