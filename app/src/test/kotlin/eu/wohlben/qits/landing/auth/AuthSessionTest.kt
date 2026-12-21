package eu.wohlben.qits.landing.auth

import eu.wohlben.qits.landing.enroll.FakeKeyWrapper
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
import okhttp3.Request
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

private fun tokens(access: String, refresh: String, expiresIn: Long = 900) =
    """{"access_token":"$access","token_type":"Bearer","expires_in":$expiresIn,"refresh_token":"$refresh","refresh_expires_in":2592000}"""

private const val INVALID_GRANT = """{"error":"invalid_grant","error_description":"refresh token is invalid"}"""

class SessionStoreTest {
    @TempDir
    lateinit var dir: File

    private val wrapper = FakeKeyWrapper()

    @Test
    fun `the refresh token survives a new store, sealed on disk`() {
        SessionStore(File(dir, "session.json"), wrapper).save("refresh-secret-1")

        assertEquals("refresh-secret-1", SessionStore(File(dir, "session.json"), wrapper).load())
        val text = File(dir, "session.json").readText()
        assertFalse(text.contains("refresh-secret-1"))
        assertTrue(text.contains("\"ciphertext\""))
        assertFalse(File(dir, "session.json.tmp").exists())
    }

    @Test
    fun `a key that cannot open it, a corrupt file or none at all is no session`() {
        val store = SessionStore(File(dir, "session.json"), wrapper)
        assertNull(store.load())
        store.save("refresh-secret-1")
        wrapper.key = FakeKeyWrapper.newKey()
        assertNull(store.load())
        File(dir, "session.json").writeText("{not json")
        assertNull(store.load())
        store.clear()
        assertFalse(File(dir, "session.json").exists())
    }
}

class AuthSessionTest {
    @TempDir
    lateinit var dir: File

    private val server = MockWebServer()
    private val wrapper = FakeKeyWrapper()
    private var now = 1_000_000L
    private lateinit var store: SessionStore

    @BeforeEach
    fun setUp() {
        server.start()
        store = SessionStore(File(dir, "session.json"), wrapper)
    }

    @AfterEach
    fun tearDown() = server.close()

    private fun session() = AuthSession(TokenClient(OkHttpClient(), server.url("/idp/token")), store, clock = { now })

    private fun answer(code: Int, body: String = "", json: Boolean = true) = server.enqueue(
        MockResponse.Builder().code(code).body(body).apply { if (json) addHeader("Content-Type", "application/json") }.build(),
    )

    private fun signedIn(): AuthSession {
        store.save("refresh-1")
        return session().also { it.restore() }
    }

    @Test
    fun `the code exchange signs in and seals the refresh token`() {
        val session = session().also { it.restore() }
        assertEquals(SessionState.SignedOut(), session.state.value)
        answer(200, tokens("access-1", "refresh-1"))

        val result = session.complete("the-code", "the-verifier")

        assertInstanceOf(TokenResult.Issued::class.java, result)
        assertEquals(SessionState.SignedIn, session.state.value)
        assertEquals("access-1", session.accessToken())
        assertEquals("refresh-1", store.load())
        val form = server.takeRequest().body!!.utf8()
        assertEquals(
            "grant_type=authorization_code&client_id=qits-android&code=the-code" +
                "&redirect_uri=http%3A%2F%2F127.0.0.1%2Fqits-android%2Fcallback&code_verifier=the-verifier",
            form,
        )
        assertEquals(1, server.requestCount, "the fresh access token is used without asking again")
    }

