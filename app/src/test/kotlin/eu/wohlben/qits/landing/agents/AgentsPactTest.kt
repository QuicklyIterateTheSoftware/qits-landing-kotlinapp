package eu.wohlben.qits.landing.agents

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.PactDslJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.V4Pact
import au.com.dius.pact.core.model.annotations.Pact
import eu.wohlben.qits.integrations.android.agents.AgentsClient
import eu.wohlben.qits.integrations.android.api.ApiResult
import eu.wohlben.qits.landing.enroll.CONSUMER
import eu.wohlben.qits.landing.enroll.referencing
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * The Agents pane's read on qits-workspaces (`listAgents?state=ACTIVE`), written to
 * `pacts/qits-landing-kotlinapp_qits-workspaces-goservice.json`. Matches
 * `qits-workspaces-goservice/golden-masters/agents-of-two-projects-waiting/listAgents.json`.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = AgentsPactTest.PROVIDER, pactVersion = PactSpecVersion.V4)
class AgentsPactTest {
    companion object {
        const val PROVIDER = "qits-workspaces-goservice"
        const val STATE = "agents of two projects waiting"
    }

    private fun client(server: MockServer) =
        AgentsClient(OkHttpClient(), "${server.getUrl()}/".toHttpUrl())

    private fun <T> ok(result: ApiResult<T>): T {
        assertInstanceOf(ApiResult.Ok::class.java, result)
        return (result as ApiResult.Ok).value
    }

    @Pact(consumer = CONSUMER)
    fun listActiveAgents(builder: PactDslWithProvider): V4Pact = builder
        .given(STATE)
        .uponReceiving("the active agents across all projects: listAgents")
        .method("GET")
        .path("/workspaces/api/agents")
        .matchQuery("state", "ACTIVE", "ACTIVE")
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            PactDslJsonBody()
                .minArrayLike("agents", 1)
                .stringType("agentId", "00000000-0000-4000-8000-0000000000c1")
                .integerType("workspaceRowId", 1)
                .stringType("repositoryName", "contract-qits")
                .stringType("repositoryProjectSlug", "contract-qits")
                .stringType("entityId", "contract-00000001-11")
                .stringType("state", "ACTIVE")
                .stringType("runState", "RUNNING")
                .stringType("harness", "CLAUDE")
                .stringType("entityTitle", "Release request for billing-service is stuck")
                .stringType("entityStatus", "IMPLEMENTING")
                .stringType("waitingOn", "release request ledger-rr-7 to end")
                .stringType("phase", "QUEUED")
                .closeObject()!!
                .closeArray()!!,
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "listAgents", mapOf("kind" to "route", "route" to "agents"))

    @Test
    @PactTestFor(pactMethod = "listActiveAgents")
    fun `lists active agents across projects`(server: MockServer) = runBlocking {
        val agents = ok(client(server).active())

        assertTrue(agents.isNotEmpty())
        assertEquals("ACTIVE", agents[0].state)
        assertEquals("RUNNING", agents[0].runState)
        assertEquals("contract-qits", agents[0].project)
    }
}
