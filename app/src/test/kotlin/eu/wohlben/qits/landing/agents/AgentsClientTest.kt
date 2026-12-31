package eu.wohlben.qits.landing.agents

import eu.wohlben.qits.landing.api.ApiResult
import eu.wohlben.qits.landing.api.EstateApi
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AgentsClientTest {

    @Test
    fun `parses worker, standing, and ad-hoc agents with title, project, and Voice Live rules`() = runBlocking {
        val server = MockWebServer().apply {
            enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body(
                        """{"agents":[
                            {"agentId":"aaaaaaaa-1111-4000-8000-000000000001","workspaceRowId":4,"repositoryProjectSlug":"qits","entityId":"qits-6084","entityTitle":"Native Agents tab","state":"ACTIVE","runState":"RUNNING","harness":"AGY","sessionName":"1/2 qits-6084 Native Agents","activity":"IDLE","phase":"READY"},
                            {"agentId":"bbbbbbbb-2222-4000-8000-000000000002","projectSlug":"billing","kind":"STANDING","name":"desk-billing","displayName":"Billing Desk","state":"ACTIVE","runState":"RUNNING","harness":"CLAUDE","waitingOn":"ticket billing-7"},
                            {"agentId":"cccccccc-3333-4000-8000-000000000003","entityId":"contract-00000001-12","adhoc":true,"host":"workstation","state":"ACTIVE","runState":"STOPPED","harness":"AGY","name":"adhoc-fox"},
                            {"agentId":"dddddddd-4444-4000-8000-000000000004","state":"ACTIVE","runState":"RUNNING","harness":"AGY"},
                            {"agentId":"eeeeeeee-5555-4000-8000-000000000005","state":"ACTIVE","runState":"STOPPED","harness":"CLAUDE"},
                            {"agentId":"ffffffff-6666-4000-8000-000000000006","state":"ACTIVE","runState":"RUNNING","harness":"OTHER"}
                        ]}""",
                    )
                    .build(),
            )
            start()
        }
        try {
            val client = AgentsClient(EstateApi(OkHttpClient(), "${server.url("/")}".toHttpUrl()))
            val result = client.active() as ApiResult.Ok
            val req = server.takeRequest()
            assertEquals("/workspaces/api/agents", req.url.encodedPath)
            assertEquals("ACTIVE", req.url.queryParameter("state"))

            val agents = result.value
            assertEquals(6, agents.size)

            // Worker AGY running: sessionName wins over entityId; supports Voice Live.
            assertEquals("1/2 qits-6084 Native Agents", agents[0].title)
            assertEquals("qits", agents[0].project)
            assertEquals("Worker", agents[0].roleLabel)
            assertTrue(agents[0].supportsVoiceLive)

            // Standing CLAUDE running: displayName wins over name; CLAUDE supports Voice Live (qits-6089).
            assertEquals("Billing Desk", agents[1].title)
            assertEquals("billing", agents[1].project)
            assertEquals("Standing", agents[1].roleLabel)
            assertTrue(agents[1].supportsVoiceLive)
            assertTrue(agents[1].statusSummary.contains("Waiting on ticket billing-7"))

            // Ad-hoc AGY stopped: project falls back to entityId prefix; non-RUNNING cannot start Voice Live.
            assertEquals("contract-00000001-12", agents[2].title)
            assertEquals("contract-00000001", agents[2].project)
            assertEquals("Ad-hoc · workstation", agents[2].roleLabel)
            assertFalse(agents[2].supportsVoiceLive)

            // Bare agent falls back to short agentId.
            assertEquals("dddddddd", agents[3].title)
            assertTrue(agents[3].supportsVoiceLive)

            // Stopped CLAUDE and unsupported running harnesses cannot start Voice Live.
            assertFalse(agents[4].supportsVoiceLive)
            assertFalse(agents[5].supportsVoiceLive)
        } finally {
            server.close()
        }
    }
}
