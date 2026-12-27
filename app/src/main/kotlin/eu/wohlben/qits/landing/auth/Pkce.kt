package eu.wohlben.qits.landing.auth

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * The idp's public client for the app (qits-idp-goservice, qits-4184): PKCE S256, no secret, and
 * exactly one redirect, the loopback callback the sign-in WebView intercepts. Its codes and refresh
 * family are bound to the network-access peer the phone enrolled as (`peer_id`).
 */
object AndroidClient {
    const val CLIENT_ID = "qits-android"

    /** Exactly as the idp admits it for this client: no port, no other host or path. */
    const val REDIRECT_URI = "http://127.0.0.1/qits-android/callback"

    fun authorizeUrl(domain: String): HttpUrl = "https://idp.qits.$domain/idp/authorize".toHttpUrl()

    fun tokenUrl(domain: String): HttpUrl = "https://idp.qits.$domain/idp/token".toHttpUrl()
}

/** PKCE (RFC 7636) with S256, and the `state` value. */
object Pkce {
    private val B64URL: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

    /** A verifier of 43 base64url characters (32 random bytes), inside RFC 7636's 43..128. */
    fun verifier(random: SecureRandom = SecureRandom()): String = randomString(random)

    /** `BASE64URL(SHA256(ASCII(verifier)))`, unpadded. */
    fun challenge(verifier: String): String =
        B64URL.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    /** An unguessable `state`, 32 random bytes as base64url. */
    fun state(random: SecureRandom = SecureRandom()): String = randomString(random)

    private fun randomString(random: SecureRandom): String = B64URL.encodeToString(ByteArray(32).also(random::nextBytes))
}

/**
 * One sign-in attempt: the URL the WebView opens (authorize, or register before it), and the verifier
 * and state its callback is checked and exchanged with. Lives only in memory; never logged.
 */
class SignInRequest(val url: HttpUrl, val verifier: String, val state: String) {
    override fun toString(): String = "SignInRequest(<redacted>)"

    companion object {
        /**
         * With an [invitation]'s token the person registers first: the idp's register page signs them in
         * and goes on to the authorize URL. The token is behind the `#`, so no server sees it there.
         * The page's address is the app's own and not the one the join answered.
         */
        fun create(
            authorize: HttpUrl,
            peerId: String,
            invitation: String? = null,
            random: SecureRandom = SecureRandom(),
        ): SignInRequest {
            val verifier = Pkce.verifier(random)
            val state = Pkce.state(random)
            val url = authorize.newBuilder()
                .addQueryParameter("client_id", AndroidClient.CLIENT_ID)
                .addQueryParameter("response_type", "code")
                .addQueryParameter("redirect_uri", AndroidClient.REDIRECT_URI)
                .addQueryParameter("code_challenge", Pkce.challenge(verifier))
                .addQueryParameter("code_challenge_method", "S256")
                .addQueryParameter("peer_id", peerId)
                .addQueryParameter("state", state)
                .build()
            val opened = if (invitation == null) url else authorize.newBuilder("register")!!
                .addQueryParameter("redirect", "${url.encodedPath}?${url.encodedQuery}")
                .fragment("token=$invitation")
                .build()
            return SignInRequest(opened, verifier, state)
        }
    }
}

/** What a URL the WebView is about to load means for the sign-in. */
sealed interface Callback {
    /** Not the redirect: the WebView loads it (the idp's login pages). */
    data object NotCallback : Callback

    /** The redirect with a code and the expected state: exchange it. */
    data class Code(val code: String) : Callback {
        override fun toString(): String = "Code(<redacted>)"
    }

    /** The redirect with an OAuth error. */
    data class Error(val error: String, val description: String?) : Callback

    /** The redirect, but its state is missing or not this attempt's: never exchanged. */
    data object WrongState : Callback

    /** The redirect with neither a code nor an error. */
    data object Malformed : Callback

    companion object {
        private val REDIRECT = AndroidClient.REDIRECT_URI.toHttpUrl()

        /** Whether [url] is the redirect URI (any query), which the app never lets the WebView load. */
        fun isCallback(url: String): Boolean {
            val parsed = url.toHttpUrlOrNull() ?: return false
            return parsed.scheme == REDIRECT.scheme && parsed.host == REDIRECT.host && parsed.port == REDIRECT.port &&
                parsed.encodedPath == REDIRECT.encodedPath
        }

        /** Reads [url] against the [expectedState] of the attempt in flight. */
        fun parse(url: String, expectedState: String): Callback {
            if (!isCallback(url)) return NotCallback
            val parsed = url.toHttpUrl()
            val state = parsed.queryParameter("state")
            if (state == null || !MessageDigest.isEqual(state.toByteArray(), expectedState.toByteArray())) return WrongState
            parsed.queryParameter("error")?.let { return Error(it, parsed.queryParameter("error_description")) }
            val code = parsed.queryParameter("code")?.takeIf { it.isNotBlank() } ?: return Malformed
            return Code(code)
        }
    }
}
