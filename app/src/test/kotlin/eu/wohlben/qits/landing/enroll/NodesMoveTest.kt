package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.ConnectProxy
import eu.wohlben.qits.landing.FakeEstate
import eu.wohlben.qits.landing.auth.AuthSession
import eu.wohlben.qits.landing.auth.BearerInterceptor
import eu.wohlben.qits.landing.auth.SessionState
import eu.wohlben.qits.landing.auth.SessionStore
import eu.wohlben.qits.landing.auth.TokenClient
import eu.wohlben.qits.landing.tunnel.EdgeWatch
import eu.wohlben.qits.landing.tunnel.HttpsWayTrial
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.tunnel.TunnelHttp
import eu.wohlben.qits.landing.tunnel.TunnelWays
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import kotlin.time.Duration.Companion.minutes

/**
 * A phone between the two networks (qits-5348), over the app's own parts as `QitsApp` joins them. The estate is
 * [FakeEstate], with a proxy for each way. In every test the phone must stay enrolled and signed in, unless both
 * networks say that it is out.
 */
class NodesMoveTest {
    @TempDir
    lateinit var dir: File

    private lateinit var estate: FakeEstate
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var now = 1_800_000_000_000
    private var revocations = 0
    private val logged = CopyOnWriteArrayList<String>()
    private lateinit var phone: Phone

    /** The phone's parts over its files: a new one is the app started anew. */
    private inner class Phone {
        val store = EnrollmentStore(File(dir, "enrollment.json"), wrapper) { logged += it }
        val tunnel = TunnelController(estate.core, store, scope)
        val edge = EdgeWatch(tunnel)
        val http = TunnelHttp.client(tunnel, estate.trusting()).newBuilder().addInterceptor(edge).build()
        val session = AuthSession(
            TokenClient(http, "https://idp.qits.${FakeEstate.DOMAIN}/idp/token".toHttpUrl()),
            SessionStore(File(dir, "session.json"), wrapper),
        ).apply { restore() }
        private val authenticated = http.newBuilder().addInterceptor(BearerInterceptor(session)).build()
        val trial = HttpsWayTrial(estate.core, estate.trusting(), tunnel, HttpsWayTrial.urls(FakeEstate.DOMAIN), limit = 700.milliseconds)
        val move = NodesMove(
            NodesClient(authenticated, NodesClient.base(FakeEstate.DOMAIN)), store, trial,
            TunnelWays(tunnel, session, edge, http, patience = 200.milliseconds), { now }, { logged += it },
        )
        val refresher = TunnelRefresher(
            PeerTunnelClient(authenticated, PeerTunnelClient.base(FakeEstate.DOMAIN)), store, { session.isSignedIn },
            onChanged = tunnel::credentialsChanged, onRevoked = { revocations++ }, move = move,
        )

        fun refresh(): RefreshOutcome = runBlocking { refresher.refresh() }
        fun look(): Duration = runBlocking { move.look() }
        val onNodes: Boolean get() = "\"100.99." in store.current()!!.tunnelJson

        /** The tunnel that runs, by its proxy. */
        val proxyPort: Int? get() = tunnel.proxyPort
    }

    private val wrapper = FakeKeyWrapper()

    @BeforeEach
    fun setUp() {
        estate = FakeEstate(dir)
        EnrollmentStore(File(dir, "enrollment.json"), wrapper)
            .save(Enrollment(Fixtures.PEER_ID, "pixel-8", Fixtures.tunnel(), Fixtures.PRIVATE_KEY))
        SessionStore(File(dir, "session.json"), wrapper).save("refresh-1")
        phone = started()
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        estate.close()
    }

    private fun started() = Phone().also {
        it.tunnel.onStart(object : androidx.lifecycle.LifecycleOwner {
            override val lifecycle get() = error("unused")
        })
        assertEquals(true, it.tunnel.awaitProxyPortBlocking() != null)
    }

    private fun moved() {
        estate.entrance = true
        assertEquals(RefreshOutcome.UPDATED, phone.refresh())
        assertTrue(phone.onNodes)
    }

    private fun silence(way: ConnectProxy) {
        way.silent = true
        way.hangUp()
    }

    private fun assertStays() {
        assertEquals(0, revocations)
        assertTrue(phone.store.isEnrolled)
        assertEquals(SessionState.SignedIn, phone.session.state.value)
    }

