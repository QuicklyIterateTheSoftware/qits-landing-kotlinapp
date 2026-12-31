package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.agents.AgentSummary
import eu.wohlben.qits.landing.panes.Panes
import eu.wohlben.qits.landing.voice.VoiceLiveState

/**
 * Active agents across all projects with native Voice Live start/stop controls (qits-6084).
 */
@Composable
fun AgentsScreen(
    panes: Panes,
    voiceState: VoiceLiveState,
    permissionNotice: String?,
    onRetry: () -> Unit,
    onStartVoice: (AgentSummary) -> Unit,
    onStopVoice: () -> Unit,
    onOpenInWeb: ((AgentSummary) -> Unit)? = null,
) {
    val agents by panes.agents.collectAsState()
    val activeVoiceAgentId = when (voiceState) {
        is VoiceLiveState.Connecting -> voiceState.agent.agentId
        is VoiceLiveState.Live -> voiceState.agent.agentId
        else -> null
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = stringResource(R.string.tab_agents), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = onRetry) { Text(stringResource(R.string.agents_refresh)) }
        }
        permissionNotice?.let { notice ->
            ErrorText(
                text = notice,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        LoadedPane(agents, onRetry) { listed ->
            if (listed.isEmpty()) {
                EmptyNote(stringResource(R.string.agents_none))
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(listed, key = { it.agentId }) { agent ->
                        AgentRow(
                            agent = agent,
                            voiceActiveForAgent = activeVoiceAgentId == agent.agentId,
                            onStartVoice = { onStartVoice(agent) },
                            onStopVoice = onStopVoice,
                            onOpenInWeb = onOpenInWeb?.let { open -> { open(agent) } },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentRow(
    agent: AgentSummary,
    voiceActiveForAgent: Boolean,
    onStartVoice: () -> Unit,
    onStopVoice: () -> Unit,
    onOpenInWeb: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val metadata = listOfNotNull(
        agent.project,
        agent.roleLabel.takeIf { it.isNotEmpty() },
        agent.workspaceRowId?.let { stringResource(R.string.agents_workspace, it) },
    ).joinToString(" · ")

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = if (voiceActiveForAgent) colors.secondaryContainer else colors.surface,
    ) {
        Column {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = agent.title,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    HarnessBadge(agent.harness)
                }
                agent.entityTitle?.trim()?.takeIf { it.isNotEmpty() && it != agent.title }?.let {
                    Text(text = it, style = MaterialTheme.typography.bodyMedium)
                }
                if (metadata.isNotEmpty()) {
                    Quiet(metadata)
                }
                if (agent.statusSummary.isNotEmpty()) {
                    Quiet(agent.statusSummary)
                }
                if (!agent.supportsVoiceLive && !voiceActiveForAgent) {
                    Quiet(disabledVoiceReason(agent))
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (voiceActiveForAgent) {
                        FilledTonalButton(onClick = onStopVoice) {
                            Text(stringResource(R.string.voice_stop_button))
                        }
                    } else {
                        Button(
                            onClick = onStartVoice,
                            enabled = agent.supportsVoiceLive,
                        ) {
                            Text(stringResource(R.string.voice_start))
                        }
                    }
                    onOpenInWeb?.let { open ->
                        TextButton(onClick = open) {
                            Text(stringResource(R.string.agents_open_in_web))
                        }
                    }
                }
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun HarnessBadge(harness: String) {
    val isAgy = harness == "AGY"
    Surface(
        color = if (isAgy) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            text = harness,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = if (isAgy) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun disabledVoiceReason(agent: AgentSummary): String = when {
    agent.harness != "AGY" -> stringResource(R.string.voice_disabled_harness)
    agent.runState != "RUNNING" -> stringResource(R.string.voice_disabled_not_running)
    else -> stringResource(R.string.voice_disabled_inactive)
}
