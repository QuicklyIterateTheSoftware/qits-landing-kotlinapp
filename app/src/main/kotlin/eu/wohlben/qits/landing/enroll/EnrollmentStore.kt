package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.tunnel.TunnelCredentials
import eu.wohlben.qits.landing.tunnel.TunnelCredentialsSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/**
 * What enrollment leaves on the phone: the peer, its tunnel JSON and its WireGuard private key, and the
 * token of the [invitation] it joined with until the person has registered.
 */
data class Enrollment(
    val peerId: String,
    val name: String,
    val tunnelJson: String,
    val privateKey: String,
    val invitation: String? = null,
) {
    override fun toString(): String = "Enrollment(peerId=$peerId, name=$name, privateKey=<redacted>)"
}

/**
 * The enrollment in app-private storage, one JSON file: the peer id, its name, the tunnel JSON, and
 * the private key sealed by [wrapper] (its IV and ciphertext, base64). An invitation's token is sealed
 * the same way: it is worth an account. The plain key and token exist only in memory. Writes go to a temporary file renamed over the old one, so a crash leaves either.
 *
 * It is the tunnel's [TunnelCredentialsSource]: [current] opens the key on every start, off the
 * main thread.
 */
class EnrollmentStore(private val file: File, private val wrapper: KeyWrapper, private val log: (String) -> Unit = {}) :
    TunnelCredentialsSource {

    @Serializable
    private data class Stored(
        val version: Int = 1,
        val peerId: String,
        val name: String,
        val tunnelJson: String,
        val iv: String,
        val ciphertext: String,
        // Absent in a file of a release before qits-5480.
        val invitationIv: String? = null,
        val invitationCiphertext: String? = null,
    )

    /** The key pair of an unanswered join. The token is known by its hash: nothing needs it again. */
    @Serializable
    private data class Joining(val tokenHash: String, val privateKey: String, val publicKey: String)

    @Serializable
    private data class SealedJoining(val iv: String, val ciphertext: String)

    /** Beside [file], whose presence says that the phone is enrolled. */
    private val joiningFile = File(file.parentFile, "joining.json")

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Synchronized
    fun save(enrollment: Enrollment) {
        val sealed = wrapper.seal(enrollment.privateKey.toByteArray(Charsets.UTF_8))
        val invitation = enrollment.invitation?.let { wrapper.seal(it.toByteArray(Charsets.UTF_8)) }
        write(
            Stored(
                peerId = enrollment.peerId,
                name = enrollment.name,
                tunnelJson = enrollment.tunnelJson,
                iv = B64.encodeToString(sealed.iv),
                ciphertext = B64.encodeToString(sealed.ciphertext),
                invitationIv = invitation?.let { B64.encodeToString(it.iv) },
                invitationCiphertext = invitation?.let { B64.encodeToString(it.ciphertext) },
            ),
        )
    }

    /**
     * Replaces the stored tunnel JSON (a refresh); the key stays as it is. True when it changed,
     * false when it was the same JSON (in any key order) or nothing is enrolled.
     */
    @Synchronized
    fun updateTunnel(tunnelJson: String): Boolean {
        val stored = read() ?: return false
        if (sameJson(stored.tunnelJson, tunnelJson)) return false
        write(stored.copy(tunnelJson = tunnelJson))
        return true
    }

    /** Forgets the invitation's token, once it is used or no longer needed. */
    @Synchronized
    fun clearInvitation() {
        val stored = read() ?: return
        if (stored.invitationCiphertext != null) write(stored.copy(invitationIv = null, invitationCiphertext = null))
    }

    /**
     * Keeps [pair] for the join with [token], sealed, until its answer: the token belongs to the first
     * key that asks. The last few links have theirs side by side, so trying another one loses none.
     */
    @Synchronized
    fun saveJoining(token: String, pair: WireGuardKeyPair) =
        writeJoining((readJoining() + Joining(hash(token), pair.privateKey, pair.publicKey)).takeLast(MAX_JOINING))

    /** The key pair that asked with [token] and got no answer, or null. */
    @Synchronized
    fun joining(token: String): WireGuardKeyPair? =
        readJoining().find { it.tokenHash == hash(token) }?.let { WireGuardKeyPair(it.privateKey, it.publicKey) }

    /** Forgets the key pair of [token], which joins nothing any more. */
    @Synchronized
    fun dropJoining(token: String) = writeJoining(readJoining().filter { it.tokenHash != hash(token) })

    /** Forgets them all: the phone is connected. */
    @Synchronized
    fun clearJoining() {
        joiningFile.delete()
    }

    private fun readJoining(): List<Joining> {
        if (!joiningFile.isFile) return emptyList()
        return try {
            val sealed = json.decodeFromString<SealedJoining>(joiningFile.readText())
            val opened = wrapper.open(Sealed(B64D.decode(sealed.iv), B64D.decode(sealed.ciphertext)))
            json.decodeFromString<List<Joining>>(String(opened, Charsets.UTF_8))
        } catch (e: Exception) {
            log("enrollment: the keys of the last attempts cannot be opened (${e.javaClass.simpleName})")
            emptyList()
        }
    }

    private fun writeJoining(joining: List<Joining>) {
        if (joining.isEmpty()) return clearJoining()
        val sealed = wrapper.seal(json.encodeToString(joining).toByteArray(Charsets.UTF_8))
        val stored = SealedJoining(B64.encodeToString(sealed.iv), B64.encodeToString(sealed.ciphertext))
        write(joiningFile, json.encodeToString(SealedJoining.serializer(), stored))
    }

    private fun hash(token: String): String =
        B64.encodeToString(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)))

    /** Whether an enrollment is stored, without opening its key. */
    val isEnrolled: Boolean get() = file.isFile

    /** The peer id of the stored enrollment, without opening its key. */
    @Synchronized
    fun peerId(): String? = read()?.peerId

    /**
     * The stored enrollment with its key opened, or null when there is none or it cannot be read
     * (a corrupt file, or a Keystore key that is gone): then the phone needs enrolling again.
     */
    @Synchronized
    fun load(): Enrollment? {
        val stored = read() ?: return null
        return try {
            fun open(iv: String, ciphertext: String) =
                String(wrapper.open(Sealed(B64D.decode(iv), B64D.decode(ciphertext))), Charsets.UTF_8)
            val invitation = stored.invitationIv?.let { iv -> stored.invitationCiphertext?.let { open(iv, it) } }
            Enrollment(stored.peerId, stored.name, stored.tunnelJson, open(stored.iv, stored.ciphertext), invitation)
        } catch (e: Exception) {
            log("enrollment: the stored key cannot be opened (${e.javaClass.simpleName}); enroll again")
            null
        }
    }

    @Synchronized
    fun clear() {
        file.delete()
    }

    override fun current(): TunnelCredentials? = load()?.let { TunnelCredentials(it.tunnelJson, it.privateKey) }

    private fun read(): Stored? {
        if (!file.isFile) return null
        return try {
            json.decodeFromString<Stored>(file.readText())
        } catch (e: Exception) {
            log("enrollment: ${file.name} is unreadable (${e.javaClass.simpleName}); enroll again")
            null
        }
    }

    /** The same JSON whatever the key order (the redeem and network-access order the edge differently). */
    private fun sameJson(a: String, b: String): Boolean = a == b || try {
        json.parseToJsonElement(a) == json.parseToJsonElement(b)
    } catch (e: Exception) {
        false
    }

    private fun write(stored: Stored) = write(file, json.encodeToString(Stored.serializer(), stored))

    private fun write(target: File, text: String) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(text)
        if (!temp.renameTo(target)) {
            temp.delete()
            error("cannot write ${target.name}")
        }
    }

    private companion object {
        /** How many unanswered links keep their key pair. */
        const val MAX_JOINING = 5

        val B64: Base64.Encoder = Base64.getEncoder()
        val B64D: Base64.Decoder = Base64.getDecoder()
    }
}
