package eu.wohlben.qits.landing.releases

import eu.wohlben.qits.landing.api.ApiResult
import eu.wohlben.qits.landing.api.EstateApi
import eu.wohlben.qits.landing.api.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

@Serializable
data class ReleaseSource(val name: String)

/** What a person must sign off on the current fold, and why. [detail]: the paths or threads it names. */
@Serializable
data class ApprovalRequirement(
    val id: String,
    val reason: String? = null,
    val detail: List<String> = emptyList(),
    val satisfied: Boolean = false,
)

/**
 * One release request, named by its [qualifiedId]. [repoName] is null when its repository had no name.
 * [mergedSha] is its current fold: the commit that would be released.
 */
@Serializable
data class ReleaseRequest(
    val qualifiedId: String,
    val repoName: String? = null,
    val state: String,
    val mergedSha: String? = null,
    val detail: String? = null,
    /** What it does or waits for now, in one line; null once it ended. */
    val now: String? = null,
    val sources: List<ReleaseSource> = emptyList(),
    val approvalRequired: Boolean = false,
    val approvalState: String? = null,
    val approvalRequirements: List<ApprovalRequirement> = emptyList(),
) {
    /** What it is a release of, for a person: its repository, or the request where that has no name. */
    val title: String get() = repoName ?: qualifiedId

    /** The branches it carries; `main` is in every fold and says nothing. */
    val branches: List<String> get() = sources.map { it.name }.filter { it != "main" }

    /** A person must still decide on the current fold: qits-landing-app's rule (`awaitingApproval`). */
    val awaitsApproval: Boolean
        get() = approvalRequired && (state == "PENDING" || state == "FOLDED") &&
            approvalState != "APPROVED" && approvalState != "DECLINED"

    /** Not ended: qits-release answers the last finalized requests beside the open ones. */
    val isOpen: Boolean get() = state !in ENDED

    /** It stopped, and somebody must do something about it. */
    val hasFailed: Boolean get() = state in STOPPED
}

private val ENDED = setOf("FINALIZED", "WITHDRAWN", "OBSOLETE")
private val STOPPED = setOf("REJECTED", "FAILED", "CONFLICTED")

@Serializable
data class ChangedFile(val path: String, val oldPath: String? = null, val changeType: String)

/** The files the fold [mergedSha] changes against the newest release. [detail]: why there are none. */
@Serializable
data class ReleaseChanges(
    val mergedSha: String? = null,
    val files: List<ChangedFile> = emptyList(),
    val truncated: Boolean = false,
    val detail: String? = null,
)

/**
 * qits-release's operations of the Release requests pane, the ones qits-landing-app's `releases/requests`
 * makes: `listProjectReleaseRequests`, `getProjectReleaseRequest`, `listReleaseRequestChanges`,
 * `getReleaseRequestApprovalEligibility` and `approveReleaseRequest`. A project is named by its slug,
 * a request by its qualified id.
 */
class ReleaseClient(private val api: EstateApi) {
    /**
     * The project's open requests: those that wait for a person's approval first, each part in the
     * order the platform answers them (what runs, what is next, what waits). A request stands once in
     * it, as the qualified id is its key on the screen.
     */
    suspend fun open(project: String): ApiResult<List<ReleaseRequest>> =
        api.get(api.url("release/api/projects", project, "release-requests"), RequestList.serializer())
            .map { list -> list.requests.filter { it.isOpen }.distinctBy { it.qualifiedId }.sortedByDescending { it.awaitsApproval } }

    suspend fun request(project: String, qualifiedId: String): ApiResult<ReleaseRequest> =
        api.get(api.url("release/api/projects", project, "release-requests", qualifiedId), RequestAnswer.serializer())
            .map { it.request }

    suspend fun changes(project: String, qualifiedId: String): ApiResult<ReleaseChanges> =
        api.get(door(project, qualifiedId, "changes"), ReleaseChanges.serializer())

    /** The ids of the requirements on the current fold that the signed-in person may satisfy. */
    suspend fun eligible(project: String, qualifiedId: String): ApiResult<Set<String>> =
        api.get(door(project, qualifiedId, "approval-eligibility"), EligibilityAnswer.serializer())
            .map { it.eligibility.eligibleRequirementIds.toSet() }

    /**
     * Approves exactly the fold [mergedSha], the one the person read. qits-release refuses with a 409
     * when the request is on another fold by then. No `kind` is sent: the approval holds for this
     * fold alone.
     */
    suspend fun approve(project: String, qualifiedId: String, mergedSha: String): ApiResult<ReleaseRequest> =
        api.post(
            door(project, qualifiedId, "approve"),
            buildJsonObject { put("mergedSha", mergedSha) },
            RequestAnswer.serializer(),
        ).map { it.request }

    private fun door(project: String, qualifiedId: String, door: String): HttpUrl =
        api.url(
            "release/api/repositories", ITS_REPOSITORY, "release-requests", qualifiedId, door,
            query = mapOf("project" to project),
        )

    @Serializable
    private class RequestList(val requests: List<ReleaseRequest> = emptyList())

    @Serializable
    private class RequestAnswer(val request: ReleaseRequest)

    @Serializable
    private class EligibilityAnswer(val eligibility: Eligibility)

    @Serializable
    private class Eligibility(val eligibleRequirementIds: List<String> = emptyList())

    companion object {
        /**
         * qits-release's word for "the repository of the request that is named", as in qits-landing-app:
         * a repository's name may change while its request is open.
         */
        private const val ITS_REPOSITORY = "-"

        fun base(domain: String): HttpUrl = "https://release.qits.$domain/".toHttpUrl()
    }
}
