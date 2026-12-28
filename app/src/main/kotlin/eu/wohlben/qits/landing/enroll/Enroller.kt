package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.tunnel.Tunnel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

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

    /** Not enrolled: the pane shows the link's field. */
    data object NotEnrolled : EnrollState

    data object Enrolling : EnrollState

    /** The last attempt failed; the pane shows why and the field again. */
    data class Failed(val reason: EnrollFailure) : EnrollState

    /** [register]: it joined with an invitation, and the person makes their account next. */
    data class Enrolled(val peerId: String, val name: String, val register: Boolean = false) : EnrollState
}

/** Why an enrollment failed, each with its own message on the pane. */
sealed interface EnrollFailure {
    data object NoLink : EnrollFailure
    data object NotALink : EnrollFailure
    data class OtherPlatform(val host: String) : EnrollFailure
    data object BadName : EnrollFailure
    data object TokenRefused : EnrollFailure
    data object UsedByAnother : EnrollFailure
    data object Removed : EnrollFailure
    data object UnknownNetwork : EnrollFailure
    data object NameTaken : EnrollFailure
    data class TryAgain(val retryAfterSeconds: Long?) : EnrollFailure
    data class Refused(val detail: String) : EnrollFailure
    data class Error(val message: String) : EnrollFailure

    /** network-access revoked this phone's peer (or no longer knows it): enroll again. */
    data object PeerRevoked : EnrollFailure
}

/**
 * Connects the phone with the idp's link ([ConnectLink]) to the platform at [domain]: makes a key
 * pair, redeems the link's token with its public key and the name, seals the private key into [store],
 * and then tells the tunnel ([onEnrolled], the controller's `credentialsChanged`) so it comes up with
 * the new credentials. An invitation's token is kept, sealed too, until the person has registered with
 * it ([registered]). [revoked] undoes it when network-access no longer has the peer.
 * Neither the token nor the private key is ever logged.
 */
class Enroller(
    private val domain: String,
    private val keys: KeyPairGenerator,
    private val redeem: RedeemClient,
    private val store: EnrollmentStore,
    private val scope: CoroutineScope,
    private val onEnrolled: () -> Unit,
    private val onUnenrolled: () -> Unit = {},
    /** The phone gets another id: a sign-in with the old one must end. */
    private val onOtherPeer: () -> Unit = {},
    private val log: (String) -> Unit = {},
    private val wifi: () -> List<String> = { emptyList() },
) {
    private val _state = MutableStateFlow<EnrollState>(EnrollState.Loading)
    val state: StateFlow<EnrollState> = _state.asStateFlow()

    /** Reads what is stored: call once at start, off the main thread (it reads a file). */
    fun restore() {
        val stored = store.load()
        _state.value = if (stored != null) {
            EnrollState.Enrolled(stored.peerId, stored.name, register = stored.invitation != null)
        } else {
            EnrollState.NotEnrolled
        }
    }

    /** Somebody is signed in: the invitation is used, or not needed. Forgets it. */
    fun registered() {
        store.clearInvitation()
        _state.update { if (it is EnrollState.Enrolled) it.copy(register = false) else it }
    }

    /**
     * network-access revoked the peer (the tunnel refresh found it so): drops the enrollment, then
     * [onUnenrolled] (drop the session, take the tunnel down), and the pane shows the link's field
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

    private fun withinThePlatform(joined: RedeemResult.Enrolled): RedeemResult {
        val tunnel = Json.parseToJsonElement(joined.tunnelJson).jsonObject
        if (!TunnelJson.isOfNodes(tunnel, domain)) return RedeemResult.Failed("the connection leads out of $domain")
        val beside = TunnelJson.besideWifi(tunnel, wifi(), log)
            ?: return RedeemResult.Failed("this Wi-Fi uses the same addresses as $domain; try again without it")
        return joined.copy(tunnelJson = beside.toString())
    }

    internal suspend fun attempt(input: String, name: String): EnrollState {
        val link = when (val parsed = ConnectLink.parse(input, domain)) {
            is LinkInput.Link -> parsed
            is LinkInput.OtherPlatform -> return EnrollState.Failed(EnrollFailure.OtherPlatform(parsed.host))
            LinkInput.Invalid -> return EnrollState.Failed(EnrollFailure.NotALink)
            LinkInput.Empty -> return EnrollState.Failed(EnrollFailure.NoLink)
        }
        val peerName = name.trim()
        if (!DeviceName.isValid(peerName)) return EnrollState.Failed(EnrollFailure.BadName)
        return try {
            // The token belongs to the first key that asked: after a lost answer only the same pair gets
            // it again, also when Android ended the app meanwhile.
            val pair = withContext(Dispatchers.IO) {
                store.joining(link.token) ?: keys.generate().also { store.saveJoining(link.token, it) }
            }
            val result = redeem.redeem(link, pair.publicKey, peerName).let {
                if (it is RedeemResult.Enrolled && it.nodes) withinThePlatform(it) else it
            }
            when (result) {
                // Not on TokenRefused: the public host says that too while its page is closed, and the
                // token may still be this key's.
                RedeemResult.UsedByAnother, RedeemResult.Removed ->
                    withContext(Dispatchers.IO) { store.dropJoining(link.token) }
                else -> Unit
            }
            when (result) {
                is RedeemResult.Enrolled -> {
                    withContext(Dispatchers.IO) {
                        // First, so that no crash leaves the old session beside the new id.
                        if (store.peerId() != result.peerId) onOtherPeer()
                        store.save(
                            Enrollment(
                                result.peerId, peerName, result.tunnelJson, pair.privateKey,
                                invitation = link.token.takeIf { result.register },
                                nodesOnly = result.nodes,
                            ),
                        )
                        store.clearJoining()
                    }
                    log("enrollment: enrolled as peer ${result.peerId} ($peerName)")
                    onEnrolled()
                    EnrollState.Enrolled(result.peerId, peerName, result.register)
                }
                RedeemResult.TokenRefused -> EnrollState.Failed(EnrollFailure.TokenRefused)
                RedeemResult.UsedByAnother -> EnrollState.Failed(EnrollFailure.UsedByAnother)
                RedeemResult.Removed -> EnrollState.Failed(EnrollFailure.Removed)
                RedeemResult.UnknownNetwork -> EnrollState.Failed(EnrollFailure.UnknownNetwork)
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
