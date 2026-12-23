package eu.wohlben.qits.landing.releases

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
 * The Release requests pane's calls on qits-release, written to `pacts/qits-landing-kotlinapp_qits-release-service.json`.
 * States and answers are the provider's golden masters. The Authorization header is left out, as in
 * every pact of the app; PanesTest holds that the bearer is sent.
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = ReleasePactTest.PROVIDER, pactVersion = PactSpecVersion.V4)
class ReleasePactTest {
    companion object {
        const val PROVIDER = "qits-release-service"
        const val PROJECT_ID = "00000000-0000-4000-8000-000000000001"
        const val REPO_ID = "00000000-0000-4000-8000-000000000002"
        const val REQUEST_ID = "00000000-0000-4000-8000-000000000011"
        const val FOLD = "0000000000000000000000000000000000000001"
        const val REF = "csa-rr-1"
        const val DOOR = "/release/api/repositories/$REPO_ID/release-requests/$REQUEST_ID"
        const val DOOR_EXPRESSION = "/release/api/repositories/\${repoId}/release-requests/\${requestId}"
        const val TWO_BRANCHES = "a folded release request with two branches"
        const val WAITING = "a release request waiting for approval by a person"
        val IDS = mapOf("mergedSha" to FOLD, "projectId" to PROJECT_ID, "repoId" to REPO_ID, "requestId" to REQUEST_ID)
        val FOLDED = IDS + mapOf("branch" to "ticket/qits-12", "qualifiedId" to REF)
        val OPENED = mapOf("kind" to "route", "route" to "releases/{qualifiedId}")
        val REQUEST = ReleaseRequest(REQUEST_ID, REPO_ID, "contract-suite-app", REF, "FOLDED", mergedSha = FOLD)
    }

    private fun client(server: MockServer) = ReleaseClient(EstateApi(OkHttpClient(), "${server.getUrl()}/".toHttpUrl()))

    private fun <T> ok(result: ApiResult<T>): T {
        assertInstanceOf(ApiResult.Ok::class.java, result)
        return (result as ApiResult.Ok).value
    }

    /** The fields of a request every state answers. */
    private fun request(body: PactDslJsonBody, state: String): PactDslJsonBody = body
        .uuid("id", REQUEST_ID)
        .uuid("repoId", REPO_ID)
        .stringType("repoName", "contract-suite-app")
        .stringType("qualifiedId", REF)
        .stringType("state", state)
        .minArrayLike("sources", 1)
        .stringType("name", "main")
        .closeObject()!!
        .closeArray()!! as PactDslJsonBody

    @Pact(consumer = CONSUMER)
    fun listProjectReleaseRequests(builder: PactDslWithProvider): V4Pact = builder
        .given(
            "a project with steps running, next and waiting",
            mapOf("projectId" to PROJECT_ID, "repoId" to REPO_ID, "requestId" to REQUEST_ID, "stepRunId" to "322"),
        )
        .uponReceiving("the open requests: listProjectReleaseRequests")
        .method("GET")
        .pathFromProviderState("/release/api/projects/\${projectId}/release-requests", "/release/api/projects/$PROJECT_ID/release-requests")
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        // `mergedSha` and `approvalState` are null on some of the requests, so they are not bound; `now` is null
        // on an ended one.
        .body(
            request(PactDslJsonBody().minArrayLike("requests", 1), "FOLDED")
                .booleanType("approvalRequired", false)
                .closeArrayOf(),
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "listProjectReleaseRequests", mapOf("kind" to "event", "event" to "onStart"))

    @Test
    @PactTestFor(pactMethod = "listProjectReleaseRequests")
    fun `an open request is listed, with or without an approval gate`(server: MockServer) = runBlocking {
        val listed = ok(client(server).open(PROJECT_ID))

        assertEquals(listOf(REF), listed.map { it.qualifiedId })
        assertEquals(false, listed.single().awaitsApproval)
    }

