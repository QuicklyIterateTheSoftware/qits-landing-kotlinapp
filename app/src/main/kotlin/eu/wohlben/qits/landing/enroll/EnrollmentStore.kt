package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.landing.tunnel.TunnelCredentials
import eu.wohlben.qits.landing.tunnel.TunnelCredentialsSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Base64

/** What enrollment leaves on the phone: the peer, its tunnel JSON and its WireGuard private key. */
data class Enrollment(val peerId: String, val name: String, val tunnelJson: String, val privateKey: String) {
    override fun toString(): String = "Enrollment(peerId=$peerId, name=$name, privateKey=<redacted>)"
}

/**
 * The enrollment in app-private storage, one JSON file: the peer id, its name, the tunnel JSON, and
 * the private key sealed by [wrapper] (its IV and ciphertext, base64). The plain key exists only in
 * memory. Writes go to a temporary file renamed over the old one, so a crash leaves either.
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
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Synchronized
    fun save(enrollment: Enrollment) {
        val sealed = wrapper.seal(enrollment.privateKey.toByteArray(Charsets.UTF_8))
        write(
            Stored(
                peerId = enrollment.peerId,
                name = enrollment.name,
                tunnelJson = enrollment.tunnelJson,
                iv = B64.encodeToString(sealed.iv),
                ciphertext = B64.encodeToString(sealed.ciphertext),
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
            val key = wrapper.open(Sealed(B64D.decode(stored.iv), B64D.decode(stored.ciphertext)))
            Enrollment(stored.peerId, stored.name, stored.tunnelJson, String(key, Charsets.UTF_8))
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

    private fun write(stored: Stored) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(json.encodeToString(Stored.serializer(), stored))
        if (!temp.renameTo(file)) {
            temp.delete()
            error("cannot write ${file.name}")
        }
    }

    private companion object {
        val B64: Base64.Encoder = Base64.getEncoder()
        val B64D: Base64.Decoder = Base64.getDecoder()
    }
}