    @Test
    fun `at start only the refresh token is there, the first call renews and the next ones reuse`() {
        val session = signedIn()
        answer(200, tokens("access-2", "refresh-2"))

        assertEquals("access-2", session.accessToken())
        assertEquals("access-2", session.accessToken())
        assertEquals("grant_type=refresh_token&client_id=qits-android&refresh_token=refresh-1", server.takeRequest().body!!.utf8())
        assertEquals("refresh-2", store.load(), "the rotated refresh token replaces the spent one")
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `an expired access token is renewed`() {
        val session = signedIn()
        answer(200, tokens("access-2", "refresh-2", expiresIn = 900))
        answer(200, tokens("access-3", "refresh-3"))
        assertEquals("access-2", session.accessToken())

        now += 900_000

        assertEquals("access-3", session.accessToken())
    }

    @Test
    fun `invalid_grant drops both tokens and says the session ended`() {
        val session = signedIn()
        answer(400, INVALID_GRANT)

        assertNull(session.accessToken())
        assertEquals(SessionState.SignedOut(expired = true), session.state.value)
        assertNull(store.load())
        assertFalse(session.isSignedIn)
        assertNull(session.accessToken(), "nothing is asked once signed out")
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `an idp that cannot be asked keeps the session`() {
        val session = signedIn()
        answer(503, "busy", json = false)

        assertThrows(IOException::class.java) { session.accessToken() }
        assertEquals(SessionState.SignedIn, session.state.value)
        assertEquals("refresh-1", store.load())
    }

    @Test
    fun `a refusal that is not invalid_grant keeps the session and the same refresh token works later`() {
        val session = signedIn()
        answer(400, """{"error":"invalid_request"}""")
        answer(200, tokens("access-2", "refresh-2"))

        val thrown = assertThrows(IOException::class.java) { session.accessToken() }

        assertTrue(thrown.message!!.contains("invalid_request"))
        assertEquals(SessionState.SignedIn, session.state.value)
        assertEquals("refresh-1", store.load())
        assertEquals("access-2", session.accessToken())
        assertEquals("refresh_token=refresh-1", server.takeRequest().body!!.utf8().substringAfterLast('&'))
        assertEquals("refresh_token=refresh-1", server.takeRequest().body!!.utf8().substringAfterLast('&'))
        assertEquals("refresh-2", store.load())
    }

    @Test
    fun `awaitIdle returns when no call is in flight`() {
        signedIn().awaitIdle()
    }

    @Test
    fun `sign out drops the tokens`() {
        val session = signedIn()
        session.signOut()

        assertEquals(SessionState.SignedOut(expired = false), session.state.value)
        assertNull(store.load())
        assertNull(session.accessToken())
    }

    @Test
    fun `a 401 renews the access token once and the call is made again`() {
        val session = signedIn()
        answer(200, tokens("access-2", "refresh-2"))
        answer(401)
        answer(200, tokens("access-3", "refresh-3"))
        answer(200, """{"ok":true}""")
        val client = OkHttpClient.Builder().addInterceptor(BearerInterceptor(session)).build()

        val response = client.newCall(Request.Builder().url(server.url("/api/thing")).build()).execute()

        assertEquals(200, response.code)
        response.close()
        server.takeRequest() // the first refresh
        assertEquals("Bearer access-2", server.takeRequest().headers["Authorization"])
        assertEquals("refresh_token=refresh-2", server.takeRequest().body!!.utf8().substringAfterLast('&'))
        assertEquals("Bearer access-3", server.takeRequest().headers["Authorization"])
        assertEquals("refresh-3", store.load())
    }

    @Test
    fun `a 401 whose renewal says invalid_grant answers the 401 and signs out`() {
        val session = signedIn()
        answer(200, tokens("access-2", "refresh-2"))
        answer(401)
        answer(400, INVALID_GRANT)
        val client = OkHttpClient.Builder().addInterceptor(BearerInterceptor(session)).build()

        client.newCall(Request.Builder().url(server.url("/api/thing")).build()).execute().use { assertEquals(401, it.code) }

        assertEquals(SessionState.SignedOut(expired = true), session.state.value)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `without a session the call never leaves the phone`() {
        val session = session().also { it.restore() }
        val client = OkHttpClient.Builder().addInterceptor(BearerInterceptor(session)).build()

        assertThrows(NotSignedInException::class.java) {
            client.newCall(Request.Builder().url(server.url("/api/thing")).build()).execute()
        }
        assertEquals(0, server.requestCount)
    }
}

class SignInTest {
    @TempDir
    lateinit var dir: File

    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var session: AuthSession
    private lateinit var signIn: SignIn

    @BeforeEach
    fun setUp() {
        server.start()
        session = AuthSession(TokenClient(OkHttpClient(), server.url("/idp/token")), SessionStore(File(dir, "session.json"), FakeKeyWrapper()))
        session.restore()
        signIn = SignIn(session, AndroidClient.authorizeUrl("wohlben.eu"), scope)
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun request(): SignInRequest {
        signIn.begin("00000000-0000-4000-8000-000000000001")
        return (signIn.state.value as SignInState.InProgress).request
    }

    private fun settled(): SignInState = runBlocking {
        withTimeout(5.seconds) { signIn.state.first { it !is SignInState.Exchanging } }
    }

    @Test
    fun `the idp's own pages load, the callback does not, and its code is exchanged with the verifier`() {
        val request = request()
        server.enqueue(MockResponse.Builder().code(200).body(tokens("access-1", "refresh-1")).build())

        assertFalse(signIn.onNavigation("https://idp.qits.wohlben.eu/idp/login?return_path=x"))
        assertTrue(signIn.onNavigation("http://127.0.0.1/qits-android/callback?code=the-code&state=${request.state}"))
        assertTrue(signIn.onNavigation("http://127.0.0.1/qits-android/callback?code=the-code&state=${request.state}"))

        assertEquals(SignInState.Idle, settled())
        assertEquals(SessionState.SignedIn, session.state.value)
        assertEquals(1, server.requestCount, "the redirect reported twice is exchanged once")
        assertTrue(server.takeRequest().body!!.utf8().endsWith("code_verifier=${request.verifier}"))
    }

    @Test
    fun `a callback for another attempt is refused and nothing is exchanged`() {
        request()

        assertTrue(signIn.onNavigation("http://127.0.0.1/qits-android/callback?code=the-code&state=forged"))

        assertInstanceOf(SignInState.Failed::class.java, signIn.state.value)
        assertEquals(0, server.requestCount)
        assertEquals(SessionState.SignedOut(), session.state.value)
    }

    @Test
    fun `a refused code says why`() {
        val request = request()
        server.enqueue(MockResponse.Builder().code(400).body("""{"error":"invalid_grant","error_description":"code is spent"}""").build())

        signIn.onNavigation("http://127.0.0.1/qits-android/callback?code=the-code&state=${request.state}")

        assertEquals(SignInState.Failed("code is spent"), settled())
        assertEquals(SessionState.SignedOut(), session.state.value)
    }

    @Test
    fun `cancel ends the attempt`() {
        request()
        signIn.cancel()

        assertEquals(SignInState.Idle, signIn.state.value)
    }
}
