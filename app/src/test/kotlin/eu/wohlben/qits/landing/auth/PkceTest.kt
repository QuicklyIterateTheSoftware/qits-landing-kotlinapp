package eu.wohlben.qits.landing.auth

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PkceTest {
    private val base64url = Regex("^[A-Za-z0-9_-]+$")

    @Test
    fun `the challenge is RFC 7636's S256 of the verifier`() {
        // RFC 7636, appendix B.
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", Pkce.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
    }

    @Test
    fun `verifiers and states are 43 unpadded base64url characters, never the same twice`() {
        val verifier = Pkce.verifier()
        val state = Pkce.state()
        for (value in listOf(verifier, state)) {
            assertEquals(43, value.length)
            assertTrue(base64url.matches(value), value)
        }
        assertNotEquals(verifier, Pkce.verifier())
        assertNotEquals(state, Pkce.state())
    }

    @Test
    fun `the authorize URL names the android client, its redirect, S256 and the peer`() {
        val request = SignInRequest.create(AndroidClient.authorizeUrl("wohlben.eu"), "00000000-0000-4000-8000-000000000001")
        val url = request.url

        assertEquals("https://idp.qits.wohlben.eu/idp/authorize", url.newBuilder().query(null).build().toString())
        assertEquals("qits-android", url.queryParameter("client_id"))
        assertEquals("code", url.queryParameter("response_type"))
        assertEquals("http://127.0.0.1/qits-android/callback", url.queryParameter("redirect_uri"))
        assertEquals("S256", url.queryParameter("code_challenge_method"))
        assertEquals(Pkce.challenge(request.verifier), url.queryParameter("code_challenge"))
        assertEquals("00000000-0000-4000-8000-000000000001", url.queryParameter("peer_id"))
        assertEquals(request.state, url.queryParameter("state"))
        assertFalse(url.toString().contains(request.verifier), "the verifier never leaves the phone before the exchange")
        assertFalse(request.toString().contains(request.verifier))
    }

    @Test
    fun `an invitation registers first, on the app's own idp, its token only behind the hash`() {
        val request = SignInRequest.create(AndroidClient.authorizeUrl("wohlben.eu"), "00000000-0000-4000-8000-000000000001", "the~token")

        assertEquals("https://idp.qits.wohlben.eu/idp/register", request.url.newBuilder().query(null).fragment(null).build().toString())
        assertEquals("token=the~token", request.url.fragment)
        assertEquals(setOf("redirect"), request.url.queryParameterNames)
        assertFalse(request.url.encodedQuery!!.contains("the~token"))
        // The page goes there once the person is registered: this attempt's authorize URL.
        val then = request.url.resolve(request.url.queryParameter("redirect")!!)!!
        assertEquals("/idp/authorize", then.encodedPath)
        assertEquals(request.state, then.queryParameter("state"))
        assertEquals("http://127.0.0.1/qits-android/callback", then.queryParameter("redirect_uri"))
        assertEquals(Pkce.challenge(request.verifier), then.queryParameter("code_challenge"))
        assertFalse(request.toString().contains("the~token"))
    }

    @Test
    fun `the token endpoint is the idp's`() {
        assertEquals("https://idp.qits.wohlben.eu/idp/token".toHttpUrl(), AndroidClient.tokenUrl("wohlben.eu"))
    }
}

class CallbackTest {
    private val state = "s".repeat(43)
    private val redirect = "http://127.0.0.1/qits-android/callback"

    @Test
    fun `the redirect with a code and this attempt's state is a code`() {
        val callback = Callback.parse("$redirect?code=abc&state=$state", state)

        assertEquals("abc", assertInstanceOf(Callback.Code::class.java, callback).code)
        assertFalse(callback.toString().contains("abc"))
    }

    @Test
    fun `another state, or none, is never exchanged`() {
        assertEquals(Callback.WrongState, Callback.parse("$redirect?code=abc&state=other", state))
        assertEquals(Callback.WrongState, Callback.parse("$redirect?code=abc", state))
        assertEquals(Callback.WrongState, Callback.parse("$redirect?error=access_denied", state))
    }

    @Test
    fun `an OAuth error is an error, with its description`() {
        assertEquals(
            Callback.Error("invalid_request", "peer_id must be a UUID"),
            Callback.parse("$redirect?error=invalid_request&error_description=peer_id+must+be+a+UUID&state=$state", state),
        )
    }

    @Test
    fun `neither code nor error is malformed`() {
        assertEquals(Callback.Malformed, Callback.parse("$redirect?state=$state", state))
        assertEquals(Callback.Malformed, Callback.parse("$redirect?code=&state=$state", state))
    }

    @Test
    fun `only exactly the redirect URI is the callback`() {
        assertTrue(Callback.isCallback(redirect))
        assertTrue(Callback.isCallback("$redirect?code=a&state=b"))
        assertTrue(Callback.isCallback("http://127.0.0.1:80/qits-android/callback?code=a"))
        for (other in listOf(
            "https://127.0.0.1/qits-android/callback?code=a",
            "http://127.0.0.1:8080/qits-android/callback?code=a",
            "http://localhost/qits-android/callback?code=a",
            "http://127.0.0.1/qits-android/callback/more?code=a",
            "https://idp.qits.wohlben.eu/idp/login?return_path=%2Fqits-android%2Fcallback",
            "not a url",
        )) {
            assertFalse(Callback.isCallback(other), other)
            assertEquals(Callback.NotCallback, Callback.parse(other, state))
        }
    }
}
