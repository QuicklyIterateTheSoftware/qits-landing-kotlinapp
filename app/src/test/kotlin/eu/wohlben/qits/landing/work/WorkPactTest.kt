package eu.wohlben.qits.landing.work

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.PactDslJsonBody
import au.com.dius.pact.consumer.dsl.PactDslJsonRootValue
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.V4Pact
import au.com.dius.pact.core.model.annotations.Pact
import eu.wohlben.qits.landing.api.ApiResult
import eu.wohlben.qits.landing.api.EstateApi
import eu.wohlben.qits.landing.enroll.CONSUMER
import eu.wohlben.qits.landing.enroll.closeArrayOf
import eu.wohlben.qits.landing.enroll.referencing
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * The Work pane's calls on qits-projects, written to `pacts/qits-landing-kotlinapp_qits-projects-goservice.json`.
 * States and answers are the provider's golden masters. The Authorization header is left out, as in
 * every pact of the app; PanesTest holds that the bearer is sent.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = WorkPactTest.PROVIDER, pactVersion = PactSpecVersion.V4)
class WorkPactTest {
    companion object {
        const val PROVIDER = "qits-projects-goservice"
        const val PROJECT_ID = "00000000-0000-4000-8000-000000000001"
        const val ID = "00000000-0000-4000-8000-000000000002"
        const val EPIC = "contract-00000001-1"
        const val TICKET = "contract-00000001-2"
        const val COMMENT = "The range 2026-07-01 to 2026-09-30 reproduces it."
        val ON_START = mapOf("kind" to "event", "event" to "onStart")
        val COMMENTED = mapOf(
            "commentId" to "00000000-0000-4000-8000-000000000004",
            "projectId" to PROJECT_ID,
            "qualifiedId" to EPIC,
            "ticketId" to "00000000-0000-4000-8000-000000000003",
        )
    }

    private fun client(server: MockServer) = WorkClient(EstateApi(OkHttpClient(), "${server.getUrl()}/".toHttpUrl()))

    private fun <T> ok(result: ApiResult<T>): T {
        assertInstanceOf(ApiResult.Ok::class.java, result)
        return (result as ApiResult.Ok).value
    }

