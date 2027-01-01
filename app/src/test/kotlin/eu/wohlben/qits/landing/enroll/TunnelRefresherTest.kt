package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.ConnectProxy
import eu.wohlben.qits.landing.FakeEstate
import eu.wohlben.qits.landing.auth.AuthSession
import eu.wohlben.qits.landing.auth.BearerInterceptor
import eu.wohlben.qits.landing.auth.SessionState
import eu.wohlben.qits.landing.auth.SessionStore
import eu.wohlben.qits.landing.auth.TokenClient
import eu.wohlben.qits.landing.tunnel.CallsUnderWay
import eu.wohlben.qits.landing.tunnel.EdgeWatch
import eu.wohlben.qits.landing.tunnel.HttpsWayTrial
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.tunnel.TunnelHttp
import eu.wohlben.qits.landing.tunnel.TunnelWays
import eu.wohlben.qits.integrations.android.update.ApkStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class TunnelRefresherTest {
    @TempDir
    lateinit var dir: File

    private lateinit var estate: FakeEstate
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var now = 1_800_000_000_000
    private var revocations = 0
    private var wifi = emptyList<String>()
    private val logged = CopyOnWriteArrayList<String>()
    private val wrapper = FakeKeyWrapper()
    private lateinit var phone: Phone

    private inner class Phone {
        val store = EnrollmentStore(File(dir, "enrollment.json"), wrapper, log = { logged += it })
        val tunnel: TunnelController = TunnelController(estate.core, store, scope, beforeStop = { session.awaitAnswer() })
        val edge = EdgeWatch(tunnel)
        private val calls = CallsUnderWay()
        val http = TunnelHttp.client(tunnel, estate.trusting()).newBuilder().addInterceptor(edge).eventListener(calls).build()
        val session: AuthSession = AuthSession(
            TokenClient(http, "https://idp.qits.${FakeEstate.DOMAIN}/idp/token".toHttpUrl()),
            SessionStore(File(dir, "session.json"), wrapper),
        ).apply { restore() }
        private val authenticated = http.newBuilder().addInterceptor(BearerInterceptor(session)).build()
        val trial = HttpsWayTrial(estate.core, estate.trusting(), tunnel, HttpsWayTrial.urls(FakeEstate.DOMAIN), limit = 700.milliseconds)
        val ways = TunnelWays(tunnel, session, edge, calls, patience = 200.milliseconds)
        val refresher = TunnelRefresher(
            nodes = NodesClient(authenticated, NodesClient.base(FakeEstate.DOMAIN), FakeEstate.DOMAIN, wifi = { wifi }),
            store = store,
            trial = trial,
            ways = ways,
            signedIn = { session.isSignedIn },
            onRevoked = { revocations++ },
            clock = { now },
            log = { logged += it },
        )

        fun refresh(): RefreshOutcome = runBlocking { refresher.refresh() }
    }

    @BeforeEach
    fun setUp() {
        estate = FakeEstate(dir)
        EnrollmentStore(File(dir, "enrollment.json"), wrapper)
            .save(Enrollment(Fixtures.PEER_ID, "pixel-8", Fixtures.nodesTunnel(domain = FakeEstate.DOMAIN), Fixtures.PRIVATE_KEY))
        SessionStore(File(dir, "session.json"), wrapper).save("refresh-1")
        phone = started()
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        estate.close()
    }

    private fun started() = Phone().also {
        it.tunnel.onStart(nobody)
        assertEquals(true, it.tunnel.awaitProxyPortBlocking() != null)
    }

    private fun assertStays() {
        assertEquals(0, revocations)
        assertTrue(phone.store.isEnrolled)
        assertEquals(SessionState.SignedIn, phone.session.state.value)
    }

    @Test
    fun `signed out nothing is called`() {
        phone.session.signOut()
        estate.calls.clear()

        assertEquals(RefreshOutcome.SKIPPED, phone.refresh())
        assertEquals(0, estate.calls.size)
    }

    @Test
    fun `without an enrollment nothing is called`() {
        phone.store.clear()
        estate.calls.clear()

        assertEquals(RefreshOutcome.SKIPPED, phone.refresh())
        assertEquals(0, estate.calls.size)
    }

    @Test
    fun `the same tunnel, in another key order, changes nothing`() {
        phone.store.save(Enrollment(Fixtures.PEER_ID, "pixel-8", Fixtures.nodesTunnelReordered(domain = FakeEstate.DOMAIN), Fixtures.PRIVATE_KEY))
        val starts = estate.core.starts.get()

        assertEquals(RefreshOutcome.UNCHANGED, phone.refresh())
        assertEquals(starts, estate.core.starts.get())
        assertEquals(Fixtures.nodesTunnelReordered(domain = FakeEstate.DOMAIN), phone.store.load()!!.tunnelJson)
    }

    @Test
    fun `a removed device drops the enrollment`() {
        estate.deviceRemoved = true

        assertEquals(RefreshOutcome.REVOKED, phone.refresh())
        assertEquals(1, revocations)
        assertEquals(0, estate.count("GET ${FakeEstate.DEVICE}/connection"))
    }

    @Test
    fun `no answer of the nodes but a removal ends anything`() {
        for (answer in listOf(
            404 to """{"code":"unknown-device"}""",
            500 to "",
            403 to "{}",
            200 to "{}",
            200 to Fixtures.device().replace(Fixtures.PEER_ID, "other"),
        )) {
            estate.overrides["GET ${FakeEstate.DEVICE}"] = answer
            assertEquals(RefreshOutcome.FAILED, phone.refresh(), "$answer")
        }
        assertStays()
    }

    @Test
    fun `a changed tunnel of the nodes is taken once it has worked`() {
        estate.overrides["GET ${FakeEstate.DEVICE}/connection"] = 200 to Fixtures.nodesConnection("other", FakeEstate.DOMAIN)
        val portOf = estate.core.portOf
        val dead = ConnectProxy(1).apply { silent = true }
        estate.core.portOf = { if ("public.other" in it) dead.port else portOf(it) }

        assertEquals(RefreshOutcome.FAILED, phone.refresh())
        assertFalse("public.other" in phone.store.current()!!.tunnelJson)

        // Not again at each round while the pause lasts; the tunnel in use stays up.
        val starts = estate.core.starts.get()
        now += 23.hours.inWholeMilliseconds
        repeat(3) { assertEquals(RefreshOutcome.UNCHANGED, phone.refresh()) }
        assertEquals(starts, estate.core.starts.get())

        // Another changed config is tried at once.
        estate.overrides["GET ${FakeEstate.DEVICE}/connection"] = 200 to Fixtures.nodesConnection("third", FakeEstate.DOMAIN)
        assertEquals(RefreshOutcome.UPDATED, phone.refresh())
        assertTrue("public.third" in phone.store.current()!!.tunnelJson)

        // After 24 hours, the previously refused config is tried again and succeeds.
        estate.overrides["GET ${FakeEstate.DEVICE}/connection"] = 200 to Fixtures.nodesConnection("other", FakeEstate.DOMAIN)
        assertEquals(RefreshOutcome.FAILED, phone.refresh())
        estate.core.portOf = portOf
        now += 24.hours.inWholeMilliseconds
        assertEquals(RefreshOutcome.UPDATED, phone.refresh())
        assertTrue("public.other" in phone.store.current()!!.tunnelJson)
        dead.close()
    }

    @Test
    fun `a trial that fails with the current config silent too is no fault of the new one`() {
        estate.overrides["GET ${FakeEstate.DEVICE}/connection"] = 200 to Fixtures.nodesConnection("other", FakeEstate.DOMAIN)
        val portOf = estate.core.portOf
        estate.core.portOf = {
            portOf(it).also {
                estate.proxy.silent = true
                estate.proxy.hangUp()
            }
        }
        assertEquals(RefreshOutcome.FAILED, phone.refresh())

        estate.core.portOf = portOf
        estate.proxy.silent = false
        assertEquals(RefreshOutcome.UPDATED, phone.refresh())
    }

    @Test
    fun `a changed config is tried with the tunnel in use down, and no token is sent before one is up again`() {
        phone.session.accessToken()
        estate.overrides["GET ${FakeEstate.DEVICE}/connection"] = 200 to Fixtures.nodesConnection("other", FakeEstate.DOMAIN)
        val portOf = estate.core.portOf
        val dead = ConnectProxy(1).apply { silent = true }
        val besides = CopyOnWriteArrayList<Int>()
        val early = CopyOnWriteArrayList<Int>()
        for (works in listOf(false, true)) {
            now += 24.hours.inWholeMilliseconds
            var renewal: Thread? = null
            val before = estate.count("POST /idp/token")
            estate.core.portOf = { json ->
                if ("public.other" in json && renewal == null) {
                    // One server, one key: it would answer only the tunnel that called last.
                    besides += estate.core.tunnels.count { it.isRunning }
                    renewal = kotlin.concurrent.thread { phone.session.renewAfterRejection("access-1") }
                    Thread.sleep(200)
                }
                early += estate.count("POST /idp/token") - before
                if ("public.other" in json && !works) dead.port else portOf(json)
            }

            assertEquals(if (works) RefreshOutcome.UPDATED else RefreshOutcome.FAILED, phone.refresh())
            renewal!!.join()

            assertEquals(1, estate.count("POST /idp/token") - before)
            assertEquals(works, "public.other" in phone.store.current()!!.tunnelJson)
            assertEquals(1, estate.core.tunnels.count { it.isRunning })
        }
        assertEquals(listOf(0, 0), besides)
        assertEquals(setOf(0), early.toSet())
        assertStays()
        dead.close()
    }

    @Test
    fun `leaving the app ends the trial of a changed config`() {
        estate.overrides["GET ${FakeEstate.DEVICE}/connection"] = 200 to Fixtures.nodesConnection("other", FakeEstate.DOMAIN)
        val portOf = estate.core.portOf
        estate.core.portOf = { json -> portOf(json).also { if ("public.other" in json) phone.tunnel.onStop(nobody) } }

        assertEquals(RefreshOutcome.FAILED, phone.refresh())

        assertFalse("public.other" in phone.store.current()!!.tunnelJson)
        assertEquals(0, estate.core.tunnels.count { it.isRunning })
    }

    @Test
    fun `a config that leads out of the platform is not tried`() {
        val good = Fixtures.nodesConnection(domain = FakeEstate.DOMAIN)
        val starts = estate.core.starts.get()
        for ((right, wrong) in listOf(
            "public.platform.nodes.example.test:27812" to "evil.example.org:53",
            "10.231.0.0/16" to "8.0.0.0/8",
        )) {
            estate.overrides["GET ${FakeEstate.DEVICE}/connection"] = 200 to good.replace(right, wrong)
            assertEquals(RefreshOutcome.FAILED, phone.refresh())
        }
        assertEquals(starts, estate.core.starts.get())
    }

    @Test
    fun `in a Wi-Fi with the addresses of a route the phone does without it, and has it again elsewhere`() {
        estate.overrides["GET ${FakeEstate.DEVICE}/connection"] =
            200 to Fixtures.nodesConnection(domain = FakeEstate.DOMAIN).replace("\"10.231.0.0/16\"", "\"10.231.0.0/16\",\"192.168.0.0/16\"")
        wifi = listOf("192.168.1.23/24")
        assertEquals(RefreshOutcome.UNCHANGED, phone.refresh())

        wifi = emptyList()
        assertEquals(RefreshOutcome.UPDATED, phone.refresh())
        assertTrue("192.168.0.0/16" in phone.store.current()!!.tunnelJson)

        wifi = listOf("192.168.1.23/24")
        assertEquals(RefreshOutcome.UPDATED, phone.refresh())
        assertFalse("192.168.0.0/16" in phone.store.current()!!.tunnelJson)

        // Behind this one is the DNS server: the config in use stays, and is not even interrupted.
        wifi = listOf("10.231.5.9/24")
        val starts = estate.core.starts.get()
        assertEquals(RefreshOutcome.FAILED, phone.refresh())
        assertEquals(starts, estate.core.starts.get())
    }

    @Test
    fun `nodes is the estate's private host`() {
        assertEquals("https://nodes.wohlben.eu/", NodesClient.base("wohlben.eu").toString())
    }

    @Test
    fun `it refreshes on every start and every interval while active, and stops when not`() = runBlocking {
        val active = MutableStateFlow(false)
        val waited = Channel<Duration>(Channel.UNLIMITED)
        val tick = Channel<Unit>(Channel.RENDEZVOUS)
        val cancelled = Channel<Unit>(Channel.UNLIMITED)
        val loopScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            loopScope.launch {
                phone.refresher.keepCurrent(active, interval = TunnelRefresher.INTERVAL) { duration ->
                    waited.trySend(duration)
                    try {
                        tick.receive()
                    } catch (e: CancellationException) {
                        cancelled.trySend(Unit)
                        throw e
                    }
                }
            }
            withTimeout(10.seconds) { active.subscriptionCount.first { it > 0 } }
            assertEquals(0, estate.count("GET ${FakeEstate.DEVICE}"), "nothing while the app is in the background")
            assertNull(waited.tryReceive().getOrNull(), "no wait scheduled while inactive")

            active.value = true
            assertEquals(TunnelRefresher.INTERVAL, withTimeout(10.seconds) { waited.receive() }, "at once on the start")
            assertEquals(1, estate.count("GET ${FakeEstate.DEVICE}"), "at once on the start")

            repeat(2) { round ->
                withTimeout(10.seconds) { tick.send(Unit) }
                assertEquals(TunnelRefresher.INTERVAL, withTimeout(10.seconds) { waited.receive() }, "then every interval")
                assertEquals(round + 2, estate.count("GET ${FakeEstate.DEVICE}"), "then every interval")
            }

            active.value = false
            withTimeout(10.seconds) { cancelled.receive() }
            assertEquals(3, estate.count("GET ${FakeEstate.DEVICE}"), "nothing once in the background")
            assertNull(waited.tryReceive().getOrNull(), "no further wait once inactive")

            active.value = true
            assertEquals(TunnelRefresher.INTERVAL, withTimeout(10.seconds) { waited.receive() }, "the next start refreshes at once")
            assertEquals(4, estate.count("GET ${FakeEstate.DEVICE}"), "the next start refreshes at once")
        } finally {
            loopScope.cancel()
        }
    }

    @Test
    fun `revoked drops the enrollment and the session and shows why`() {
        val enrollerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var unenrolled = 0
        val enroller = Enroller(
            domain = Fixtures.DOMAIN,
            keys = Fixtures.KEYS,
            redeem = RedeemClient(ApkStore.directClient(OkHttpClient())),
            store = phone.store,
            scope = enrollerScope,
            onEnrolled = {},
            onUnenrolled = { unenrolled++ },
        )
        enroller.restore()

        enroller.revoked()

        assertEquals(EnrollState.Failed(EnrollFailure.PeerRevoked), enroller.state.value)
        assertFalse(phone.store.isEnrolled)
        assertEquals(1, unenrolled)
        enrollerScope.cancel()
    }

    @Test
    fun `an enrollment the person gives up is dropped with its session`() {
        val enrollerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var unenrolled = 0
        val enroller = Enroller(
            domain = Fixtures.DOMAIN,
            keys = Fixtures.KEYS,
            redeem = RedeemClient(ApkStore.directClient(OkHttpClient())),
            store = phone.store,
            scope = enrollerScope,
            onEnrolled = {},
            onUnenrolled = { unenrolled++ },
        )
        enroller.restore()

        enroller.forget()

        assertEquals(EnrollState.NotEnrolled, enroller.state.value)
        assertFalse(phone.store.isEnrolled)
        assertEquals(1, unenrolled)
        enrollerScope.cancel()
    }

    @Test
    fun `neither the key nor a token is in the log`() {
        assertEquals(RefreshOutcome.UNCHANGED, phone.refresh())
        assertNull(logged.find { Fixtures.PRIVATE_KEY in it || "access-1" in it || "refresh-" in it })
    }

    private val nobody = object : androidx.lifecycle.LifecycleOwner {
        override val lifecycle get() = error("unused")
    }
}
