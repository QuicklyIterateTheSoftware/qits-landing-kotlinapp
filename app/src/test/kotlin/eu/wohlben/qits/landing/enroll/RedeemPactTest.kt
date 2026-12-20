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
import eu.wohlben.qits.landing.update.ApkStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * What enrollment asks qits-onboarding (`redeemToken`), written to
 * `pacts/qits-landing-kotlinapp_qits-onboarding-goservice.json`. The state, its token and the
 * request are the golden master `an-active-device-token-to-redeem/redeemToken.json`.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = RedeemPactTest.PROVIDER, pactVersion = PactSpecVersion.V4)
class RedeemPactTest {
    companion object {
        const val PROVIDER = "qits-onboarding-goservice"
        const val STATE = "an active device token to redeem from the qits app"
    }

    @Pact(consumer = CONSUMER)
    fun redeemToken(builder: PactDslWithProvider): V4Pact = builder
        .given(STATE, mapOf("token" to Fixtures.TOKEN))
        .uponReceiving("enroll: redeemToken")
        .method("POST")
        .path("/onboarding/redeem")
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            PactDslJsonBody()
                .stringValue("token", Fixtures.TOKEN)
                .stringMatcher("publicKey", "[A-Za-z0-9+/]{43}=", Fixtures.PUBLIC_KEY)
                .stringMatcher("name", "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?", "pixel-8")
                .stringValue("client", "qits-app"),
        )
        .willRespondWith()
        .status(201)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            PactDslJsonBody()
                .stringType("kind", "DEVICE")
                .uuid("peerId", Fixtures.PEER_ID)
                .stringType("tunnelIp", "100.96.0.10")
                .`object`("edge")
                .stringType("publicKey", "AAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc=")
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
        .referencing(PROVIDER, "redeemToken", mapOf("kind" to "ui", "interaction" to "enroll", "route" to "home"))

    @Test
    fun `the redeem's answer is a tunnel the core takes`(server: MockServer) = runBlocking {
        val client = RedeemClient(ApkStore.directClient(OkHttpClient()), "${server.getUrl()}/onboarding/redeem".toHttpUrl())

        val result = client.redeem(Fixtures.TOKEN, Fixtures.PUBLIC_KEY, "pixel-8")

        val enrolled = assertInstanceOf(RedeemResult.Enrolled::class.java, result)
        assertEquals(Fixtures.PEER_ID, enrolled.peerId)
        assertEquals(setOf("peerId", "tunnelIp", "edge"), Json.parseToJsonElement(enrolled.tunnelJson).jsonObject.keys)
    }
}
