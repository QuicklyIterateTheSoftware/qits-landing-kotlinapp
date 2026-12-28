package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.tunnel.FakeTunnelCore
import eu.wohlben.qits.landing.tunnel.TunnelController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * The whole enrollment against a [FakeIdp], with the real [TunnelController] over a [FakeTunnelCore]:
 * not enrolled, then the link, then the tunnel up.
 */
class EnrollerTest {
    @TempDir
    lateinit var dir: File

    private val idp = FakeIdp()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val core = FakeTunnelCore(port = 41234)
    private val wrapper = FakeKeyWrapper()
    private lateinit var store: EnrollmentStore
    private lateinit var controller: TunnelController
    private lateinit var enroller: Enroller

    @BeforeEach
    fun setUp() {
        store = EnrollmentStore(File(dir, "enrollment.json"), wrapper)
        controller = TunnelController(core, store, scope)
        enroller = enroller()
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        idp.close()
    }

    private fun enroller(keys: KeyPairGenerator = Fixtures.KEYS) = Enroller(
        domain = Fixtures.DOMAIN,
        keys = keys,
        redeem = RedeemClient(idp.direct),
        store = store,
        scope = scope,
        onEnrolled = controller::credentialsChanged,
        onOtherPeer = { signedOutBeside += store.peerId() },
    )

    /** The enrollment that was stored when the session was ended. */
    private val signedOutBeside = mutableListOf<String?>()

    private fun <T> await(block: suspend () -> T): T = runBlocking { withTimeout(5.seconds) { block() } }

    private fun awaitTunnel(state: TunnelController.State) = await { controller.state.first { it == state } }

    private fun awaitSettled(): EnrollState =
        await { enroller.state.first { it != EnrollState.Enrolling && it != EnrollState.Loading } }

    @Test
    fun `a link stores the enrollment and brings the tunnel up`() {
        enroller.restore()
        assertEquals(EnrollState.NotEnrolled, enroller.state.value)
        controller.onStart(NoOwner)
        awaitTunnel(TunnelController.State.NotEnrolled)

        idp.answer(201, Fixtures.connected())
        enroller.enroll(idp.link(), " pixel-8 ")

        assertEquals(EnrollState.Enrolled(Fixtures.PEER_ID, "pixel-8"), awaitSettled())
        awaitTunnel(TunnelController.State.Up(41234))
        assertEquals(Fixtures.PRIVATE_KEY, core.lastCredentials!!.privateKey)
        assertEquals(Fixtures.PEER_ID, store.peerId())
        assertFalse(core.lastCredentials!!.tunnelJson.contains("\"next\""))
    }

    @Test
    fun `a connection of the nodes that leads out of the platform is not stored`() {
        val good = Fixtures.connected(network = "nodes").replace("100.96.0.1/32", "10.231.0.0/16").replace("100.96.0.", "100.99.0.")
        for (server in listOf("46.224.171.33:47812" to false, "public.platform.nodes.wohlben.eu:27812" to true)) {
            idp.answer(201, good.replace("46.224.171.33:47812", server.first))
            enroller.enroll(idp.link(), "pixel-8")
            awaitSettled()
            assertEquals(server.second, store.isEnrolled, server.first)
        }
    }

    @Test
    fun `another id ends the session before it is stored, and the same one keeps it`() {
        store.save(Enrollment(Fixtures.PEER_ID, "pixel-8", Fixtures.tunnel(), Fixtures.PRIVATE_KEY))
        idp.answer(201, Fixtures.connected())
        enroller.enroll(idp.link(), "pixel-8")
        awaitSettled()
        assertEquals(emptyList<String?>(), signedOutBeside)

        val other = "00000000-0000-4000-8000-000000000009"
        idp.answer(201, Fixtures.connected().replace(Fixtures.PEER_ID, other))
        enroller.enroll(idp.link(), "pixel-8")
        awaitSettled()
        assertEquals(listOf<String?>(Fixtures.PEER_ID), signedOutBeside)
        assertEquals(other, store.peerId())

        // Unreadable: whose the session is cannot be told any more.
        File(dir, "enrollment.json").writeText("")
        idp.answer(201, Fixtures.connected())
        enroller.enroll(idp.link(), "pixel-8")
        awaitSettled()
        assertEquals(listOf(Fixtures.PEER_ID, null), signedOutBeside)
    }

