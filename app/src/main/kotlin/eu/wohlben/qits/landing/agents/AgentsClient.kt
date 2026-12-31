package eu.wohlben.qits.landing.agents

import eu.wohlben.qits.landing.api.ApiResult
import eu.wohlben.qits.landing.api.EstateApi
import eu.wohlben.qits.landing.api.map
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/** One agent from `GET /workspaces/api/agents?state=ACTIVE`. */
@Serializable
data class AgentSummary(
    val agentId: String,
    val state: String,
    val runState: String,
    val harness: String,
    val workspaceRowId: Long? = null,
    val repositoryName: String? = null,
    val repositoryProjectSlug: String? = null,
    val projectSlug: String? = null,
    val entityId: String? = null,
    val entityTitle: String? = null,
    val entityStatus: String? = null,
    val phase: String? = null,
    val kind: String? = null,
    val name: String? = null,
    val displayName: String? = null,
    val sessionName: String? = null,
    val activity: String? = null,
    val waitingOn: String? = null,
    val adhoc: Boolean = false,
    val leader: String? = null,
    val host: String? = null,
) {
    /** Display title precedence matching qits-landing-app (`agentTitle`). */
    val title: String
        get() = sessionName?.trim()?.takeIf { it.isNotEmpty() }
            ?: entityId?.trim()?.takeIf { it.isNotEmpty() }
            ?: displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: name?.trim()?.takeIf { it.isNotEmpty() }
            ?: agentId.take(8)

    /** Project label precedence (`projectOfAgent`). */
    val project: String?
        get() = projectSlug?.trim()?.takeIf { it.isNotEmpty() }
            ?: repositoryProjectSlug?.trim()?.takeIf { it.isNotEmpty() }
            ?: entityId?.trim()?.takeIf { '-' in it }?.substringBeforeLast('-')?.takeIf { it.isNotEmpty() }

    /** Whether native Voice Live can be started on this agent right now. */
    val supportsVoiceLive: Boolean
        get() = state == "ACTIVE" && runState == "RUNNING" && isVoiceLiveHarness(harness)

    /** Whether the native read-only streaming terminal can attach to this agent right now. */
    val supportsTerminal: Boolean
        get() = state == "ACTIVE" && runState == "RUNNING"

    /** Human-readable role or kind label (ad-hoc + host, standing, worker). */
    val roleLabel: String
        get() = when {
            adhoc -> host?.trim()?.takeIf { it.isNotEmpty() }?.let { "Ad-hoc · $it" } ?: "Ad-hoc"
            !kind.isNullOrBlank() -> formatWord(kind)
            !entityId.isNullOrBlank() -> "Worker"
            else -> ""
        }

    /** Concise status summary combining run state, phase, activity, and wait reason. */
    val statusSummary: String
        get() {
            val parts = buildList {
                add(formatWord(runState))
                phase?.trim()?.takeIf { it.isNotEmpty() && !it.equals(runState, ignoreCase = true) }?.let {
                    add(formatWord(it))
                }
                activity?.trim()?.takeIf { it.isNotEmpty() }?.let { add(formatWord(it)) }
                waitingOn?.trim()?.takeIf { it.isNotEmpty() }?.let { add("Waiting on $it") }
            }
            return parts.joinToString(" · ")
        }

    private fun formatWord(raw: String): String =
        raw.trim().lowercase().replace('_', ' ').replaceFirstChar(Char::uppercase)

    companion object {
        const val HARNESS_AGY = "AGY"
        const val HARNESS_CLAUDE = "CLAUDE"

        fun isVoiceLiveHarness(harness: String): Boolean =
            harness == HARNESS_AGY || harness == HARNESS_CLAUDE
    }
}

/**
 * qits-workspaces' read of active agents across all projects (`listAgents?state=ACTIVE`), used by
 * the native Agents tab (qits-6084).
 */
class AgentsClient(private val api: EstateApi) {
    suspend fun active(): ApiResult<List<AgentSummary>> =
        api.get(
            api.url("workspaces/api/agents", query = mapOf("state" to "ACTIVE")),
            AgentList.serializer(),
        ).map { it.agents }

    @Serializable
    private class AgentList(val agents: List<AgentSummary> = emptyList())

    companion object {
        fun base(domain: String): HttpUrl = "https://workspaces.qits.$domain/".toHttpUrl()
    }
}
