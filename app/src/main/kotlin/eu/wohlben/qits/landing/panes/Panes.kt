package eu.wohlben.qits.landing.panes

import eu.wohlben.qits.integrations.android.agents.AgentSummary
import eu.wohlben.qits.integrations.android.agents.AgentsClient
import eu.wohlben.qits.integrations.android.api.ApiResult as IntegrationApiResult
import eu.wohlben.qits.landing.api.ApiResult
import eu.wohlben.qits.landing.api.map
import eu.wohlben.qits.landing.releases.ReleaseChanges
import eu.wohlben.qits.landing.releases.ReleaseClient
import eu.wohlben.qits.landing.releases.ReleaseRequest
import eu.wohlben.qits.landing.work.Project
import eu.wohlben.qits.landing.work.WorkClient
import eu.wohlben.qits.landing.work.WorkComment
import eu.wohlben.qits.landing.work.WorkItem
import eu.wohlben.qits.landing.work.WorkEntry
import eu.wohlben.qits.landing.work.WorkFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Remembers what the person chose last, across starts: the project, and the work list's filter. */
interface PaneChoices {
    var slug: String?
    var workFilter: WorkFilter
}

/** A work item with its thread. */
data class WorkDetail(val item: WorkItem, val comments: List<WorkComment>)

/** A release request with what its fold changes and what the person may satisfy on it. */
data class RequestDetail(
    val request: ReleaseRequest,
    val changes: ReleaseChanges,
    /** Null: qits-release did not say; its own refusal is then the truth. */
    val eligible: Set<String>?,
) {
    /** The changes shown are those of the request's current fold (or the service names no fold for them). */
    val changesAreOfThisFold: Boolean get() = changes.mergedSha == null || changes.mergedSha == request.mergedSha

    /** The person holds a role that an open requirement admits. */
    val mayApprove: Boolean
        get() = eligible == null || request.approvalRequirements.isEmpty() ||
            request.approvalRequirements.any { !it.satisfied && it.id in eligible }

    /** Approve is offered: on the fold the person is reading, and nothing else. */
    val approvable: String?
        get() = request.mergedSha?.takeIf { request.awaitsApproval && changesAreOfThisFold && mayApprove }
}

/** A request, by its project's slug and its qualified id. */
data class RequestKey(val project: String, val qualifiedId: String)

/** Where a write stands. */
sealed interface WriteState {
    data object Idle : WriteState
    data object Sending : WriteState
    data object Done : WriteState
    data class Failed(val error: PaneError) : WriteState
}

/**
 * What the two panes of the first slice show (epic qits-4256): the project picker, the open
 * work and one item with its thread; the open release requests and one of them.
 * The screens only draw it. The visible pane refreshes on every start (`TunnelController.foregrounds`).
 */
