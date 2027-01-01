package eu.wohlben.qits.landing.auth

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.PactDslJsonBody
import au.com.dius.pact.consumer.dsl.PactDslJsonRootValue
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.V4Pact
import au.com.dius.pact.core.model.annotations.Pact
import eu.wohlben.qits.landing.enroll.CONSUMER
import eu.wohlben.qits.landing.enroll.Fixtures
import eu.wohlben.qits.landing.enroll.LinkInput
import eu.wohlben.qits.landing.enroll.RedeemClient
import eu.wohlben.qits.landing.enroll.RedeemResult
import eu.wohlben.qits.landing.enroll.referencing
import eu.wohlben.qits.integrations.android.update.ApkStore
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * What the app asks the idp: the join by a link (`connectDevice`), and sign-in's `issueToken`, the code
 * exchange and the refresh of client `qits-android`. One class, since each class writes the file anew,
 * written to `pacts/qits-landing-kotlinapp_qits-idp-service.json`. The provider is named
 * `qits-idp-service`: qits-idp-goservice verifies every consumer's pact under that name (its
 * `release.yml`). States, parameters and answers are its golden masters
 * `an-open-invitation-that-connects-a-device/connectDevice.json`,
 * `an-authorization-code-issued-to-the-android-app/issueToken.json` and
 * `an-android-app-session-to-refresh/issueToken.json`.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = IdpTokenPactTest.PROVIDER, pactVersion = PactSpecVersion.V4)
class IdpTokenPactTest {
    companion object {
        const val PROVIDER = "qits-idp-service"
        const val JOIN_STATE = "an open invitation that connects a device"
        const val CODE_STATE = "an authorization code issued to the android app"
        const val REFRESH_STATE = "an android app session to refresh"
        const val CODE = "0000000000000000000000000000000000000000001"
        const val VERIFIER = "contract-verifier-0123456789-abcdefghijklmnopqrstuvwxyz"
        const val PEER_ID = "00000000-0000-4000-8000-0000000000aa"
        const val REFRESH_TOKEN = "0000000000000000000000000000000000000000001"
        private const val FORM = "application/x-www-form-urlencoded"
    }

    private fun tokens() = PactDslJsonBody()
        .stringType("access_token", "opaque")
        .integerType("expires_in", 900)
        .stringType("refresh_token", "opaque")
        .integerType("refresh_expires_in", 2592000)

    @Pact(consumer = CONSUMER)
    fun exchange(builder: PactDslWithProvider): V4Pact = builder
        .given(
            CODE_STATE,
            mapOf(
                "clientId" to AndroidClient.CLIENT_ID,
                "code" to CODE,
                "codeVerifier" to VERIFIER,
                "peerId" to PEER_ID,
                "redirectUri" to AndroidClient.REDIRECT_URI,
            ),
        )
        .uponReceiving("sign in: issueToken")
        .method("POST")
        .path("/idp/token")
        .body(
            "grant_type=authorization_code&client_id=${AndroidClient.CLIENT_ID}&code=$CODE" +
                "&redirect_uri=${AndroidClient.REDIRECT_URI}&code_verifier=$VERIFIER",
            FORM,
        )
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(tokens())
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "issueToken", mapOf("kind" to "ui", "interaction" to "sign-in", "route" to "home"))

    @Pact(consumer = CONSUMER)
    fun refresh(builder: PactDslWithProvider): V4Pact = builder
        .given(
            REFRESH_STATE,
            mapOf("clientId" to AndroidClient.CLIENT_ID, "peerId" to PEER_ID, "refreshToken" to REFRESH_TOKEN),
        )
        .uponReceiving("renew the session: issueToken")
        .method("POST")
        .path("/idp/token")
        .body("grant_type=refresh_token&client_id=${AndroidClient.CLIENT_ID}&refresh_token=$REFRESH_TOKEN", FORM)
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(tokens())
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "issueToken", mapOf("kind" to "event", "event" to "onStart"))

    @Pact(consumer = CONSUMER)
    fun join(builder: PactDslWithProvider): V4Pact = builder
        .given(JOIN_STATE, mapOf("token" to Fixtures.TOKEN))
        .uponReceiving("connect: connectDevice")
        .method("POST")
        .path("/idp/join/redeem")
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            PactDslJsonBody()
                // The idp makes the token when it sets the state up, so the verifier puts that one in.
                .valueFromProviderState("token", "\${token}", Fixtures.TOKEN)
                .stringMatcher("publicKey", "[A-Za-z0-9+/]{43}=", Fixtures.PUBLIC_KEY)
                .stringMatcher("name", "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?", "pixel-8")
                .stringValue("client", "qits-app"),
        )
        .willRespondWith()
        .status(201)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            PactDslJsonBody()
                .`object`("connection")
                .stringMatcher("network", "nodes|qits-private", "nodes")
                .uuid("id", Fixtures.PEER_ID)
                .stringType("address", "10.9.0.7")
                .stringType("addressRange", "10.9.0.0/24")
                .stringType("dns", "10.9.0.1")
                .stringType("domain", "example.test")
                .integerType("mtu", 1420)
                .`object`("server")
                .stringType("publicKey", "AAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc=")
                .stringMatcher("endpoint", ".+:[0-9]+", "192.0.2.1:51820")
                .minArrayLike("allowedIps", 1, PactDslJsonRootValue.stringType("10.9.0.1/32"), 1)
                .closeObject()!!
                .closeObject()!!
                .`object`("next")
                .stringValue("step", "register")
                .closeObject()!!,
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "connectDevice", mapOf("kind" to "ui", "interaction" to "enroll", "route" to "home"))

    @Test
    @PactTestFor(pactMethod = "join")
    fun `the join answers a connection the core takes`(server: MockServer) = runBlocking {
        val link = LinkInput.Link(Fixtures.TOKEN, Fixtures.KEY, "${server.getUrl()}/idp/join/redeem".toHttpUrl())

        val result = RedeemClient(ApkStore.directClient()).redeem(link, Fixtures.PUBLIC_KEY, "pixel-8")

        val enrolled = assertInstanceOf(RedeemResult.Enrolled::class.java, result)
        assertEquals(Fixtures.PEER_ID, enrolled.peerId)
        assertTrue(enrolled.register)
    }

    private fun client(server: MockServer) = TokenClient(OkHttpClient(), "${server.getUrl()}/idp/token".toHttpUrl())

    @Test
    @PactTestFor(pactMethod = "exchange")
    fun `the code exchange answers both tokens`(server: MockServer) {
        val result = client(server).exchange(CODE, VERIFIER)

        val issued = assertInstanceOf(TokenResult.Issued::class.java, result)
        assertTrue(issued.tokens.accessToken.isNotEmpty())
        assertTrue(issued.tokens.refreshToken.isNotEmpty())
    }

    @Test
    @PactTestFor(pactMethod = "refresh")
    fun `the refresh answers a rotated pair`(server: MockServer) {
        val result = client(server).refresh(REFRESH_TOKEN)

        assertInstanceOf(TokenResult.Issued::class.java, result)
    }
}
