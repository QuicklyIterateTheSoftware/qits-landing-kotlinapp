package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.tunnel.FakeTunnelCore
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.update.ApkStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * The whole enrollment against a MockWebServer standing in for qits-onboarding, with the real
 * [TunnelController] over a [FakeTunnelCore]: not enrolled, then the token, then the tunnel up.
 */
class EnrollerTest {
    @TempDir
    lateinit var dir: File

    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val core = FakeTunnelCore(port = 41234)
    private val wrapper = FakeKeyWrapper()
    private lateinit var store: EnrollmentStore
    private lateinit var controller: TunnelController
    private lateinit var enroller: Enroller

    @BeforeEach
    fun setUp() {
        server.start()
        store = EnrollmentStore(File(dir, "enrollment.json"), wrapper)
        controller = TunnelController(core, store, scope)
        enroller = enroller()
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun enroller(keys: KeyPairGenerator = Fixtures.KEYS) = Enroller(
        keys = keys,
        redeem = RedeemClient(ApkStore.directClient(OkHttpClient()), server.url("/onboarding/redeem")),
        store = store,
        scope = scope,
        onEnrolled = controller::credentialsChanged,
    )

    private fun <T> await(block: suspend () -> T): T = runBlocking { withTimeout(5.seconds) { block() } }

    private fun awaitTunnel(state: TunnelController.State) = await { controller.state.first { it == state } }

    private fun awaitSettled(): EnrollState =
        await { enroller.state.first { it != EnrollState.Enrolling && it != EnrollState.Loading } }

    @Test
    fun `a redeemed token stores the enrollment and brings the tunnel up`() {
        enroller.restore()
        assertEquals(EnrollState.NotEnrolled, enroller.state.value)
        controller.onStart(NoOwner)
        awaitTunnel(TunnelController.State.NotEnrolled)

        server.enqueue(MockResponse.Builder().code(201).body(Fixtures.REDEEMED).build())
        enroller.enroll("https://public.qits.wohlben.eu/onboarding/#t=${Fixtures.TOKEN}", " pixel-8 ")

        assertEquals(EnrollState.Enrolled(Fixtures.PEER_ID, "pixel-8"), awaitSettled())
        awaitTunnel(TunnelController.State.Up(41234))
        assertEquals(Fixtures.PRIVATE_KEY, core.lastCredentials!!.privateKey)
        assertEquals(Fixtures.PEER_ID, store.peerId())
        assertFalse(core.lastCredentials!!.tunnelJson.contains("\"next\""))
    }

    @Test
    fun `a restart finds the enrollment and the tunnel comes up from storage`() {
        server.enqueue(MockResponse.Builder().code(201).body(Fixtures.REDEEMED).build())
        enroller.enroll(Fixtures.TOKEN, "pixel-8")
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
        server.enqueue(MockResponse.Builder().code(403).body("""{"error":"token-refused"}""").build())

        enroller.enroll(Fixtures.TOKEN, "pixel-8")

        assertEquals(EnrollState.Failed(EnrollFailure.TokenRefused), awaitSettled())
        assertFalse(store.isEnrolled)
        assertEquals(TunnelController.State.NotEnrolled, controller.state.value)
        assertEquals(0, core.starts.get())
    }

    @Test
    fun `a wrong kind, garbage or a bad name never reaches the server`() {
        enroller.enroll(Fixtures.TOKEN.replace("_d_", "_p_"), "pixel-8")
        assertEquals(EnrollState.Failed(EnrollFailure.WrongKind(TokenKind.PERSON)), awaitSettled())

        enroller.enroll("not a token", "pixel-8")
        assertEquals(EnrollState.Failed(EnrollFailure.NotAToken), awaitSettled())

        enroller.enroll(Fixtures.TOKEN, "Pixel_8")
        assertEquals(EnrollState.Failed(EnrollFailure.BadName), awaitSettled())

        enroller.enroll("", "pixel-8")
        assertEquals(EnrollState.Failed(EnrollFailure.NoToken), awaitSettled())

        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a taken name and a busy server are reported`() {
        server.enqueue(MockResponse.Builder().code(409).body("""{"error":"name-taken"}""").build())
        enroller.enroll(Fixtures.TOKEN, "pixel-8")
        assertEquals(EnrollState.Failed(EnrollFailure.NameTaken), awaitSettled())

        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "5").body("""{"error":"try-again"}""").build())
        enroller.enroll(Fixtures.TOKEN, "pixel-8")
        assertEquals(EnrollState.Failed(EnrollFailure.TryAgain(5)), awaitSettled())
    }

    @Test
    fun `a key pair that cannot be made fails without a redeem`() {
        val failing = enroller(keys = { error("no entropy") })
        failing.enroll(Fixtures.TOKEN, "pixel-8")

        val state = await { failing.state.first { it is EnrollState.Failed } }
        assertTrue(state is EnrollState.Failed && state.reason is EnrollFailure.Error)
        assertEquals(0, server.requestCount)
    }

    private object NoOwner : androidx.lifecycle.LifecycleOwner {
        override val lifecycle: androidx.lifecycle.Lifecycle get() = error("unused")
    }
}
