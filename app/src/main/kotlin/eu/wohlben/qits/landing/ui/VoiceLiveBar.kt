package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.voice.VoiceLiveState

/**
 * Persistent Voice Live control bar rendered above the bottom `NavigationBar` in [PanesScreen]
 * across all tabs (`Work`, `Release requests`, `Agents`, `Web`, `Phone`).
 */
@Composable
fun VoiceLiveBar(
    state: VoiceLiveState,
    onToggleMute: () -> Unit,
    onStop: () -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state is VoiceLiveState.Idle) return
    val isError = state is VoiceLiveState.Error
    val containerColor = if (isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }
    val contentColor = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onPrimaryContainer
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = containerColor,
        contentColor = contentColor,
        tonalElevation = 4.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_mic),
                    contentDescription = null,
                )
                Column(modifier = Modifier.weight(1f)) {
                    val title = when (state) {
                        is VoiceLiveState.Connecting -> state.agent.title
                        is VoiceLiveState.Live -> state.agent.title
                        is VoiceLiveState.Error -> state.agent?.title ?: stringResource(R.string.voice_status_live)
                        VoiceLiveState.Idle -> ""
                    }
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = when (state) {
                        is VoiceLiveState.Connecting -> stringResource(R.string.voice_status_connecting)
                        is VoiceLiveState.Live -> if (state.muted) {
                            stringResource(R.string.voice_status_muted)
                        } else {
                            stringResource(R.string.voice_status_live)
                        }
                        is VoiceLiveState.Error -> state.message
                        VoiceLiveState.Idle -> ""
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = if (isError) 3 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (state is VoiceLiveState.Live && state.hint != null) {
                        Text(
                            text = state.hint,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                when (state) {
                    is VoiceLiveState.Live -> {
                        FilledTonalButton(onClick = onToggleMute) {
                            Text(stringResource(if (state.muted) R.string.voice_unmute else R.string.voice_mute))
                        }
                        TextButton(onClick = onStop) {
                            Text(stringResource(R.string.voice_stop))
                        }
                    }

                    is VoiceLiveState.Connecting -> {
                        TextButton(onClick = onStop) {
                            Text(stringResource(R.string.voice_stop))
                        }
                    }

                    is VoiceLiveState.Error -> {
                        TextButton(onClick = onDismissError) {
                            Text(stringResource(R.string.dismiss))
                        }
                    }

                    VoiceLiveState.Idle -> Unit
                }
            }
            HorizontalDivider()
        }
    }
}
