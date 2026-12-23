package eu.wohlben.qits.landing.work

import eu.wohlben.qits.landing.api.ApiResult
import eu.wohlben.qits.landing.api.EstateApi
import eu.wohlben.qits.landing.api.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

@Serializable
data class Project(val id: String, val name: String, val slug: String)

/** One work item in the project's list, without its texts. [parent] is the parent's id. */
@Serializable
data class WorkEntry(
    val id: String,
    val qualifiedId: String,
    val title: String,
    val archetype: String,
    val status: String? = null,
    val parent: String? = null,
    val priority: Int = 0,
    val blocked: Boolean = false,
    val unmetNeeds: Int = 0,
)

@Serializable
data class WorkNeed(val qualifiedId: String, val title: String, val status: String, val met: Boolean = false)

/** One work item in full. [description] is Markdown. */
@Serializable
data class WorkItem(
    val qualifiedId: String,
    val title: String,
    val archetype: String,
    val status: String? = null,
    val description: String? = null,
    val impetus: String? = null,
    val assignee: String? = null,
    val blocked: Boolean = false,
    val acceptanceCriteria: List<String> = emptyList(),
    val needs: List<WorkNeed> = emptyList(),
)

/** One comment. [authorAgentOf] is the item whose agent wrote it, null for a person's. */
@Serializable
data class WorkComment(
    val id: String,
    val author: String? = null,
    val authorAgentOf: String? = null,
    val body: String = "",
    val createdAt: String,
)

/**
 * qits-projects' reads and the one write of the Work pane, the same operations as qits-landing-app's
 * project picker, `work/in-progress` and `work/detail/:id`: `listProjects`, `listProjectWork`,
 * `getWork`, `listWorkComments` and `addWorkComment`.
 */
class WorkClient(private val api: EstateApi) {
    suspend fun projects(): ApiResult<List<Project>> =
        api.get(api.url("projects/api/projects"), ProjectList.serializer()).map { list -> list.entries.map { it.project } }

    /** The project's items that are not VERIFIED, DONE or DROPPED: the whole tree is some 6 MB. */
    suspend fun active(projectId: String): ApiResult<List<WorkEntry>> =
        api.get(
            api.url("projects/api/projects", projectId, "work", query = mapOf("active" to "true")),
            WorkList.serializer(),
        ).map { it.entities }

    suspend fun item(qualifiedId: String): ApiResult<WorkItem> =
        api.get(api.url("projects/api/work", qualifiedId), WorkItem.serializer())

    /** The thread, oldest first. */
    suspend fun comments(qualifiedId: String): ApiResult<List<WorkComment>> =
        api.get(api.url("projects/api/work", qualifiedId, "comments"), Thread.serializer())
            .map { thread -> thread.entries.map { it.comment } }

    /** Adds a comment; its author is the signed-in person. */
    suspend fun addComment(qualifiedId: String, body: String): ApiResult<WorkComment> =
        api.post(
            api.url("projects/api/work", qualifiedId, "comments"),
            buildJsonObject { put("body", body) },
            CommentAnswer.serializer(),
        ).map { it.comment }

    @Serializable
    private class ProjectList(val entries: List<ProjectAnswer> = emptyList())

    @Serializable
    private class ProjectAnswer(val project: Project)

    @Serializable
    private class WorkList(val entities: List<WorkEntry> = emptyList())

    @Serializable
    private class Thread(val entries: List<CommentAnswer> = emptyList())

    @Serializable
    private class CommentAnswer(val comment: WorkComment)

    companion object {
        fun base(domain: String): HttpUrl = "https://projects.qits.$domain/".toHttpUrl()
    }
}