    private fun nodesCalls() = estate.calls.filter { it.host == "nodes.${FakeEstate.DOMAIN}" }

    @Test
    fun `while the nodes know no devices or let none in, everything is as before`() {
        for (entrance in listOf(null, false)) {
            estate.entrance = entrance
            assertEquals(RefreshOutcome.UNCHANGED, phone.refresh())
            assertEquals(1.minutes, phone.look())
        }

        assertEquals(listOf("GET /nodes/api/device-entrance", "GET /nodes/api/device-entrance"), nodesCalls().map { "${it.method} ${it.path}" })
        assertFalse(File(dir, "nodes.json").exists())
        assertEquals(1, estate.core.starts.get())
        assertStays()
    }

    @Test
    fun `an open entrance moves the phone with its id, name and key, and nobody signs in again`() {
        moved()

        val registered = estate.calls.single { it.method == "POST" && it.path == "/nodes/api/devices" }
        assertEquals(
            Json.parseToJsonElement("""{"id":"${Fixtures.PEER_ID}","name":"pixel-8","publicKey":"${Fixtures.PUBLIC_KEY}","managed":true}"""),
            Json.parseToJsonElement(registered.body),
        )
        assertEquals("Bearer access-1", registered.bearer)
        assertEquals(estate.nodesWay.port, phone.proxyPort)
        assertEquals(Fixtures.tunnel(), phone.store.oldTunnel(), "the old way is kept")
        // The trial has no bearer: a token that is lost in a dead tunnel ends the sign-in.
        val trial = estate.calls.filter { it.path == "/idp/jwks" || it.path == "/nodes/api/device-entrance" && it.bearer == null }
        assertEquals(2, trial.size)
        assertTrue(trial.all { it.bearer == null })
        assertStays()

        // From now on the nodes are asked, and network-access no more.
        estate.calls.clear()
        assertEquals(RefreshOutcome.UNCHANGED, phone.refresh())
        assertEquals(setOf("nodes.${FakeEstate.DOMAIN}"), estate.calls.map { it.host }.toSet())
        // So it is after the app was started anew.
        phone = started()
        assertEquals(estate.nodesWay.port, phone.proxyPort)
    }

    @Test
    fun `the old entry may be revoked after the move`() {
        moved()
        estate.peerStatus = "REVOKED"
        silence(estate.proxy)

        assertEquals(RefreshOutcome.UNCHANGED, phone.refresh())
        assertEquals(1.minutes, phone.look())
        assertStays()
        assertTrue(phone.onNodes)
    }

    @Test
    fun `a way that does not work is left within the limit, and tried again a day later`() {
        estate.entrance = true
        silence(estate.nodesWay)

        assertEquals(RefreshOutcome.UNCHANGED, phone.refresh())
        assertFalse(phone.onNodes)
        assertEquals(estate.proxy.port, phone.proxyPort, "the old tunnel ran on")
        assertEquals(1, estate.core.stops.get(), "only that of the trial was stopped")
        assertStays()

        estate.nodesWay.silent = false
        now += 23.hours.inWholeMilliseconds
        phone.refresh()
        assertFalse(phone.onNodes)
        now += 1.hours.inWholeMilliseconds
        assertEquals(RefreshOutcome.UPDATED, phone.refresh())
        assertTrue(phone.onNodes)
    }

    @Test
    fun `a refusal of the nodes changes nothing, and is asked again a day later`() {
        estate.entrance = true
        estate.overrides["POST /nodes/api/devices"] = 409 to """{"code":"name-taken","message":"no"}"""

        repeat(2) { assertEquals(RefreshOutcome.UNCHANGED, phone.refresh()) }

        assertEquals(1, estate.count("POST /nodes/api/devices"))
        assertFalse(phone.onNodes)
        // It was never there, so network-access alone still says when it is out.
        estate.peerStatus = "REVOKED"
        assertEquals(RefreshOutcome.REVOKED, phone.refresh())
    }

    @Test
    fun `the phone goes back when the new way is silent for three minutes and the old one answers`() {
        moved()
        silence(estate.nodesWay)

        assertEquals(10_000, phone.look().inWholeMilliseconds)
        now += 2.minutes.inWholeMilliseconds
        // Counted on by the app started anew.
        phone = started()
        phone.look()
        assertTrue(phone.onNodes, "two minutes are too few")
        now += 1.minutes.inWholeMilliseconds
        assertEquals(1.minutes, phone.look())

        assertFalse(phone.onNodes)
        assertEquals(estate.proxy.port, phone.proxyPort)
        assertStays()
        assertEquals(RefreshOutcome.UNCHANGED, phone.refresh())
        estate.nodesWay.silent = false
        assertEquals(RefreshOutcome.UNCHANGED, phone.refresh())
        assertFalse(phone.onNodes, "the next try is a day later")
    }

