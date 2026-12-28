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
    /** It joined the network of the nodes, and was never in the old one. */
    val nodesOnly: Boolean = false,
) {
    override fun toString(): String = "Enrollment(peerId=$peerId, name=$name, privateKey=<redacted>)"
}

/** The way of an enrolled phone through the nodes (`nodes.json`). It holds no secret. */
@Serializable
data class NodesWay(
    /** The enrollment it belongs to. With another one the file is a leftover, and counts for nothing. */
    val peerId: String,
    /** The tunnel through the nodes, once they gave one. */
    val tunnelJson: String? = null,
    val inUse: Boolean = false,
    /** The nodes were asked to take the phone, and did not refuse. True also when their answer was lost. */
    val asked: Boolean = false,
    /** The nodes said that the phone was removed. Its key never gets in again. */
    val removed: Boolean = false,
    /** No try before this time (epoch milliseconds). */
    val notBefore: Long = 0,
    /** The way in use has not answered since then; null while it does. */
    val silentSince: Long? = null,
    /** A changed tunnel of the nodes that did not work, and until when it is left alone. */
    val refused: String? = null,
    val refusedUntil: Long = 0,
)

/**
 * The enrollment in app-private storage, one JSON file: the peer id, its name, the tunnel JSON, and
 * the private key sealed by [wrapper] (its IV and ciphertext, base64). An invitation's token is sealed
 * the same way: it is worth an account. The plain key and token exist only in memory. A crash while writing leaves
 * the old file or the new one ([SafeFiles]).
 *
 * **Two networks** (qits-5348). `enrollment.json` keeps the way through qits-network-access, and the one
 * through the nodes is beside it in `nodes.json` ([NodesWay]), which says which of them is in use. An app
 * from before does not know that file: it finds its enrollment as it left it. Once the old entry has ended,
 * `nodes.json` is the only way in, so there is a second copy of it, `nodes-copy.json`.
 *
 * It is the tunnel's [TunnelCredentialsSource]: [current] opens the key on every start, off the
 * main thread.
 */
