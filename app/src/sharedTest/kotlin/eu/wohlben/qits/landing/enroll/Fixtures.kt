package eu.wohlben.qits.landing.enroll

import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The golden masters' shapes (qits-idp `an-open-invitation-that-connects-a-device`, network-access's tunnel). */
object Fixtures {
    const val DOMAIN = "wohlben.eu"

    /** A download key (qits-5197): a test vector, not a live one. */
    const val KEY = "qk1.N9SmIXoRhTA.ICEiIyQlJicoKSorLC0uLwAAAABpVwqA.z7N-XkQ83kZMYfXvAJk332muHrSlpeazBCSTiXUW_Nzc2oXiUSityydAbOEoi4KlElUYRgph8c9jSmyxNxyhDw"

    /** The token of a link: the key, and the secret that only the idp checks. */
    const val TOKEN = "qits_idp_$KEY~AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    const val PUBLIC_KEY = "AAAABgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc="
    const val PRIVATE_KEY = "cHJpdmF0ZS1rZXktZm9yLXRlc3RzLW9ubHktMzJieXQ="
    const val PEER_ID = "00000000-0000-4000-8000-000000000001"

    val EDGE = """
        {"dnsAddress":"100.96.0.1","domain":"wohlben.eu","listenPort":47812,"mtu":1380,
         "publicAddress":"46.224.171.33","publicKey":"AAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc=",
         "routedCidrs":["10.231.0.0/20"],"tunnelCidr":"100.96.0.0/24"}
    """.trimIndent()

    /** The join's 201, with a key the app does not know; [step] is what the person does next. */
    fun connected(step: String = "sign-in", network: String = "qits-private") = """
        {"connection":{"network":"$network","id":"$PEER_ID","address":"100.96.0.10","addressRange":"100.96.0.0/24",
          "dns":"100.96.0.1","domain":"wohlben.eu","mtu":1380,
          "server":{"publicKey":"AAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc=","endpoint":"46.224.171.33:47812",
            "allowedIps":["100.96.0.1/32","10.231.0.0/20"]}},
         "next":{"step":"$step","url":"https://elsewhere.example/"},"later":true}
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

    /** The nodes' `getDeviceConnection` (golden master `an-entrance-for-devices-asked-by-the-person`), of this phone. */
    fun nodesConnection(node: String = "platform", domain: String = DOMAIN) = """
        {"device":"$PEER_ID","address":"100.99.0.1","addressRange":"100.99.0.0/24","dns":"10.231.0.1","domain":"$domain",
         "mtu":1280,"publicKey":"AAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc=",
         "endpoint":"public.$node.nodes.$domain:27812","allowedIps":["10.231.0.0/16"],"config":"# unused"}
    """.trimIndent()

    /** [nodesConnection] as the tunnel core takes it. */
    fun nodesTunnel(node: String = "platform", domain: String = DOMAIN) = """
        {"peerId":"$PEER_ID","tunnelIp":"100.99.0.1","edge":{"publicKey":"AAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc=",
         "publicAddress":"public.$node.nodes.$domain","listenPort":27812,"dnsAddress":"10.231.0.1","tunnelCidr":"100.99.0.0/24",
         "mtu":1280,"domain":"$domain","routedCidrs":["10.231.0.0/16"]}}
    """.trimIndent()

    /** The nodes' `getDevice`, of this phone. */
    fun device(removed: Boolean = false) = """
        {"id":"$PEER_ID","owner":"operator","name":"pixel-8","publicKey":"$PUBLIC_KEY","address":"100.99.0.1","managed":true,
         "createdAt":"2026-01-01T00:00:00Z","createdBy":"operator","lastSeenAt":null,
         "removedAt":${if (removed) "\"2026-01-01T00:00:00Z\"" else "null"},"removedBy":null,"removedReason":null}
    """.trimIndent()

    /** The nodes' `getDeviceEntrance`. */
    fun entrance(open: Boolean = true) =
        if (open) {
            """{"node":{"id":"n","target":"platform"},"endpoint":"public.platform.nodes.wohlben.eu:27812","publicKey":"k","setAt":"2026-01-01T00:00:00Z","setBy":"operator","problem":null}"""
        } else {
            """{"node":null,"endpoint":null,"publicKey":null,"setAt":null,"setBy":null,"problem":null}"""
        }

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