    @Test
    fun `it goes back also with nobody signed in`() {
        moved()
        phone.session.signOut()
        silence(estate.nodesWay)
        phone.look()
        now += 3.minutes.inWholeMilliseconds
        phone.look()

        assertFalse(phone.onNodes)
        assertTrue(phone.store.isEnrolled)
    }

    @Test
    fun `a phone without a network changes nothing, and an answer in between starts the count anew`() {
        moved()
        silence(estate.nodesWay)
        silence(estate.proxy)
        repeat(3) {
            phone.look()
            now += 5.minutes.inWholeMilliseconds
        }
        assertTrue(phone.onNodes)

        estate.nodesWay.silent = false
        estate.proxy.silent = false
        phone.look()
        silence(estate.nodesWay)
        phone.look()
        assertTrue(phone.onNodes, "the count began again")
        assertStays()
    }

    @Test
    fun `a new way that answers again while the old one is tried is kept`() {
        moved()
        silence(estate.nodesWay)
        phone.look()
        now += 3.minutes.inWholeMilliseconds
        val portOf = estate.core.portOf
        estate.core.portOf = { portOf(it).also { estate.nodesWay.silent = false } }

        phone.look()

        assertTrue(phone.onNodes)
    }

    @Test
    fun `the switch waits for a token call and lets none begin meanwhile`() {
        val order = CopyOnWriteArrayList<String>()
        val switching = java.util.concurrent.CountDownLatch(1)
        val switch = kotlin.concurrent.thread {
            phone.session.whileIdle {
                switching.countDown()
                Thread.sleep(300)
                order += "switched"
            }
        }
        switching.await()
        phone.session.accessToken()
        order += "token"
        switch.join()

        assertEquals(listOf("switched", "token"), order)
    }

    @Test
    fun `back on the old way it returns to the nodes when the old entry has gone`() {
        moved()
        phone.store.changeNodesWay(Fixtures.PEER_ID) { it.copy(inUse = false, notBefore = now + 1) }
        phone = started()
        estate.peerStatus = "REVOKED"

        assertEquals(RefreshOutcome.FAILED, phone.refresh())

        assertTrue(phone.onNodes)
        assertStays()
    }

    @Test
    fun `an old entry that is gone ends nothing while the nodes give no word`() {
        moved()
        phone.store.changeNodesWay(Fixtures.PEER_ID) { it.copy(inUse = false, notBefore = now + 1) }
        phone = started()
        estate.peerStatus = "REVOKED"

        // Somebody else signed in on the phone, a fault, a refusal, and a service from before the devices.
        for (answer in listOf(404 to """{"code":"unknown-device"}""", 500 to "", 403 to """{"code":"people-only"}""", 404 to "no page", 200 to "{}")) {
            estate.overrides["GET ${FakeEstate.DEVICE}"] = answer
            assertEquals(RefreshOutcome.FAILED, phone.refresh(), "$answer")
        }
        assertStays()
    }

    @Test
    fun `a lost answer to the registration counts as registered`() {
        estate.entrance = true
        estate.overrides["POST /nodes/api/devices"] = 502 to ""
        assertEquals(RefreshOutcome.UNCHANGED, phone.refresh())
        estate.peerStatus = "REVOKED"

        assertEquals(RefreshOutcome.FAILED, phone.refresh())
        assertStays()
    }

    @Test
    fun `no answer of the nodes but a removal ends anything on the new way`() {
        moved()
        for (answer in listOf(404 to """{"code":"unknown-device"}""", 500 to "", 403 to "{}", 200 to "{}", 200 to Fixtures.device().replace(Fixtures.PEER_ID, "other"))) {
            estate.overrides["GET ${FakeEstate.DEVICE}"] = answer
            assertEquals(RefreshOutcome.FAILED, phone.refresh(), "$answer")
        }
        assertTrue(phone.onNodes)
        assertStays()
    }