class Panes(
    private val work: WorkClient,
    private val releases: ReleaseClient,
    private val agentsClient: AgentsClient,
    private val scope: CoroutineScope,
    private val choice: PaneChoices,
) {
    private val projectLoader = Loader<Unit, List<Project>>(scope) { work.projects() }
    private val boardLoader = Loader<String, List<WorkEntry>>(scope) { work.active(it) }
    private val itemLoader = Loader<String, WorkDetail>(scope, ::readItem)
    private val requestsLoader = Loader<String, List<ReleaseRequest>>(scope) { releases.open(it) }
    private val requestLoader = Loader<RequestKey, RequestDetail>(scope, ::readRequest)
    private val agentsLoader = Loader<Unit, List<AgentSummary>>(scope) { agentsClient.active().toLandingResult() }

    val projects: StateFlow<Loaded<List<Project>>> = projectLoader.state

    /** The project's open work, unfiltered: the screen draws the [workFilter]'s part of it. */
    val board: StateFlow<Loaded<List<WorkEntry>>> = boardLoader.state
    val item: StateFlow<Loaded<WorkDetail>> = itemLoader.state
    val requests: StateFlow<Loaded<List<ReleaseRequest>>> = requestsLoader.state
    val request: StateFlow<Loaded<RequestDetail>> = requestLoader.state
    val agents: StateFlow<Loaded<List<AgentSummary>>> = agentsLoader.state

    private val _slug = MutableStateFlow(choice.slug)

    /** The chosen project's slug; the first project's while none was chosen or it is gone. */
    val slug: StateFlow<String?> = _slug.asStateFlow()

    private val _workFilter = MutableStateFlow(choice.workFilter)
    val workFilter: StateFlow<WorkFilter> = _workFilter.asStateFlow()

    private val _commenting = MutableStateFlow<WriteState>(WriteState.Idle)
    val commenting: StateFlow<WriteState> = _commenting.asStateFlow()

    private val _approving = MutableStateFlow<WriteState>(WriteState.Idle)
    val approving: StateFlow<WriteState> = _approving.asStateFlow()

    fun loadProjects() = projectLoader.load(Unit)

    fun choose(project: Project) {
        choice.slug = project.slug
        _slug.value = project.slug
    }

    /** Filters the work list; nothing is read again for it. */
    fun filterWork(filter: WorkFilter) {
        choice.workFilter = filter
        _workFilter.value = filter
    }

    /** The project the panes are about, among [listed]. */
    fun selected(listed: List<Project>?, slug: String?): Project? =
        listed?.firstOrNull { it.slug == slug } ?: listed?.firstOrNull()

    fun loadBoard(project: String) = boardLoader.load(project)

    fun loadRequests(project: String) = requestsLoader.load(project)

    fun loadAgents() = agentsLoader.load(Unit)

    fun openItem(qualifiedId: String) {
        _commenting.value = WriteState.Idle
        itemLoader.load(qualifiedId)
    }

    fun openRequest(key: RequestKey) {
        _approving.value = WriteState.Idle
        requestLoader.load(key)
    }

    /** Refreshes the open item or request without forgetting what a write just came to. */
    fun refreshItem() = itemLoader.refresh()

    fun refreshRequest() = requestLoader.refresh()

    /** Adds a comment to [qualifiedId]; the answered comment joins the thread at once. */
    fun comment(qualifiedId: String, body: String) {
        if (body.isBlank() || !_commenting.compareAndSetSending()) return
        scope.launch {
            val result = work.addComment(qualifiedId, body.trim())
            if (result is ApiResult.Ok) itemLoader.update(qualifiedId) { it.copy(comments = it.comments + result.value) }
            _commenting.value = result.asWrite()
        }
    }

    /** The screen took note of a finished comment (it emptied its box). */
    fun commentSeen() {
        _commenting.value = WriteState.Idle
    }

    /**
     * Approves [mergedSha], the fold the person read and confirmed, of the request at [key]. The
     * request may have moved to another fold since: qits-release then refuses, and the request is
     * read again so the person sees the new one. Nothing is ever approved on their behalf.
     */
    fun approve(key: RequestKey, mergedSha: String) {
        if (!_approving.compareAndSetSending()) return
        scope.launch {
            when (val result = releases.approve(key.project, key.qualifiedId, mergedSha)) {
                is ApiResult.Ok -> {
                    requestLoader.update(key) { it.copy(request = result.value) }
                    _approving.value = WriteState.Done
                    requestsLoader.refresh()
                }
                else -> {
                    _approving.value = result.asWrite()
                    requestLoader.refresh()
                }
            }
        }
    }

    /** Forgets everything read: the session ended, and the next one may be another person's. */
    fun clear() {
        projectLoader.clear()
        boardLoader.clear()
        itemLoader.clear()
        requestsLoader.clear()
        requestLoader.clear()
        agentsLoader.clear()
        _commenting.value = WriteState.Idle
        _approving.value = WriteState.Idle
    }

    private suspend fun readItem(qualifiedId: String): ApiResult<WorkDetail> = coroutineScope {
        val comments = async { work.comments(qualifiedId) }
        val item = work.item(qualifiedId)
        item.then { read -> comments.await().map { WorkDetail(read, it) } }
    }

    private suspend fun readRequest(key: RequestKey): ApiResult<RequestDetail> =
        releases.request(key.project, key.qualifiedId).then { request ->
            coroutineScope {
                val eligible = async { releases.eligible(key.project, key.qualifiedId) }
                releases.changes(key.project, key.qualifiedId).then { changes ->
                    ApiResult.Ok(RequestDetail(request, changes, (eligible.await() as? ApiResult.Ok)?.value))
                }
            }
        }

    private fun MutableStateFlow<WriteState>.compareAndSetSending(): Boolean {
        val now = value
        return now != WriteState.Sending && compareAndSet(now, WriteState.Sending)
    }

    private fun ApiResult<*>.asWrite(): WriteState = when (this) {
        is ApiResult.Ok -> WriteState.Done
        else -> error()?.let { WriteState.Failed(it) } ?: WriteState.Idle
    }
}

/** The next step on [ApiResult.Ok]'s value; every other result as it is. */
private inline fun <T, R> ApiResult<T>.then(next: (T) -> ApiResult<R>): ApiResult<R> = when (this) {
    is ApiResult.Ok -> next(value)
    is ApiResult.Refused -> this
    is ApiResult.Failed -> this
    ApiResult.SignedOut -> ApiResult.SignedOut
}

private fun <T> IntegrationApiResult<T>.toLandingResult(): ApiResult<T> = when (this) {
    is IntegrationApiResult.Ok -> ApiResult.Ok(value)
    is IntegrationApiResult.Refused -> ApiResult.Refused(code, message)
    is IntegrationApiResult.Failed -> ApiResult.Failed(reason)
    IntegrationApiResult.SignedOut -> ApiResult.SignedOut
}
