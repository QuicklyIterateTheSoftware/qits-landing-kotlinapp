package eu.wohlben.qits.landing.auth

import eu.wohlben.qits.landing.enroll.KeyWrapper
import eu.wohlben.qits.landing.enroll.Sealed
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Base64

/**
 * The signed-in session on the phone: only the rotating refresh token, sealed by [wrapper] (a
 * Keystore key of its own, alias `qits-session-wrap`), in one JSON file in `noBackupFilesDir`. The
 * access token is never stored; it lives in memory. Writes go to a temporary file renamed over the
 * old one, so a crash leaves either.
 */
class SessionStore(private val file: File, private val wrapper: KeyWrapper, private val log: (String) -> Unit = {}) {
    @Serializable
    private data class Stored(val version: Int = 1, val iv: String, val ciphertext: String)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Synchronized
    fun save(refreshToken: String) {
        val sealed = wrapper.seal(refreshToken.toByteArray(Charsets.UTF_8))
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(json.encodeToString(Stored.serializer(), Stored(iv = B64.encodeToString(sealed.iv), ciphertext = B64.encodeToString(sealed.ciphertext))))
        if (!temp.renameTo(file)) {
            temp.delete()
            error("cannot write ${file.name}")
        }
    }

    /** The refresh token, or null when none is stored or it cannot be opened (then: sign in again). */
    @Synchronized
    fun load(): String? {
        if (!file.isFile) return null
        return try {
            val stored = json.decodeFromString(Stored.serializer(), file.readText())
            String(wrapper.open(Sealed(B64D.decode(stored.iv), B64D.decode(stored.ciphertext))), Charsets.UTF_8)
        } catch (e: Exception) {
            log("session: ${file.name} cannot be opened (${e.javaClass.simpleName}); sign in again")
            null
        }
    }

    @Synchronized
    fun clear() {
        file.delete()
    }

    private companion object {
        val B64: Base64.Encoder = Base64.getEncoder()
        val B64D: Base64.Decoder = Base64.getDecoder()
    }
}
