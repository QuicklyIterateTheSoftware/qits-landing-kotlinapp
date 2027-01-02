package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.OutlinedButton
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
import eu.wohlben.qits.landing.pitch.qitsPitchTarget
import eu.wohlben.qits.landing.terminal.TerminalAgentRef
import eu.wohlben.qits.landing.terminal.TerminalStreamState
import eu.wohlben.qits.landing.voice.VoiceLiveState

/**
 * Active agents across all projects with native Voice Live controls (qits-6084) and native
 * read-only streaming terminal view (qits-6085, no WebView).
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
    selectedTerminalAgent: TerminalAgentRef? = null,
    terminalState: TerminalStreamState? = null,
    onOpenTerminal: ((AgentSummary) -> Unit)? = null,
    onCloseTerminal: () -> Unit = {},
    onReconnectTerminal: () -> Unit = {},
) {
    val agents by panes.agents.collectAsState()
    val activeVoiceAgentId = when (voiceState) {
        is VoiceLiveState.Connecting -> voiceState.agent.agentId
        is VoiceLiveState.Live -> voiceState.agent.agentId
        else -> null
    }
    val terminalOpen = selectedTerminalAgent != null && terminalState != null

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .qitsPitchTarget(targetId = "agents.header", label = "Agents header")
                .padding(horizontal = 16.dp, vertical = 8.dp),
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
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(if (terminalOpen) 0.42f else 1f),
        ) {
            LoadedPane(agents, onRetry) { listed ->
                if (listed.isEmpty()) {
                    EmptyNote(stringResource(R.string.agents_none))
                } else {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(listed, key = { it.agentId }) { agent ->
                            val isTerminalOpenForAgent = selectedTerminalAgent?.agentId == agent.agentId
                            AgentRow(
                                agent = agent,
                                voiceActiveForAgent = activeVoiceAgentId == agent.agentId,
                                terminalOpenForAgent = isTerminalOpenForAgent,
                                onStartVoice = { onStartVoice(agent) },
                                onStopVoice = onStopVoice,
                                onToggleTerminal = onOpenTerminal?.let { open ->
                                    {
                                        if (isTerminalOpenForAgent) onCloseTerminal() else open(agent)
                                    }
                                },
                                onOpenInWeb = onOpenInWeb?.let { open -> { open(agent) } },
                            )
                        }
                    }
                }
            }
        }
        if (terminalOpen) {
            HorizontalDivider()
            NativeTerminalPane(
                state = terminalState,
                title = selectedTerminalAgent.title,
                onReconnect = onReconnectTerminal,
                onClose = onCloseTerminal,
                modifier = Modifier.fillMaxWidth().weight(0.58f),
            )
        }
    }
}

@Composable
private fun AgentRow(
    agent: AgentSummary,
    voiceActiveForAgent: Boolean,
    terminalOpenForAgent: Boolean,
    onStartVoice: () -> Unit,
    onStopVoice: () -> Unit,
    onToggleTerminal: (() -> Unit)?,
    onOpenInWeb: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val metadata = listOfNotNull(
        agent.project,
        agent.roleLabel.takeIf { it.isNotEmpty() },
        agent.workspaceRowId?.let { stringResource(R.string.agents_workspace, it) },
    ).joinToString(" · ")

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .qitsPitchTarget(targetId = "agents.card.${agent.agentId}", label = agent.title),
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
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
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
                    onToggleTerminal?.let { toggle ->
                        if (terminalOpenForAgent) {
                            FilledTonalButton(onClick = toggle) {
                                Text(stringResource(R.string.terminal_hide))
                            }
                        } else {
                            OutlinedButton(
                                onClick = toggle,
                                enabled = agent.supportsTerminal,
                            ) {
                                Text(stringResource(R.string.terminal_open))
                            }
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
    val voiceSupported = AgentSummary.isVoiceLiveHarness(harness)
    Surface(
        color = if (voiceSupported) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            text = harness,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = if (voiceSupported) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun disabledVoiceReason(agent: AgentSummary): String = when {
    !AgentSummary.isVoiceLiveHarness(agent.harness) -> stringResource(R.string.voice_disabled_harness)
    agent.runState != "RUNNING" -> stringResource(R.string.voice_disabled_not_running)
    else -> stringResource(R.string.voice_disabled_inactive)
}
