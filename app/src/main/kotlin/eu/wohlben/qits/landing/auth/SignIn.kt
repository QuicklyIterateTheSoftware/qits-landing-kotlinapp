package eu.wohlben.qits.landing.auth

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

/** Where a sign-in stands, for the screen. */
sealed interface SignInState {
    data object Idle : SignInState

    /** The WebView shows [request]'s URL, through the tunnel. */
    data class InProgress(val request: SignInRequest) : SignInState

    /** [request]'s callback came; its code is being exchanged. */
    data class Exchanging(val request: SignInRequest) : SignInState

    /** The last attempt failed; the home pane shows why and offers sign-in again. */
    data class Failed(val reason: String) : SignInState

    /**
     * The idp refused this phone (403) or does not answer it: its invitation may have ended, or it was
     * removed. Silence is also what a phone without a network sees, so the person decides.
     */
    data object CutOff : SignInState
}

/**
 * One sign-in at a time (epic qits-2397, "Sign-in and enrollment", step 4): [begin] makes the
 * PKCE request bound to the enrolled peer, the WebView hands every URL it is about to load to
 * [onNavigation], and the callback's code is exchanged through [session] on [scope].
 */
class SignIn(
    private val session: AuthSession,
    private val authorize: HttpUrl,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow<SignInState>(SignInState.Idle)
    val state: StateFlow<SignInState> = _state.asStateFlow()

    /** With the token of an [invitation], the person makes their account first. */
    fun begin(peerId: String, invitation: String? = null) {
        _state.value = SignInState.InProgress(SignInRequest.create(authorize, peerId, invitation))
    }

    fun cancel() {
        _state.value = SignInState.Idle
    }

    /** The page itself could not be loaded, over a running tunnel: [status] is its HTTP status, null without an answer. */
    fun onPageFailed(status: Int?) {
        val inProgress = _state.value as? SignInState.InProgress ?: return
        if ((status == null || status == 403) && _state.compareAndSet(inProgress, SignInState.CutOff)) {
            log("sign-in: the page answered ${status ?: "nothing"}")
        }
    }

    /**
     * The WebView is about to load [url]: true when it is the redirect, which the WebView must not
     * load (it is handled here, once); false for every other URL.
     */
    fun onNavigation(url: String): Boolean {
        if (!Callback.isCallback(url)) return false
        // The WebView may report one redirect twice (navigation and request, on two threads):
        // only the first moves the attempt on.
        val inProgress = _state.value as? SignInState.InProgress ?: return true
        val callback = Callback.parse(url, inProgress.request.state)
        val next = when (callback) {
            is Callback.Code -> SignInState.Exchanging(inProgress.request)
            is Callback.Error -> SignInState.Failed(callback.description ?: callback.error)
            Callback.WrongState -> SignInState.Failed("the sign-in answered for another attempt")
            Callback.Malformed -> SignInState.Failed("the sign-in answered neither a code nor an error")
            Callback.NotCallback -> return false
        }
        if (!_state.compareAndSet(inProgress, next)) return true
        if (callback is Callback.Code) {
            scope.launch { _state.value = exchange(callback.code, inProgress.request.verifier) }
        } else {
            log("sign-in: the callback was not a code: $next")
        }
        return true
    }

    internal suspend fun exchange(code: String, verifier: String): SignInState = withContext(Dispatchers.IO) {
        when (val result = session.complete(code, verifier)) {
            is TokenResult.Issued -> SignInState.Idle
            is TokenResult.InvalidGrant -> SignInState.Failed(result.description ?: "the sign-in code was refused")
            is TokenResult.Refused -> SignInState.Failed(result.description ?: result.error)
            TokenResult.Forbidden -> SignInState.CutOff
            is TokenResult.Failed -> {
                log("sign-in: the code exchange failed: ${result.reason}")
                SignInState.Failed(result.reason)
            }
        }
    }
}
