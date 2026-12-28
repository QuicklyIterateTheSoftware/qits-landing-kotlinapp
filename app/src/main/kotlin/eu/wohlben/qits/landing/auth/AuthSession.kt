package eu.wohlben.qits.landing.auth

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/** Whether a person is signed in on the phone, for the home pane. */
sealed interface SessionState {
    /** Not read yet ([AuthSession.restore] has not run). */
    data object Loading : SessionState

    /** No session. [expired]: the idp ended it (`invalid_grant`: spent, expired, or the peer revoked). */
    data class SignedOut(val expired: Boolean = false) : SessionState

    data object SignedIn : SessionState
}

/** A call that needs a bearer, while nobody is signed in. */
class NotSignedInException : IOException("nobody is signed in")

/**
 * The signed-in session: the access token in memory only, the rotating refresh token sealed in
 * [store]. Every method is blocking and synchronized, so two calls never spend one refresh token
 * (the idp revokes the whole family when one is reused): call them off the main thread.
 *
 * Only `invalid_grant` ends the session: the tokens are dropped and [state] says
 * [SessionState.SignedOut] with `expired`, which shows sign-in again. Any other refusal of a
 * refresh is treated as transient and keeps the session, so a hiccup at the idp never costs a
 * login. Neither token is ever logged.
 */
class AuthSession(
    private val tokens: TokenClient,
    private val store: SessionStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow<SessionState>(SessionState.Loading)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    /** A token call waits for the idp's answer, or its refresh token is not saved yet. */
    private val asking = MutableStateFlow(false)

    private var access: String? = null
    private var accessExpiresAt = 0L
    private var refreshToken: String? = null

    /** Whether a refresh token is held (the access token may still need renewing). */
    val isSignedIn: Boolean get() = _state.value == SessionState.SignedIn

    /** Reads the sealed refresh token: call once at start, off the main thread. */
    @Synchronized
    fun restore() {
        refreshToken = store.load()
        _state.value = if (refreshToken != null) SessionState.SignedIn else SessionState.SignedOut()
    }

    /** Exchanges a sign-in's code; on success the person is signed in. */
    @Synchronized
    fun complete(code: String, verifier: String): TokenResult {
        return ask({ exchange(code, verifier) }) { result ->
            if (result is TokenResult.Issued) {
                accept(result.tokens)
                log("session: signed in")
            }
            result
        }
    }

    private fun <T> ask(call: TokenClient.() -> TokenResult, then: (TokenResult) -> T): T {
        asking.value = true
        try {
            return then(tokens.call())
        } finally {
            asking.value = false
        }
    }

    /**
     * A valid access token: the one in memory, or a fresh one from the refresh token. Null when
     * nobody is signed in (or the idp just ended the session with `invalid_grant`); throws
     * [IOException] when the idp cannot be asked or refuses the refresh for any other reason, and
     * the session stays.
     */
    @Synchronized
    fun accessToken(): String? {
        if (_state.value == SessionState.Loading) restore()
        val current = access
        if (current != null && clock() < accessExpiresAt) return current
        return renewLocked()
    }

    /**
     * A call with [rejected] answered 401: a fresh access token, unless another call renewed it in
     * the meantime (then that one). Null when the session ended (`invalid_grant`); throws
     * [IOException] when the idp cannot be asked or refuses the refresh for any other reason.
     */
    @Synchronized
    fun renewAfterRejection(rejected: String): String? {
        val current = access
        if (current != null && current != rejected && clock() < accessExpiresAt) return current
        return renewLocked()
    }

    /**
     * Returns once no token call is in flight. Every token call holds the same monitor, and a
     * finished call has already saved its refresh token. The self-update calls it right before it
     * hands the APK to the installer, which kills the process, so a rotation the idp has committed
     * is never lost on the way to session.json.
     */
    @Synchronized
    fun awaitIdle() {
    }

    /**
     * Returns once the token call that is in flight has its answer. Unlike [awaitIdle] it can be given up, and calls
     * that only wait for their turn do not count.
     */
    suspend fun awaitAnswer() {
        asking.first { !it }
    }

    /**
     * Runs [block] while no token call is in flight, and lets none begin before it is done. The switch to
     * another tunnel needs it: a refresh whose answer is lost with the old tunnel leaves the phone with a
     * spent token, and the idp ends the sign-in when that is used again.
     */
    @Synchronized
    fun <T> whileIdle(block: () -> T): T = block()

    /** Drops both tokens: sign out, or the idp ended the session ([expired]). */
    @Synchronized
    fun signOut(expired: Boolean = false) {
        access = null
        accessExpiresAt = 0
        refreshToken = null
        store.clear()
        _state.value = SessionState.SignedOut(expired)
    }

    private fun renewLocked(): String? {
        val refresh = refreshToken ?: return null
        return ask({ refresh(refresh) }) { result -> renewed(result) }
    }

    private fun renewed(result: TokenResult): String? {
        return when (result) {
            is TokenResult.Issued -> {
                accept(result.tokens)
                access
            }
            is TokenResult.InvalidGrant -> {
                log("session: the idp ended the session (invalid_grant); sign in again")
                signOut(expired = true)
                null
            }
            is TokenResult.Refused -> {
                // Not invalid_grant: the refresh token may still be good, so the session stays.
                log("session: the refresh was refused (${result.error}); keeping the session")
                throw IOException("the session cannot be renewed: the idp refused the refresh (${result.error})")
            }
            TokenResult.Forbidden -> throw IOException("the session cannot be renewed: the idp answered HTTP 403")
            is TokenResult.Failed -> throw IOException("the session cannot be renewed: ${result.reason}")
        }
    }

    private fun accept(issued: Tokens) {
        access = issued.accessToken
        // Renewed a little early, so a token never expires on its way to the service.
        accessExpiresAt = clock() + (issued.expiresInSeconds - EARLY_SECONDS).coerceAtLeast(0) * 1000
        refreshToken = issued.refreshToken
        try {
            store.save(issued.refreshToken)
        } catch (e: Exception) {
            // Kept in memory for this process; the next start signs in again.
            log("session: the refresh token cannot be stored (${e.javaClass.simpleName})")
        }
        _state.value = SessionState.SignedIn
    }

    private companion object {
        const val EARLY_SECONDS = 30L
    }
}

/**
 * Adds the session's bearer to every call of the client it is on, and on a 401 renews the access
 * token once and tries again. Without a session the call fails with [NotSignedInException] before
 * it leaves the phone.
 */
class BearerInterceptor(private val session: AuthSession) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val token = session.accessToken() ?: throw NotSignedInException()
        val response = chain.proceed(request.withBearer(token))
        if (response.code != 401) return response
        val renewed = try {
            session.renewAfterRejection(token)
        } catch (e: IOException) {
            null
        } ?: return response
        response.close()
        return chain.proceed(request.withBearer(renewed))
    }

    private fun Request.withBearer(token: String): Request = newBuilder().header("Authorization", "Bearer $token").build()
}