    @Pact(consumer = CONSUMER)
    fun listProjects(builder: PactDslWithProvider): V4Pact = builder
        .given("a project exists", mapOf("projectId" to PROJECT_ID))
        .uponReceiving("the project picker: listProjects")
        .method("GET")
        .path("/projects/api/projects")
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            PactDslJsonBody()
                .minArrayLike("entries", 1)
                .`object`("project")
                .uuid("id", PROJECT_ID)
                .stringType("name", "Contract project")
                .stringType("slug", "contract-00000001")
                .closeObject()!!
                .closeObject()!!
                .closeArray()!!,
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "listProjects", ON_START)

    @Test
    @PactTestFor(pactMethod = "listProjects")
    fun `the picker names the projects`(server: MockServer) = runBlocking {
        assertEquals(listOf(Project(PROJECT_ID, "Contract project", "contract-00000001")), ok(client(server).projects()))
    }

    @Pact(consumer = CONSUMER)
    fun listProjectWork(builder: PactDslWithProvider): V4Pact = builder
        .given("an epic with features and tasks", mapOf("projectId" to PROJECT_ID, "qualifiedId" to EPIC))
        .uponReceiving("the work in progress: listProjectWork")
        .method("GET")
        .pathFromProviderState("/projects/api/projects/\${projectId}/work", "/projects/api/projects/$PROJECT_ID/work")
        .matchQuery("active", "true", "true")
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        // `parent` and `blocked` are null on some of the entries, so they are not bound.
        .body(
            PactDslJsonBody()
                .minArrayLike("entities", 1)
                .uuid("id", ID)
                .stringType("qualifiedId", EPIC)
                .stringType("title", "Nested epic")
                .stringType("archetype", "EPIC")
                .stringType("status", "READY_FOR_DEV")
                .integerType("priority", 0)
                .integerType("unmetNeeds", 0)
                .closeObject()!!
                .closeArray()!!,
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "listProjectWork", ON_START)

    @Test
    @PactTestFor(pactMethod = "listProjectWork")
    fun `the board shows the work that is ready`(server: MockServer) = runBlocking {
        val rows = WorkBoard.rows(ok(client(server).active(PROJECT_ID)), WorkFilter.READY)

        assertEquals(listOf(EPIC), rows.map { it.entry.qualifiedId })
    }

    @Pact(consumer = CONSUMER)
    fun getWork(builder: PactDslWithProvider): V4Pact = builder
        .given("a ticket that needs another", mapOf("projectId" to PROJECT_ID, "qualifiedId" to TICKET))
        .uponReceiving("one work item: getWork")
        .method("GET")
        .pathFromProviderState("/projects/api/work/\${qualifiedId}", "/projects/api/work/$TICKET")
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            PactDslJsonBody()
                .stringType("qualifiedId", TICKET)
                .stringType("title", "Render work ids in the list")
                .stringType("archetype", "TICKET")
                .stringType("status", "READY_FOR_DEV")
                .stringType("impetus", "Seeded work.")
                .booleanType("blocked", false)
                .minArrayLike("acceptanceCriteria", 1, PactDslJsonRootValue.stringType("It does what it says."), 1)
                .minArrayLike("needs", 1)
                .stringType("qualifiedId", EPIC)
                .stringType("title", "Shared work-id renderer")
                .stringType("status", "VERIFIED")
                .booleanType("met", false)
                .closeObject()!!
                .closeArray()!!,
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "getWork", mapOf("kind" to "route", "route" to "work/{qualifiedId}"))

    @Test
    @PactTestFor(pactMethod = "getWork")
    fun `an item says what it needs`(server: MockServer) = runBlocking {
        val item = ok(client(server).item(TICKET))

        assertEquals("Render work ids in the list", item.title)
        assertEquals(listOf(WorkNeed(EPIC, "Shared work-id renderer", "VERIFIED", met = false)), item.needs)
    }

    private fun comment(entry: PactDslJsonBody, body: String) = entry
        .`object`("comment")
        .uuid("id", "00000000-0000-4000-8000-000000000004")
        .stringType("author", "dev")
        .stringType("body", body)
        .stringType("createdAt", "2026-01-01T00:00:00Z")
        .closeObject()!!

    @Pact(consumer = CONSUMER)
    fun listWorkComments(builder: PactDslWithProvider): V4Pact = builder
        .given("a ticket with a comment", COMMENTED)
        .uponReceiving("the thread of a work item: listWorkComments")
        .method("GET")
        .pathFromProviderState("/projects/api/work/\${qualifiedId}/comments", "/projects/api/work/$EPIC/comments")
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            comment(PactDslJsonBody().minArrayLike("entries", 1), "It answers 500 when the range holds no invoice.")
                .closeArrayOf(),
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "listWorkComments", mapOf("kind" to "route", "route" to "work/{qualifiedId}"))

    @Test
    @PactTestFor(pactMethod = "listWorkComments")
    fun `the thread names its authors`(server: MockServer) = runBlocking {
        assertEquals(listOf("dev"), ok(client(server).comments(EPIC)).map { it.author })
    }

    @Pact(consumer = CONSUMER)
    fun addWorkComment(builder: PactDslWithProvider): V4Pact = builder
        .given("a ticket with a comment", COMMENTED)
        .uponReceiving("comment on a work item: addWorkComment")
        .method("POST")
        .pathFromProviderState("/projects/api/work/\${qualifiedId}/comments", "/projects/api/work/$EPIC/comments")
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(PactDslJsonBody().stringValue("body", COMMENT))
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(comment(PactDslJsonBody(), COMMENT) as PactDslJsonBody)
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "addWorkComment", mapOf("kind" to "action", "action" to "comment"))

    @Test
    @PactTestFor(pactMethod = "addWorkComment")
    fun `a comment is answered as it joins the thread`(server: MockServer) = runBlocking {
        assertEquals(COMMENT, ok(client(server).addComment(EPIC, COMMENT)).body)
    }
}