    @Test
    fun `a restart finds the enrollment and the tunnel comes up from storage`() {
        idp.answer(201, Fixtures.connected())
        enroller.enroll(idp.link(), "pixel-8")
        awaitSettled()

        val restarted = enroller()
        restarted.restore()
        assertEquals(EnrollState.Enrolled(Fixtures.PEER_ID, "pixel-8"), restarted.state.value)
        val again = TunnelController(core, EnrollmentStore(File(dir, "enrollment.json"), wrapper), scope)
        again.onStart(NoOwner)
        await { again.state.first { it is TunnelController.State.Up } }
    }

    @Test
    fun `a refused token leaves the phone not enrolled and the tunnel down`() {
        controller.onStart(NoOwner)
        awaitTunnel(TunnelController.State.NotEnrolled)
        idp.answer(403, """{"code":"token-refused"}""")

        enroller.enroll(idp.link(), "pixel-8")

        assertEquals(EnrollState.Failed(EnrollFailure.TokenRefused), awaitSettled())
        assertFalse(store.isEnrolled)
        assertEquals(TunnelController.State.NotEnrolled, controller.state.value)
        assertEquals(0, core.starts.get())
    }

    @Test
    fun `another platform's link, garbage or a bad name never reaches the server`() {
        enroller.enroll("https://evil.example/connect/#t=${Fixtures.TOKEN}", "pixel-8")
        assertEquals(EnrollState.Failed(EnrollFailure.OtherPlatform("evil.example")), awaitSettled())

        enroller.enroll("not a token", "pixel-8")
        assertEquals(EnrollState.Failed(EnrollFailure.NotALink), awaitSettled())

        enroller.enroll(idp.link(), "Pixel_8")
        assertEquals(EnrollState.Failed(EnrollFailure.BadName), awaitSettled())

        enroller.enroll("", "pixel-8")
        assertEquals(EnrollState.Failed(EnrollFailure.NoLink), awaitSettled())

        assertEquals(0, idp.server.requestCount)
    }

    @Test
    fun `a taken name and a busy server are reported`() {
        idp.answer(409, """{"code":"name-taken"}""")
        enroller.enroll(idp.link(), "pixel-8")
        assertEquals(EnrollState.Failed(EnrollFailure.NameTaken), awaitSettled())

        idp.answer(503, """{"code":"try-again"}""", mapOf("Retry-After" to "5"))
        enroller.enroll(idp.link(), "pixel-8")
        assertEquals(EnrollState.Failed(EnrollFailure.TryAgain(5)), awaitSettled())
    }

    @Test
    fun `a lost answer is asked for again with the same key pair, which the token belongs to`() {
        val pairs = ArrayDeque((1..2).map { WireGuardKeyPair("private-$it", "public-$it") })
        val enroller = enroller(keys = { pairs.removeFirst() })
        fun attempt(link: String): String {
            enroller.enroll(link, "pixel-8")
            await { enroller.state.first { it != EnrollState.Enrolling && it != EnrollState.Loading } }
            return idp.server.takeRequest().body!!.utf8().substringAfter("\"publicKey\":\"").substringBefore('"')
        }
        idp.answer(500, "")
        assertEquals("public-1", attempt(idp.link()))
        idp.answer(500, "")
        assertEquals("public-1", attempt(idp.link()))
        idp.answer(201, Fixtures.connected())
        assertEquals("public-2", attempt(idp.link(Fixtures.TOKEN + "2")))
        assertEquals("private-2", store.load()!!.privateKey)
    }

