package eu.wohlben.qits.landing

import eu.wohlben.qits.landing.auth.AndroidClient
import eu.wohlben.qits.landing.auth.AuthSession
import eu.wohlben.qits.landing.auth.SessionState
import eu.wohlben.qits.landing.auth.SessionStore
import eu.wohlben.qits.landing.auth.SignIn
import eu.wohlben.qits.landing.auth.SignInState
import eu.wohlben.qits.landing.auth.TokenClient
import eu.wohlben.qits.landing.enroll.EnrollState
import eu.wohlben.qits.landing.enroll.Enroller
import eu.wohlben.qits.landing.enroll.EnrollmentStore
import eu.wohlben.qits.landing.enroll.FakeIdp
import eu.wohlben.qits.landing.enroll.FakeKeyWrapper
import eu.wohlben.qits.landing.enroll.Fixtures
import eu.wohlben.qits.landing.enroll.RedeemClient
import eu.wohlben.qits.landing.tunnel.FakeTunnelCore
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.tunnel.TunnelHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.w3c.dom.Element
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.time.Duration.Companion.seconds

/**
 * A new phone, from the idp's link to a signed-in session, over the app's own parts as [QitsApp] joins
 * them (qits-5480). The idp, the tunnel core and the WebView are stand-ins.
 */
class JoinTest {
    @TempDir
    lateinit var dir: File

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val idp = FakeIdp()
    private val proxy = ConnectProxy(idp.server.port)
    private val core = FakeTunnelCore(proxy.port)
    private val logged = CopyOnWriteArrayList<String>()

    @AfterEach
    fun tearDown() {
        scope.cancel()
        proxy.close()
        idp.close()
    }

    private fun <T> Flow<T>.await(what: (T) -> Boolean): T = runBlocking { withTimeout(10.seconds) { first { what(it) } } }

    @Test
    fun `an invited person joins by the link, registers through the tunnel and is signed in`() {
        val session = walk("register") { opened ->
            // The register page, inside the tunnel: its token is behind the hash, and it goes on to authorize.
            assertEquals("/idp/register", opened.encodedPath)
            assertEquals("token=${Fixtures.TOKEN}", opened.fragment)
            opened.resolve(opened.queryParameter("redirect")!!)!!
        }

        assertEquals(SessionState.SignedIn, session)
    }

    @Test
    fun `a person who adds their phone joins by the link and signs in`() {
        assertEquals(SessionState.SignedIn, walk("sign-in") { it })
    }

    private fun walk(step: String, page: (okhttp3.HttpUrl) -> okhttp3.HttpUrl): SessionState {
        val log: (String) -> Unit = { logged += it }
        val store = EnrollmentStore(File(dir, "enrollment.json"), FakeKeyWrapper(), log = log)
        val tunnel = TunnelController(core, store, scope, log)
        val session = AuthSession(
            TokenClient(TunnelHttp.client(tunnel, idp.client), AndroidClient.tokenUrl(Fixtures.DOMAIN)),
            SessionStore(File(dir, "session.json"), FakeKeyWrapper(), log = log),
            log = log,
        )
        val signIn = SignIn(session, AndroidClient.authorizeUrl(Fixtures.DOMAIN), scope, log)
        val enroller = Enroller(Fixtures.DOMAIN, Fixtures.KEYS, RedeemClient(idp.direct), store, scope, tunnel::credentialsChanged, log = log)
        enroller.restore()
        session.restore()
        tunnel.onStart(object : androidx.lifecycle.LifecycleOwner {
            override val lifecycle get() = error("unused")
        })
        tunnel.state.await { it == TunnelController.State.NotEnrolled }

        idp.answer(201, Fixtures.connected(step))
        enroller.enroll(idp.link(), "pixel-8")
        val enrolled = enroller.state.await { it is EnrollState.Enrolled } as EnrollState.Enrolled
        tunnel.state.await { it is TunnelController.State.Up }
        assertEquals(step == "register", enrolled.register)
        assertEquals("/connect/redeem", idp.server.takeRequest().target)

        val invitation = store.load()!!.invitation
        assertEquals(step == "register", invitation != null)
        signIn.begin(enrolled.peerId, invitation)
        val request = (signIn.state.value as SignInState.InProgress).request
        val authorize = page(request.url)
        assertEquals("/idp/authorize", authorize.encodedPath)
        assertEquals(Fixtures.PEER_ID, authorize.queryParameter("peer_id"))
        idp.answer(200, """{"access_token":"a","token_type":"Bearer","expires_in":900,"refresh_token":"r"}""")
        assertTrue(signIn.onNavigation("${authorize.queryParameter("redirect_uri")}?code=c&state=${authorize.queryParameter("state")}"))

        val signedIn = session.state.await { it == SessionState.SignedIn }
        assertEquals("/idp/token", idp.server.takeRequest().target)
        enroller.registered()
        assertNull(store.load()!!.invitation)
        assertFalse(logged.any { Fixtures.KEY in it || Fixtures.TOKEN.substringAfter('~') in it }, "the token is in the log")
        return signedIn
    }

