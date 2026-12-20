package eu.wohlben.qits.landing.enroll

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A secret sealed by a [KeyWrapper]: the AES-GCM [iv] and the [ciphertext] with its tag. */
class Sealed(val iv: ByteArray, val ciphertext: ByteArray)

/**
 * Seals and opens small secrets (the WireGuard private key). The real one keeps its key in the
 * Android Keystore; the JVM tests hand the store a fake.
 */
interface KeyWrapper {
    fun seal(plain: ByteArray): Sealed

    /** Throws when [sealed] was not sealed by this wrapper's key (or the key is gone). */
    fun open(sealed: Sealed): ByteArray
}

/**
 * AES-256-GCM under a key that lives in the Android Keystore and never leaves it: generated there
 * on first use, non-exportable, usable without user authentication (the tunnel comes up whenever
 * the app is in front). The Keystore picks every IV.
 *
 * Android Keystore cannot hold an X25519 key wireguard-go can use, so the private key is wrapped
 * with this key instead (epic qits-2397, "Sign-in and enrollment").
 */
class AndroidKeystoreWrapper(private val alias: String = ALIAS) : KeyWrapper {
    override fun seal(plain: ByteArray): Sealed {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return Sealed(iv = cipher.iv, ciphertext = cipher.doFinal(plain))
    }

    override fun open(sealed: Sealed): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, existingKey() ?: error("the Keystore holds no key '$alias'"), GCMParameterSpec(TAG_BITS, sealed.iv))
        return cipher.doFinal(sealed.ciphertext)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun existingKey(): SecretKey? = (keyStore().getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey

    @Synchronized
    private fun key(): SecretKey = existingKey() ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
        init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        generateKey()
    }

    companion object {
        /** The Keystore alias of the enrollment's wrapping key. */
        const val ALIAS = "qits-enrollment-wrap"
        private const val PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
    }
}