    @Test
    fun `after Android ended the app, a lost answer is asked for with the same key pair`() {
        val pairs = ArrayDeque((1..3).map { WireGuardKeyPair("private-$it", "public-$it") })
        val joining = File(dir, "joining.json")
        // Each attempt is a new process: nothing but the files is left of the one before.
        fun attempt(token: String = Fixtures.TOKEN): String {
            store = EnrollmentStore(File(dir, "enrollment.json"), wrapper)
            val enroller = enroller(keys = { pairs.removeFirst() }).apply { restore() }
            assertEquals(EnrollState.NotEnrolled, enroller.state.value)
            enroller.enroll(idp.link(token), "pixel-8")
            await { enroller.state.first { it is EnrollState.Failed || it is EnrollState.Enrolled } }
            return idp.server.takeRequest().body!!.utf8().substringAfter("\"publicKey\":\"").substringBefore('"')
        }
        idp.answer(500, "")
        assertEquals("public-1", attempt())
        for (secret in listOf("private-1", Fixtures.TOKEN, Fixtures.TOKEN.substringAfter('~'))) {
            assertFalse(joining.readText().contains(secret), secret)
        }
        // The public host answers 401 while its page is closed: the token may still be the key's.
        for (refused in listOf(401, 403)) {
            idp.answer(refused, """{"code":"token-refused"}""")
            assertEquals("public-1", attempt())
        }
        // Another link gets another pair, and the first keeps its own.
        idp.answer(500, "")
        assertEquals("public-2", attempt(Fixtures.TOKEN + "2"))
        idp.answer(500, "")
        assertEquals("public-1", attempt())
        // A final answer drops that link's pair alone.
        idp.answer(409, """{"code":"used-by-another-device"}""")
        assertEquals("public-2", attempt(Fixtures.TOKEN + "2"))
        idp.answer(500, "")
        assertEquals("public-3", attempt(Fixtures.TOKEN + "2"))
        idp.answer(201, Fixtures.connected())
        assertEquals("public-1", attempt())
        assertEquals("private-1", store.load()!!.privateKey)
        assertFalse(joining.exists())
    }

    @Test
    fun `an invitation is kept, sealed, until the person is signed in`() {
        idp.answer(201, Fixtures.connected("register"))
        enroller.enroll(idp.link(), "pixel-8")

        assertEquals(EnrollState.Enrolled(Fixtures.PEER_ID, "pixel-8", register = true), awaitSettled())
        assertEquals(Fixtures.TOKEN, store.load()!!.invitation)
        assertFalse(File(dir, "enrollment.json").readText().contains(Fixtures.KEY))
        // The app was closed before the person registered.
        val restarted = enroller()
        restarted.restore()
        assertEquals(EnrollState.Enrolled(Fixtures.PEER_ID, "pixel-8", register = true), restarted.state.value)

        restarted.registered()

        assertEquals(EnrollState.Enrolled(Fixtures.PEER_ID, "pixel-8"), restarted.state.value)
        assertNull(store.load()!!.invitation)
        assertEquals(Fixtures.PRIVATE_KEY, store.load()!!.privateKey)
        assertFalse(File(dir, "enrollment.json").readText().contains("invitationCiphertext\":\""))
    }

    @Test
    fun `a key pair that cannot be made fails without a redeem`() {
        val failing = enroller(keys = { error("no entropy") })
        failing.enroll(idp.link(), "pixel-8")

        val state = await { failing.state.first { it is EnrollState.Failed } }
        assertTrue(state is EnrollState.Failed && state.reason is EnrollFailure.Error)
        assertEquals(0, idp.server.requestCount)
    }

    private object NoOwner : androidx.lifecycle.LifecycleOwner {
        override val lifecycle: androidx.lifecycle.Lifecycle get() = error("unused")
    }
}
