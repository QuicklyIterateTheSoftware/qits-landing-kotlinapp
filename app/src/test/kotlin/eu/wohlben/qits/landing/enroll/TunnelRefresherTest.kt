package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.update.ApkStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class TunnelRefresherTest {
    @TempDir
    lateinit var dir: File

    private val server = MockWebServer()
    private lateinit var store: EnrollmentStore
    private var signedIn = true
    private var restarts = 0
    private var revocations = 0

    /** The proxied, authenticated client, as `QitsApp.authenticated`: here a fixed bearer. */
    private val client = OkHttpClient.Builder()
        .addInterceptor { it.proceed(it.request().newBuilder().header("Authorization", "Bearer access-token").build()) }
        .build()

    @BeforeEach
    fun setUp() {
        server.start()
        store = EnrollmentStore(File(dir, "enrollment.json"), FakeKeyWrapper())
        store.save(Enrollment(Fixtures.PEER_ID, "pixel-8", Fixtures.tunnel(), Fixtures.PRIVATE_KEY))
    }

    @AfterEach
    fun tearDown() = server.close()

    private fun refresher() = TunnelRefresher(
        client = PeerTunnelClient(client, server.url("/")),
        store = store,
        signedIn = { signedIn },
        onChanged = { restarts++ },
        onRevoked = { revocations++ },
    )

    private fun answer(code: Int, body: String = "", json: Boolean = true) = server.enqueue(
        MockResponse.Builder().code(code).body(body).apply { if (json) addHeader("Content-Type", "application/json") }.build(),
    )

    private fun peer(status: String = "ACTIVE") = answer(200, Fixtures.peer(status))

    @Test
    fun `signed out nothing is called`() = runTest {
        signedIn = false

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
        peer()
        answer(200, Fixtures.tunnel(publicAddress = "203.0.113.7"))

        assertEquals(RefreshOutcome.UPDATED, refresher().refresh())

        val first = server.takeRequest()
        assertEquals("/network-access/api/peers/${Fixtures.PEER_ID}", first.url.encodedPath)
        assertEquals("Bearer access-token", first.headers["Authorization"])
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
    fun `the same tunnel, in another key order, changes nothing`() = runTest {
        peer()
        answer(200, Fixtures.tunnelReordered())

        assertEquals(RefreshOutcome.UNCHANGED, refresher().refresh())
        assertEquals(0, restarts)
        assertEquals(Fixtures.tunnel(), store.load()!!.tunnelJson, "the stored bytes stay as they were")
    }

    @Test
    fun `a revoked peer drops the enrollment`() = runTest {
        peer(status = "REVOKED")

        assertEquals(RefreshOutcome.REVOKED, refresher().refresh())
        assertEquals(1, revocations)
        assertEquals(0, restarts)
        assertEquals(1, server.requestCount, "a revoked peer's tunnel is not asked for")
    }

    @Test
    fun `a peer network-access does not know drops the enrollment`() = runTest {
        answer(404, """{"message":"no peer ${Fixtures.PEER_ID}"}""")
        assertEquals(RefreshOutcome.REVOKED, refresher().refresh())

        peer()
        answer(404, """{"message":"no peer ${Fixtures.PEER_ID}"}""")
        assertEquals(RefreshOutcome.REVOKED, refresher().refresh())

        assertEquals(2, revocations)
    }

    @Test
    fun `transient failures keep the stored config and the enrollment`() = runTest {
        // A 404 that is not network-access's own (a gateway's page), a refusal, a server error,
        // another peer's tunnel, and an answer that is not a tunnel.
        answer(404, "<html>not found</html>", json = false)
        answer(401)
        answer(503, "busy", json = false)
        peer()
        answer(500)
        peer()
        answer(200, Fixtures.tunnel().replace(Fixtures.PEER_ID, "00000000-0000-4000-8000-000000000002"))
        peer()
        answer(200, "{}")

        repeat(6) { assertEquals(RefreshOutcome.FAILED, refresher().refresh()) }
        assertEquals(0, restarts)
        assertEquals(0, revocations)
        assertEquals(Fixtures.tunnel(), store.load()!!.tunnelJson)
    }

    @Test
    fun `network-access is the estate's private host`() {
        assertEquals("https://network-access.qits.wohlben.eu/", PeerTunnelClient.base("wohlben.eu").toString())
    }

    @Test
    fun `it refreshes on every start and every interval while active, and stops when not`() = runBlocking {
        val calls = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = if (request.url.encodedPath.endsWith("/tunnel")) {
                    calls.incrementAndGet()
                    Fixtures.tunnel()
                } else {
                    Fixtures.peer("ACTIVE")
                }
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        val active = MutableStateFlow(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            scope.launch { refresher().keepCurrent(active, interval = 300.milliseconds) }
            Thread.sleep(200)
            assertEquals(0, calls.get(), "nothing while the app is in the background")

            active.value = true
            Thread.sleep(150)
            assertEquals(1, calls.get(), "at once on the start")
            Thread.sleep(700)
            assertTrue(calls.get() >= 3, "then every interval: ${calls.get()}")

            active.value = false
            Thread.sleep(100)
            val stopped = calls.get()
            Thread.sleep(700)
            assertEquals(stopped, calls.get(), "nothing once in the background")

            active.value = true
            Thread.sleep(150)
            assertEquals(stopped + 1, calls.get(), "the next start refreshes at once")
            assertEquals(0, restarts)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `revoked drops the enrollment and the session and shows why`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var unenrolled = 0
        val enroller = Enroller(
            domain = Fixtures.DOMAIN,
            keys = Fixtures.KEYS,
            redeem = RedeemClient(ApkStore.directClient(OkHttpClient())),
            store = store,
            scope = scope,
            onEnrolled = {},
            onUnenrolled = { unenrolled++ },
        )
        enroller.restore()

        enroller.revoked()

        assertEquals(EnrollState.Failed(EnrollFailure.PeerRevoked), enroller.state.value)
        assertFalse(store.isEnrolled)
        assertEquals(1, unenrolled)
        scope.cancel()
    }

    @Test
    fun `an enrollment the person gives up is dropped with its session`() {
        var unenrolled = 0
        val enroller = Enroller(
            domain = Fixtures.DOMAIN,
            keys = Fixtures.KEYS,
            redeem = RedeemClient(ApkStore.directClient(OkHttpClient())),
            store = store,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            onEnrolled = {},
            onUnenrolled = { unenrolled++ },
        )
        enroller.restore()

        enroller.forget()

        assertEquals(EnrollState.NotEnrolled, enroller.state.value)
        assertFalse(store.isEnrolled)
        assertEquals(1, unenrolled)
    }
}
