package eu.wohlben.qits.landing.enroll

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.PactDslJsonBody
import au.com.dius.pact.consumer.dsl.PactDslJsonRootValue
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.V4Pact
import au.com.dius.pact.core.model.annotations.Pact
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * The tunnel refresh's `getPeerTunnel` on qits-network-access, written to
 * `pacts/qits-landing-kotlinapp_qits-network-access-service.json`. State and answer are the golden
 * master `a-device-peer-behind-a-gateway-that-routes-the-overlay/getPeerTunnel.json` (the one with
 * `routedCidrs`, which the tunnel core routes). The app makes this call only with a signed-in
 * bearer, which sign-in (qits-4201) will supply; like the CLI's row, the pact leaves the
 * Authorization header out (the provider's verification signs its own caller in), and
 * TunnelRefresherTest holds that the bearer is sent.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = PeerTunnelPactTest.PROVIDER, pactVersion = PactSpecVersion.V4)
class PeerTunnelPactTest {
    companion object {
        const val PROVIDER = "qits-network-access-service"
        const val STATE = "a device peer behind a gateway that routes the overlay"
    }

    @Pact(consumer = CONSUMER)
    fun getPeerTunnel(builder: PactDslWithProvider): V4Pact = builder
        .given(STATE, mapOf("peerId" to Fixtures.PEER_ID))
        .uponReceiving("refresh the tunnel: getPeerTunnel")
        .method("GET")
        .pathFromProviderState("/network-access/api/peers/\${peerId}/tunnel", "/network-access/api/peers/${Fixtures.PEER_ID}/tunnel")
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            PactDslJsonBody()
                .uuid("peerId", Fixtures.PEER_ID)
                .stringType("tunnelIp", "100.96.0.10")
                .`object`("edge")
                .stringType("publicKey", "AAAARgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc=")
                .stringType("publicAddress", "46.224.171.33")
                .integerType("listenPort", 47812)
                .stringType("dnsAddress", "100.96.0.1")
                .stringType("tunnelCidr", "100.96.0.0/24")
                .integerType("mtu", 1380)
                .stringType("domain", "wohlben.eu")
                .minArrayLike("routedCidrs", 0, PactDslJsonRootValue.stringType("10.231.0.0/20"), 1)
                .closeObject()!!,
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "getPeerTunnel", mapOf("kind" to "event", "event" to "onStart"))

    @Test
    fun `the peer's tunnel is one the core takes`(server: MockServer) = runBlocking {
        val client = PeerTunnelClient(OkHttpClient(), "${server.getUrl()}/".toHttpUrl())

        val result = client.tunnel(Fixtures.PEER_ID, "access-token")

        val tunnel = assertInstanceOf(PeerTunnelResult.Tunnel::class.java, result)
        assertTrue(tunnel.tunnelJson.contains("routedCidrs"))
    }
}