class EnrollmentStore(
    private val file: File,
    private val wrapper: KeyWrapper,
    private val files: SafeFiles = SafeFiles(),
    private val log: (String) -> Unit = {},
) : TunnelCredentialsSource {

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

    private val nodesFile = File(file.parentFile, "nodes.json")
    private val nodesCopy = File(file.parentFile, "nodes-copy.json")

    /** The way through the nodes that could not be written, as on a full disk. It counts until the app ends. */
    private var unsaved: NodesWay? = null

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
        forgetNodes()
        if (enrollment.nodesOnly) {
            writeNodes(NodesWay(enrollment.peerId, enrollment.tunnelJson, inUse = true, asked = true))
        }
        write(
            Stored(
                peerId = enrollment.peerId,
                name = enrollment.name,
                tunnelJson = if (enrollment.nodesOnly) NODES_ONLY else enrollment.tunnelJson,
                iv = B64.encodeToString(sealed.iv),
                ciphertext = B64.encodeToString(sealed.ciphertext),
                invitationIv = invitation?.let { B64.encodeToString(it.iv) },
                invitationCiphertext = invitation?.let { B64.encodeToString(it.ciphertext) },
            ),
        )
    }

    /** The way through the nodes, or null while this enrollment has none. */
    @Synchronized
    fun nodesWay(): NodesWay? = read()?.let(::nodesOf)

    /** The tunnel through qits-network-access, or null when this enrollment has none. */
    @Synchronized
    fun oldTunnel(): String? = read()?.tunnelJson?.takeIf { it != NODES_ONLY }

    /**
     * Changes the way through the nodes. Nothing happens once [peerId] is not the enrollment any more. The change
     * counts also when it cannot be written: a phone with a full disk has to get off a dead way too. True when it
     * is written.
     */
    @Synchronized
    fun changeNodesWay(peerId: String, change: (NodesWay) -> NodesWay): Boolean {
        val stored = read()?.takeIf { it.peerId == peerId } ?: return false
        val before = nodesOf(stored)
        val after = change(before ?: NodesWay(peerId))
        if (after == before && unsaved == null) return true
        return try {
            writeNodes(after)
            unsaved = null
            true
        } catch (e: Exception) {
            log("enrollment: ${nodesFile.name} cannot be written (${e.javaClass.simpleName}); kept in memory")
            unsaved = after
            false
        }
    }

    private fun nodesOf(stored: Stored): NodesWay? =
        listOf({ unsaved }, { readNodes(nodesFile) }, { readNodes(nodesCopy) })
            .firstNotNullOfOrNull { read -> read()?.takeIf { it.peerId == stored.peerId } }

    private fun readNodes(from: File): NodesWay? {
        if (!from.isFile) return null
        return try {
            json.decodeFromString<NodesWay>(from.readText())
        } catch (e: Exception) {
            log("enrollment: ${from.name} is unreadable (${e.javaClass.simpleName})")
            null
        }
    }

    private fun writeNodes(way: NodesWay) {
        files.write(nodesFile, json.encodeToString(NodesWay.serializer(), way))
        // Each silence rewrites the file, but not the copy: that has only what the phone needs to get in.
        val copy = way.copy(silentSince = null)
        if (readNodes(nodesCopy) == copy) return
        try {
            files.write(nodesCopy, json.encodeToString(NodesWay.serializer(), copy))
        } catch (e: Exception) {
            log("enrollment: ${nodesCopy.name} cannot be written (${e.javaClass.simpleName})")
        }
    }

    private fun forgetNodes() {
        unsaved = null
        nodesFile.delete()
        nodesCopy.delete()
    }

    /**
     * Replaces the stored tunnel JSON of qits-network-access (a refresh); the key stays as it is. True when it
     * changed, false when it was the same JSON (in any key order) or nothing is enrolled.
     */
    @Synchronized
    fun updateTunnel(tunnelJson: String): Boolean {
        val stored = read() ?: return false
        if (stored.tunnelJson == NODES_ONLY || sameJson(stored.tunnelJson, tunnelJson)) return false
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
        files.write(joiningFile, json.encodeToString(SealedJoining.serializer(), stored))
    }

    private fun hash(token: String): String =
        B64.encodeToString(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)))

    /** Whether an enrollment is stored, without opening its key. */
    val isEnrolled: Boolean get() = file.isFile

    /** The peer id of the stored enrollment, without opening its key. */
    @Synchronized
    fun peerId(): String? = read()?.peerId

    /**
     * The stored enrollment with its key opened and the tunnel in use, or null when there is none or it cannot be read
     * (a corrupt file, or a Keystore key that is gone): then the phone needs enrolling again.
     */
    @Synchronized
    fun load(): Enrollment? {
        val stored = read() ?: return null
        return try {
            fun open(iv: String, ciphertext: String) =
                String(wrapper.open(Sealed(B64D.decode(iv), B64D.decode(ciphertext))), Charsets.UTF_8)
            val invitation = stored.invitationIv?.let { iv -> stored.invitationCiphertext?.let { open(iv, it) } }
            val tunnel = nodesOf(stored)?.takeIf { it.inUse }?.tunnelJson ?: stored.tunnelJson
            Enrollment(
                stored.peerId, stored.name, tunnel, open(stored.iv, stored.ciphertext), invitation,
                nodesOnly = stored.tunnelJson == NODES_ONLY,
            )
        } catch (e: Exception) {
            log("enrollment: the stored key cannot be opened (${e.javaClass.simpleName}); enroll again")
            null
        }
    }

    @Synchronized
    fun clear() {
        file.delete()
        forgetNodes()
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
    fun sameJson(a: String, b: String): Boolean = a == b || try {
        json.parseToJsonElement(a) == json.parseToJsonElement(b)
    } catch (e: Exception) {
        false
    }

    private fun write(stored: Stored) = files.write(file, json.encodeToString(Stored.serializer(), stored))

    private companion object {
        /**
         * The tunnel in the enrollment of a phone that was never in the old network. An app from before cannot
         * start it, and that is the point: with a tunnel it would ask qits-network-access, which does not
         * know the phone, and give the enrollment up.
         */
        const val NODES_ONLY = """{"network":"nodes"}"""

        /** How many unanswered links keep their key pair. */
        const val MAX_JOINING = 5

        val B64: Base64.Encoder = Base64.getEncoder()
        val B64D: Base64.Decoder = Base64.getDecoder()
    }
}
