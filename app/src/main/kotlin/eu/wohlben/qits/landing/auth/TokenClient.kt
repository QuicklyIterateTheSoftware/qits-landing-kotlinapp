package eu.wohlben.qits.landing.auth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/** The idp's token answer. Never logged. */
class Tokens(val accessToken: String, val expiresInSeconds: Long, val refreshToken: String) {
    override fun toString(): String = "Tokens(expiresIn=$expiresInSeconds, <redacted>)"
}

/** What [TokenClient] got back. */
sealed interface TokenResult {
    data class Issued(val tokens: Tokens) : TokenResult

    /** `invalid_grant`: the code or refresh token is spent, expired or revoked (the peer too). */
    data class InvalidGrant(val description: String?) : TokenResult

    /** Any other OAuth error the idp named (`invalid_request`, `invalid_client`, ...). */
    data class Refused(val error: String, val description: String?) : TokenResult

    /** HTTP 403: the platform does not let this phone in. */
    data object Forbidden : TokenResult

    /** No answer, or one the app does not understand: try again later. */
    data class Failed(val reason: String) : TokenResult
}

/**
 * The idp's `POST /idp/token` for client `qits-android`: the code exchange and the refresh. The idp
 * is private, so [client] is the proxied one (`QitsApp.http`), never one that adds a bearer.
 * Blocking: call it off the main thread.
 */
class TokenClient(private val client: OkHttpClient, private val url: HttpUrl) {
    private val json = Json { ignoreUnknownKeys = true }

    fun exchange(code: String, verifier: String): TokenResult = post(
        FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("client_id", AndroidClient.CLIENT_ID)
            .add("code", code)
            .add("redirect_uri", AndroidClient.REDIRECT_URI)
            .add("code_verifier", verifier)
            .build(),
    )

    fun refresh(refreshToken: String): TokenResult = post(
        FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", AndroidClient.CLIENT_ID)
            .add("refresh_token", refreshToken)
            .build(),
    )

    private fun post(form: FormBody): TokenResult {
        val request = Request.Builder().url(url).post(form).header("Accept", "application/json").build()
        return try {
            client.newCall(request).execute().use { response ->
                val text = response.body.string()
                when {
                    response.code == 200 -> issued(text)
                    response.code in 400..401 -> refused(text, response.code)
                    response.code == 403 -> TokenResult.Forbidden
                    else -> TokenResult.Failed("the idp's token endpoint answered HTTP ${response.code}")
                }
            }
        } catch (e: IOException) {
            TokenResult.Failed("the idp's token endpoint: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun issued(text: String): TokenResult = try {
        val answer = json.parseToJsonElement(text).jsonObject
        val access = answer["access_token"]?.jsonPrimitive?.content
        val refresh = answer["refresh_token"]?.jsonPrimitive?.content
        val expiresIn = answer["expires_in"]?.jsonPrimitive?.longOrNull ?: DEFAULT_EXPIRES_IN
        if (access.isNullOrBlank() || refresh.isNullOrBlank()) {
            TokenResult.Failed("the idp's token answer carries no access_token or refresh_token")
        } else {
            TokenResult.Issued(Tokens(access, expiresIn, refresh))
        }
    } catch (e: Exception) {
        TokenResult.Failed("the idp's token answer is not JSON")
    }

    private fun refused(text: String, code: Int): TokenResult {
        val answer = try {
            json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            return TokenResult.Failed("the idp's token endpoint answered HTTP $code")
        }
        val error = answer["error"]?.jsonPrimitive?.content ?: return TokenResult.Failed("the idp's token endpoint answered HTTP $code")
        val description = answer["error_description"]?.jsonPrimitive?.content
        return if (error == "invalid_grant") TokenResult.InvalidGrant(description) else TokenResult.Refused(error, description)
    }

    private companion object {
        /** The idp's public-client access token lifetime, should an answer leave it out. */
        const val DEFAULT_EXPIRES_IN = 900L
    }
}
