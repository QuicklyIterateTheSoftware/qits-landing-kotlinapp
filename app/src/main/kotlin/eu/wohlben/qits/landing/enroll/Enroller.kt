package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.tunnel.Tunnel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A WireGuard key pair, base64. */
class WireGuardKeyPair(val privateKey: String, val publicKey: String) {
    override fun toString(): String = "WireGuardKeyPair(publicKey=$publicKey, privateKey=<redacted>)"
}

/** Makes WireGuard key pairs: the tunnel core's `GenerateKeyPair` in the app, a fake in the tests. */
fun interface KeyPairGenerator {
    fun generate(): WireGuardKeyPair
}

/** The tunnel core's X25519 key pair (`tunnel.GenerateKeyPair`). */
object GomobileKeyPairGenerator : KeyPairGenerator {
    override fun generate(): WireGuardKeyPair = Tunnel.generateKeyPair().let { WireGuardKeyPair(it.privateKey, it.publicKey) }
}

/** Where the enrollment stands, for the home pane. */
sealed interface EnrollState {
    /** Not read yet ([Enroller.restore] has not run): the pane shows neither the form nor a peer. */
    data object Loading : EnrollState

    /** Not enrolled: the pane shows the token field. */
    data object NotEnrolled : EnrollState

    data object Enrolling : EnrollState

    /** The last attempt failed; the pane shows why and the field again. */
    data class Failed(val reason: EnrollFailure) : EnrollState

    data class Enrolled(val peerId: String, val name: String) : EnrollState
}

/** Why an enrollment failed, each with its own message on the pane. */
sealed interface EnrollFailure {
    data object NoToken : EnrollFailure
    data object NotAToken : EnrollFailure
    data class WrongKind(val kind: TokenKind) : EnrollFailure
    data object BadName : EnrollFailure
    data object TokenRefused : EnrollFailure
    data object NameTaken : EnrollFailure
    data class TryAgain(val retryAfterSeconds: Long?) : EnrollFailure
    data class Refused(val detail: String) : EnrollFailure
    data class Error(val message: String) : EnrollFailure

    /** network-access revoked this phone's peer (or no longer knows it): enroll again. */
    data object PeerRevoked : EnrollFailure
}

/**
 * Enrolls the phone with a qits-onboarding device token: makes a key pair, redeems the token with
 * its public key and the name, seals the private key into [store], and then tells the tunnel
 * ([onEnrolled], the controller's `credentialsChanged`) so it comes up with the new credentials.
 * [revoked] undoes it when network-access no longer has the peer.
 * Neither the token nor the private key is ever logged.
 */
class Enroller(
    private val keys: KeyPairGenerator,
    private val redeem: RedeemClient,
    private val store: EnrollmentStore,
    private val scope: CoroutineScope,
    private val onEnrolled: () -> Unit,
    private val onUnenrolled: () -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow<EnrollState>(EnrollState.Loading)
    val state: StateFlow<EnrollState> = _state.asStateFlow()

    /** Reads what is stored: call once at start, off the main thread (it reads a file). */
    fun restore() {
        val stored = store.load()
        _state.value = if (stored != null) EnrollState.Enrolled(stored.peerId, stored.name) else EnrollState.NotEnrolled
    }

    /**
     * network-access revoked the peer (the tunnel refresh found it so): drops the enrollment, then
     * [onUnenrolled] (drop the session, take the tunnel down), and the pane shows the token field
     * with why.
     */
    fun revoked() {
        store.clear()
        onUnenrolled()
        _state.value = EnrollState.Failed(EnrollFailure.PeerRevoked)
    }

    /** The person gives this enrollment up, to enroll the phone again. */
    fun forget() {
        store.clear()
        onUnenrolled()
        _state.value = EnrollState.NotEnrolled
    }

    /** Starts an enrollment on [scope]; the pane follows [state]. */
    fun enroll(input: String, name: String) {
        if (_state.value == EnrollState.Enrolling) return
        _state.value = EnrollState.Enrolling
        scope.launch { _state.value = attempt(input, name) }
    }

    internal suspend fun attempt(input: String, name: String): EnrollState {
        val token = when (val parsed = EnrollmentToken.parse(input)) {
            is TokenInput.Device -> parsed.token
            is TokenInput.WrongKind -> return EnrollState.Failed(EnrollFailure.WrongKind(parsed.kind))
            TokenInput.Invalid -> return EnrollState.Failed(EnrollFailure.NotAToken)
            TokenInput.Empty -> return EnrollState.Failed(EnrollFailure.NoToken)
        }
        val peerName = name.trim()
        if (!DeviceName.isValid(peerName)) return EnrollState.Failed(EnrollFailure.BadName)
        return try {
            val pair = withContext(Dispatchers.Default) { keys.generate() }
            when (val result = redeem.redeem(token, pair.publicKey, peerName)) {
                is RedeemResult.Enrolled -> {
                    withContext(Dispatchers.IO) {
                        store.save(Enrollment(result.peerId, peerName, result.tunnelJson, pair.privateKey))
                    }
                    log("enrollment: enrolled as peer ${result.peerId} ($peerName)")
                    onEnrolled()
                    EnrollState.Enrolled(result.peerId, peerName)
                }
                RedeemResult.TokenRefused -> EnrollState.Failed(EnrollFailure.TokenRefused)
                RedeemResult.NameTaken -> EnrollState.Failed(EnrollFailure.NameTaken)
                is RedeemResult.TryAgain -> EnrollState.Failed(EnrollFailure.TryAgain(result.retryAfterSeconds))
                is RedeemResult.BadRequest -> EnrollState.Failed(EnrollFailure.Refused(result.detail))
                is RedeemResult.Failed -> {
                    log("enrollment: the redeem failed: ${result.reason}")
                    EnrollState.Failed(EnrollFailure.Error(result.reason))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("enrollment: failed: ${e.javaClass.simpleName}")
            EnrollState.Failed(EnrollFailure.Error(e.message ?: e.javaClass.simpleName))
        }
    }
}
