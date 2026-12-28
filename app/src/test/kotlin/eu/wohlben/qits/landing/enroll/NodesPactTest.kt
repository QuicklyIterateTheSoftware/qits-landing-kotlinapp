package eu.wohlben.qits.landing.enroll

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.PactDslJsonBody
import au.com.dius.pact.consumer.dsl.PactDslJsonRootValue
import au.com.dius.pact.consumer.dsl.PactDslRequestWithPath
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.V4Pact
import au.com.dius.pact.core.model.annotations.Pact
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * What the app asks the nodes (qits-5348), written to `pacts/qits-landing-kotlinapp_nodes-control-goservice.json`.
 * States, parameters and answers are the golden masters of nodes-control-goservice, asked by the person. The bearer
 * is the state's: this provider answers a call without one with 401 in its verification too.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = NodesPactTest.PROVIDER, pactVersion = PactSpecVersion.V4)
class NodesPactTest {
    companion object {
        const val PROVIDER = "nodes-control-goservice"
        const val OPEN = "an entrance for devices, asked by the person"
        const val DEVICE = "a device of a person, asked by the person"
        const val REMOVED = "a device that was removed, asked by the person"

        /** That of the recorded device. */
        const val KEY = "cGhvbmUgICAgICAgICAgICAgICAgICAgICAgICAgICA="
        private const val BEARER = "Bearer contract-person"
        private val PARAMS = mapOf("device" to Fixtures.PEER_ID, "authorization" to BEARER)
        private val ON_START = mapOf("kind" to "event", "event" to "onStart")
    }

    private fun PactDslWithProvider.asked(state: String, what: String) = given(state, PARAMS).uponReceiving(what).method("GET")

    private fun PactDslRequestWithPath.asThePerson() = headerFromProviderState("Authorization", "\${authorization}", BEARER)

    @Pact(consumer = CONSUMER)
    fun entrance(builder: PactDslWithProvider): V4Pact = builder
        .asked(OPEN, "move to the nodes: getDeviceEntrance")
        .path("/nodes/api/device-entrance")
        .asThePerson()
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(PactDslJsonBody().nullValue("problem").`object`("node").stringType("target", "laptop").closeObject()!!)
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "getDeviceEntrance", ON_START)

    @Pact(consumer = CONSUMER)
    fun register(builder: PactDslWithProvider): V4Pact = builder
        .given(DEVICE, PARAMS)
        .uponReceiving("move to the nodes: createDevice")
        .method("POST")
        .path("/nodes/api/devices")
        .asThePerson()
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            PactDslJsonBody()
                .valueFromProviderState("id", "\${device}", Fixtures.PEER_ID)
                .stringValue("name", "phone")
                .stringValue("publicKey", KEY)
                .booleanValue("managed", true),
        )
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(PactDslJsonBody().valueFromProviderState("id", "\${device}", Fixtures.PEER_ID))
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "createDevice", ON_START)

    @Pact(consumer = CONSUMER)
    fun connection(builder: PactDslWithProvider): V4Pact = builder
        .asked(OPEN, "move to the nodes: getDeviceConnection")
        .pathFromProviderState("/nodes/api/devices/\${device}/connection", "/nodes/api/devices/${Fixtures.PEER_ID}/connection")
        .asThePerson()
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            PactDslJsonBody()
                .valueFromProviderState("device", "\${device}", Fixtures.PEER_ID)
                .stringType("address", "100.99.0.1")
                .stringType("addressRange", "100.99.0.0/24")
                .stringType("dns", "10.231.64.1")
                .stringType("domain", "example.org")
                .integerType("mtu", 1280)
                .stringType("publicKey", "bGFwdG9wICAgICAgICAgICAgICAgICAgICAgICAgICA=")
                .stringMatcher("endpoint", ".+:[0-9]+", "public.laptop.nodes.example.org:27812")
                .minArrayLike("allowedIps", 1, PactDslJsonRootValue.stringType("10.231.0.0/16"), 1),
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "getDeviceConnection", ON_START)

    private fun device(builder: PactDslWithProvider, state: String, what: String, removedAt: PactDslJsonBody.() -> PactDslJsonBody): V4Pact = builder
        .asked(state, what)
        .pathFromProviderState("/nodes/api/devices/\${device}", "/nodes/api/devices/${Fixtures.PEER_ID}")
        .asThePerson()
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(PactDslJsonBody().valueFromProviderState("id", "\${device}", Fixtures.PEER_ID).removedAt())
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "getDevice", ON_START)

    @Pact(consumer = CONSUMER)
    fun active(builder: PactDslWithProvider): V4Pact =
        device(builder, DEVICE, "whether the nodes have this phone: getDevice") { nullValue("removedAt") }

    @Pact(consumer = CONSUMER)
    fun removed(builder: PactDslWithProvider): V4Pact =
        device(builder, REMOVED, "whether the nodes removed this phone: getDevice") { stringType("removedAt", "2026-01-01T00:00:00Z") }

    private val asPerson = OkHttpClient.Builder()
        .addInterceptor { it.proceed(it.request().newBuilder().header("Authorization", BEARER).build()) }.build()

    private fun client(server: MockServer) = NodesClient(asPerson, "${server.getUrl()}/".toHttpUrl(), "example.org")

    @Test
    @PactTestFor(pactMethod = "entrance")
    fun `an open entrance is one with a node and no problem`(server: MockServer) = runBlocking {
        assertTrue(client(server).entranceIsOpen())
    }

    @Test
    @PactTestFor(pactMethod = "register")
    fun `the same phone again is registered`(server: MockServer) = runBlocking {
        assertEquals(RegisterResult.Registered, client(server).register(Fixtures.PEER_ID, "phone", KEY))
    }

    @Test
    @PactTestFor(pactMethod = "connection")
    fun `the connection is a tunnel the core takes`(server: MockServer) = runBlocking {
        val tunnel = client(server).tunnel(Fixtures.PEER_ID)!!
        assertTrue("\"dnsAddress\":\"10.231.64.1\"" in tunnel && "\"listenPort\":27812" in tunnel, tunnel)
    }

    @Test
    @PactTestFor(pactMethod = "active")
    fun `a device without a removal is active`(server: MockServer) = runBlocking {
        assertEquals(DeviceResult.Active, client(server).device(Fixtures.PEER_ID))
    }

    @Test
    @PactTestFor(pactMethod = "removed")
    fun `a removed one says when`(server: MockServer) = runBlocking {
        assertEquals(DeviceResult.Removed, client(server).device(Fixtures.PEER_ID))
    }
}