    @Pact(consumer = CONSUMER)
    fun getProjectReleaseRequest(builder: PactDslWithProvider): V4Pact = builder
        .given(TWO_BRANCHES, FOLDED)
        .uponReceiving("one release request: getProjectReleaseRequest")
        .method("GET")
        .pathFromProviderState(
            "/release/api/projects/\${projectId}/release-requests/\${qualifiedId}",
            "/release/api/projects/$PROJECT_ID/release-requests/$REF",
        )
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            request(PactDslJsonBody().`object`("request"), "FOLDED")
                .valueFromProviderState("mergedSha", "\${mergedSha}", FOLD)
                .booleanType("approvalRequired", false)
                .closeObject()!! as PactDslJsonBody,
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "getProjectReleaseRequest", OPENED)

    @Test
    @PactTestFor(pactMethod = "getProjectReleaseRequest")
    fun `a request is read with its fold`(server: MockServer) = runBlocking {
        assertEquals(FOLD, ok(client(server).request(PROJECT_ID, REF)).mergedSha)
    }

    @Pact(consumer = CONSUMER)
    fun listReleaseRequestChanges(builder: PactDslWithProvider): V4Pact = builder
        .given(TWO_BRANCHES, FOLDED)
        .uponReceiving("what a release request changes: listReleaseRequestChanges")
        .method("GET")
        .pathFromProviderState("$DOOR_EXPRESSION/changes", "$DOOR/changes")
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            PactDslJsonBody()
                .valueFromProviderState("mergedSha", "\${mergedSha}", FOLD)
                .booleanType("truncated", false)
                .minArrayLike("files", 1)
                .stringType("path", "ticket-qits-12.txt")
                .stringType("changeType", "ADDED")
                .closeObject()!!
                .closeArray()!!,
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "listReleaseRequestChanges", OPENED)

    @Test
    @PactTestFor(pactMethod = "listReleaseRequestChanges")
    fun `the changes name their fold and files`(server: MockServer) = runBlocking {
        assertEquals(
            ReleaseChanges(FOLD, listOf(ChangedFile("ticket-qits-12.txt", changeType = "ADDED"))),
            ok(client(server).changes(REQUEST)),
        )
    }

    @Pact(consumer = CONSUMER)
    fun getReleaseRequestApprovalEligibility(builder: PactDslWithProvider): V4Pact = builder
        .given(WAITING, IDS)
        .uponReceiving("what the person may approve: getReleaseRequestApprovalEligibility")
        .method("GET")
        .pathFromProviderState("$DOOR_EXPRESSION/approval-eligibility", "$DOOR/approval-eligibility")
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            PactDslJsonBody()
                .`object`("eligibility")
                .minArrayLike("eligibleRequirementIds", 1, PactDslJsonRootValue.stringType("manual-review"), 1)
                .closeObject()!!,
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "getReleaseRequestApprovalEligibility", OPENED)

    @Test
    @PactTestFor(pactMethod = "getReleaseRequestApprovalEligibility")
    fun `the person may satisfy the review`(server: MockServer) = runBlocking {
        assertEquals(setOf("manual-review"), ok(client(server).eligible(REQUEST)))
    }

    @Pact(consumer = CONSUMER)
    fun approveReleaseRequest(builder: PactDslWithProvider): V4Pact = builder
        .given(WAITING, IDS)
        .uponReceiving("approve the fold on show: approveReleaseRequest")
        .method("POST")
        .pathFromProviderState("$DOOR_EXPRESSION/approve", "$DOOR/approve")
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(PactDslJsonBody().valueFromProviderState("mergedSha", "\${mergedSha}", FOLD))
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            request(PactDslJsonBody().`object`("request"), "READY")
                .booleanType("approvalRequired", true)
                .stringValue("approvalState", "APPROVED")
                .minArrayLike("approvalRequirements", 1)
                .stringType("id", "manual-review")
                .stringType("reason", "the repository asks a person to review every release")
                .booleanType("satisfied", true)
                .closeObject()!!
                .closeArray()!!
                .closeObject()!! as PactDslJsonBody,
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "approveReleaseRequest", mapOf("kind" to "action", "action" to "approve"))

    @Test
    @PactTestFor(pactMethod = "approveReleaseRequest")
    fun `an approval answers the approved request`(server: MockServer) = runBlocking {
        val approved = ok(client(server).approve(REQUEST, FOLD))

        assertEquals("APPROVED", approved.approvalState)
        assertEquals(false, approved.awaitsApproval)
    }
}
