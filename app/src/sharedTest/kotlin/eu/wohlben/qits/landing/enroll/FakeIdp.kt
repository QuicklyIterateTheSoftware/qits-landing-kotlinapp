package eu.wohlben.qits.landing.enroll

import eu.wohlben.qits.integrations.android.update.ApkStore
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress

/** The idp over TLS under every name of the platform `wohlben.eu`, on a port of its own as the public host has. */
class FakeIdp : AutoCloseable {
    private val certificate = HeldCertificate.Builder().addSubjectAlternativeName("*.qits.${Fixtures.DOMAIN}")
        .addSubjectAlternativeName("qits.public.${Fixtures.DOMAIN}").build()
    private val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
    val server = MockWebServer().apply {
        useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory())
        protocols = listOf(Protocol.HTTP_1_1)
        start(LOOPBACK, 0)
    }

    /** Trusts the certificate and finds every name here. */
    val client: OkHttpClient = OkHttpClient.Builder()
        .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(LOOPBACK)
        })
        .build()

    /** The app's client for the join. */
    val direct: OkHttpClient = ApkStore.directClient(client)

    /** The link as the idp gives it out, public. */
    fun link(token: String = Fixtures.TOKEN) =
        "https://qits.public.${Fixtures.DOMAIN}:${server.port}/connect/?k=${Fixtures.KEY}#t=$token"

    fun answer(code: Int, body: String, headers: Map<String, String> = emptyMap()) = server.enqueue(
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body)
            .apply { headers.forEach { (name, value) -> addHeader(name, value) } }.build(),
    )

    override fun close() = server.close()

    private companion object {
        /** By its address: the loopback address of Android is ::1. */
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
