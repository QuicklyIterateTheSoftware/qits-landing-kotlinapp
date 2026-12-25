package eu.wohlben.qits.landing.enroll

import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The golden masters' shapes (qits-onboarding `an-active-device-token-to-redeem`, network-access's tunnel). */
object Fixtures {
    const val TOKEN = "qits_onb_d_AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    /**
     * A token with its download key (qits-5197), from qits-onboarding's golden masters of that
     * ticket: `qits_onb_d_<key>~<secret>`. The key is a test vector, not a live one.
     */
    const val KEYED_TOKEN = "qits_onb_d_qk1.N9SmIXoRhTA.ICEiIyQlJicoKSorLC0uLwAAAABpVwqA.z7N-XkQ83kZMYfXvAJk332muHrSlpeazBCSTiXUW_Nzc2oXiUSityydAbOEoi4KlElUYRgph8c9jSmyxNxyhDw~AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    /** [KEYED_TOKEN]'s download key. */
    const val KEY = "qk1.N9SmIXoRhTA.ICEiIyQlJicoKSorLC0uLwAAAABpVwqA.z7N-XkQ83kZMYfXvAJk332muHrSlpeazBCSTiXUW_Nzc2oXiUSityydAbOEoi4KlElUYRgph8c9jSmyxNxyhDw"

    const val PUBLIC_KEY = "AAAABgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc="
    const val PRIVATE_KEY = "cHJpdmF0ZS1rZXktZm9yLXRlc3RzLW9ubHktMzJieXQ="
    const val PEER_ID = "00000000-0000-4000-8000-000000000001"

    val EDGE = """
        {"dnsAddress":"100.96.0.1","domain":"wohlben.eu","listenPort":47812,"mtu":1380,
         "publicAddress":"46.224.171.33","publicKey":"AAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc=",
         "routedCidrs":["10.231.0.0/20"],"tunnelCidr":"100.96.0.0/24"}
    """.trimIndent()

    /** The redeem's 201, with a key the app does not know. */
    val REDEEMED = """
        {"kind":"DEVICE","peerId":"$PEER_ID","tunnelIp":"100.96.0.10","edge":$EDGE,
         "next":{"idp":"https://idp.qits.example.test/idp"},"later":true}
    """.trimIndent()

    fun tunnel(publicAddress: String = "46.224.171.33") = """
        {"peerId":"$PEER_ID","tunnelIp":"100.96.0.10","edge":${EDGE.replace("46.224.171.33", publicAddress)}}
    """.trimIndent()

    /** The same tunnel as [tunnel], its keys in another order (network-access's own order). */
    fun tunnelReordered() = """
        {"edge":{"tunnelCidr":"100.96.0.0/24","routedCidrs":["10.231.0.0/20"],"publicKey":"AAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc=",
         "publicAddress":"46.224.171.33","mtu":1380,"listenPort":47812,"domain":"wohlben.eu","dnsAddress":"100.96.0.1"},
         "tunnelIp":"100.96.0.10","peerId":"$PEER_ID"}
    """.trimIndent()

    /** network-access's `getPeer` answer (golden master `a-device-peer-behind-a-gateway-that-routes-the-overlay`). */
    fun peer(status: String) = """
        {"id":"$PEER_ID","kind":"DEVICE","management":"CLIENT","name":"pixel-8","publicKey":"$PUBLIC_KEY",
         "tunnelIp":"100.96.0.10","ownerUserId":"operator","targetId":null,"status":"$status",
         "createdAt":"2026-01-01T00:00:00Z","createdBy":"operator","revokedAt":null,"revokedBy":null,
         "revokeReason":null,"configCurrent":true}
    """.trimIndent()

    val KEYS = KeyPairGenerator { WireGuardKeyPair(PRIVATE_KEY, PUBLIC_KEY) }
}

/** A [KeyWrapper] with a software AES-256-GCM key instead of the Keystore's. */
class FakeKeyWrapper : KeyWrapper {
    var key: SecretKey = newKey()
    var seals = 0

    override fun seal(plain: ByteArray): Sealed {
        seals++
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return Sealed(cipher.iv, cipher.doFinal(plain))
    }

    override fun open(sealed: Sealed): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed.iv))
        return cipher.doFinal(sealed.ciphertext)
    }

    companion object {
        fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }
}