    @Test
    fun `removed at the nodes but not in the old network, it goes back for good`() {
        moved()
        estate.deviceRemoved = true

        assertEquals(RefreshOutcome.UPDATED, phone.refresh())
        assertFalse(phone.onNodes)
        assertStays()

        estate.calls.clear()
        now += 48.hours.inWholeMilliseconds
        assertEquals(RefreshOutcome.UNCHANGED, phone.refresh())
        assertEquals(1.minutes, phone.look())
        assertEquals(0, nodesCalls().size, "its key never gets in again")

        estate.peerStatus = "REVOKED"
        assertEquals(RefreshOutcome.REVOKED, phone.refresh())
    }

    @Test
    fun `removed in both networks, the phone is out`() {
        moved()
        estate.deviceRemoved = true
        estate.peerStatus = "REVOKED"

        assertEquals(RefreshOutcome.REVOKED, phone.refresh())
        assertEquals(1, revocations)
    }

    @Test
    fun `a phone that joined the nodes is out once they removed it`() {
        phone.store.save(Enrollment(Fixtures.PEER_ID, "pixel-8", Fixtures.nodesTunnel(), Fixtures.PRIVATE_KEY, nodesOnly = true))
        phone = started()
        estate.entrance = true
        estate.deviceRemoved = false
        assertEquals(RefreshOutcome.UNCHANGED, phone.refresh())

        estate.deviceRemoved = true
        assertEquals(RefreshOutcome.REVOKED, phone.refresh())
        assertEquals(0, estate.calls.count { it.host.startsWith("network-access") })
    }

    @Test
    fun `a changed tunnel of the nodes is taken once it has worked`() {
        moved()
        estate.overrides["GET ${FakeEstate.DEVICE}/connection"] = 200 to Fixtures.nodesConnection("other")
        val portOf = estate.core.portOf
        val dead = ConnectProxy(1).apply { silent = true }
        estate.core.portOf = { if ("public.other" in it) dead.port else portOf(it) }

        assertEquals(RefreshOutcome.FAILED, phone.refresh())
        assertFalse("public.other" in phone.store.current()!!.tunnelJson)

        estate.core.portOf = portOf
        assertEquals(RefreshOutcome.UPDATED, phone.refresh())
        assertTrue("public.other" in phone.store.current()!!.tunnelJson)
        dead.close()
    }

    @Test
    fun `an edge whose name could not be resolved is started again`() {
        moved()
        phone.tunnel.onStop(object : androidx.lifecycle.LifecycleOwner {
            override val lifecycle get() = error("unused")
        })
        estate.core.failWith = IllegalStateException("resolve the edge")
        phone = Phone()
        phone.tunnel.onStart(object : androidx.lifecycle.LifecycleOwner {
            override val lifecycle get() = error("unused")
        })
        val until = System.currentTimeMillis() + 5_000
        while (phone.tunnel.state.value !is TunnelController.State.Failed) check(System.currentTimeMillis() < until)

        estate.core.failWith = null
        phone.look()

        assertEquals(estate.nodesWay.port, phone.tunnel.awaitProxyPortBlocking())
        assertTrue(phone.onNodes)
    }

    @Test
    fun `a call under way is not cut by the move`() {
        estate.entrance = true
        val held = java.util.concurrent.CountDownLatch(1)
        val slow = phone.http.newBuilder().addInterceptor { held.await(); it.proceed(it.request()) }.build()
        val call = slow.newCall(okhttp3.Request.Builder().url("https://idp.qits.${FakeEstate.DOMAIN}/slow").build())
        val answered = underWay { call.execute().use { it.code } }

        assertEquals(RefreshOutcome.UNCHANGED, phone.refresh())
        assertFalse(phone.onNodes)
        held.countDown()
        assertEquals(200, answered.get())
        assertEquals(RefreshOutcome.UPDATED, phone.refresh(), "the next round moves it")
    }

    private fun <T> underWay(block: () -> T): java.util.concurrent.Future<T> {
        val before = phone.http.dispatcher.runningCallsCount()
        val result = java.util.concurrent.CompletableFuture.supplyAsync(block)
        while (phone.http.dispatcher.runningCallsCount() == before) Thread.sleep(5)
        return result
    }

    @Test
    fun `neither the key nor a token is in the log`() {
        moved()
        assertNull(logged.find { Fixtures.PRIVATE_KEY in it || "access-1" in it || "refresh-" in it })
    }
}