    @Test
    fun `a phone whose invitation ended connects again with a new link`() {
        val store = EnrollmentStore(File(dir, "enrollment.json"), FakeKeyWrapper())
        val session = AuthSession(
            TokenClient(idp.client, idp.server.url("/idp/token").newBuilder().host("idp.qits.${Fixtures.DOMAIN}").build()),
            SessionStore(File(dir, "session.json"), FakeKeyWrapper()),
        )
        val signIn = SignIn(session, AndroidClient.authorizeUrl(Fixtures.DOMAIN), scope)
        val enroller = Enroller(Fixtures.DOMAIN, Fixtures.KEYS, RedeemClient(idp.direct), store, scope, {}, { signIn.cancel(); session.signOut() })
        idp.answer(201, Fixtures.connected("register"))
        enroller.enroll(idp.link(), "pixel-8")
        enroller.state.await { it is EnrollState.Enrolled }

        // Nobody answers the page any more, or the idp refuses the phone. Any other status is the page's own.
        for (status in listOf(null, 403)) {
            signIn.begin(Fixtures.PEER_ID, store.load()!!.invitation)
            signIn.onPageFailed(500)
            assertTrue(signIn.state.value is SignInState.InProgress)
            signIn.onPageFailed(status)
            assertEquals(SignInState.CutOff, signIn.state.value)
        }
        idp.answer(403, "")
        assertEquals(SignInState.CutOff, runBlocking { signIn.exchange("code", "verifier") })

        enroller.forget()

        assertEquals(EnrollState.NotEnrolled, enroller.state.value)
        assertEquals(SignInState.Idle, signIn.state.value)
        assertFalse(store.isEnrolled)
        idp.answer(201, Fixtures.connected("register"))
        enroller.enroll(idp.link(Fixtures.TOKEN + "2"), "pixel-8")
        enroller.state.await { it is EnrollState.Enrolled }
        assertEquals(Fixtures.TOKEN + "2", store.load()!!.invitation)
    }

    @Test
    fun `the signed-out card and the sign-in's page are wired to it`() {
        val main = "src/main/kotlin/eu/wohlben/qits/landing"
        // Composables run on a device only (PanesOnDeviceTest); what must not get lost is held here.
        val card = File("$main/ui/HomeScreen.kt").readText().substringAfter("private fun SignInCard(").substringBefore("\n}\n")
        assertTrue("ConnectAgain(onEnrollAgain)" in card && "R.string.sign_in_cut_off" in card)
        assertEquals(2, Regex("onEnrollAgain = enrollAgain").findAll(File("$main/MainActivity.kt").readText()).count())
        assertTrue("app.signIn.onPageFailed(it)" in File("$main/MainActivity.kt").readText())
    }

    @Test
    fun `no other app and no page can hand the app a link`() {
        val manifest = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        fun names(tag: String) = manifest.getElementsByTagName(tag).let { found ->
            (0 until found.length).map { (found.item(it) as Element).getAttribute("android:name") }
        }

        // Only the launcher opens it: nothing that carries an address (VIEW, SEND, NFC).
        assertEquals(1, manifest.getElementsByTagName("intent-filter").length)
        assertEquals(0, manifest.getElementsByTagName("data").length)
        assertTrue("android.intent.action.MAIN" in names("action"))
        // And the activity reads nothing from what started it: any app may start the launcher's.
        assertFalse(Regex("\\bintent\\b|onNewIntent").containsMatchIn(File("src/main/kotlin/eu/wohlben/qits/landing/MainActivity.kt").readText()))
    }
}
