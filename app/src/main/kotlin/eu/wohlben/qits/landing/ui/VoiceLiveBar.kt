package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.pitch.qitsPitchTarget
import eu.wohlben.qits.landing.voice.VoiceLiveState

/**
 * Voice Live control bar rendered above the bottom `NavigationBar` in [PanesScreen]:
 * - Shown on the Agents tab while Voice Live is `Connecting` or `Live` (qits-6085).
 * - Shown on any tab when Voice Live surfaces a dismissible `Error`.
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
        modifier = modifier
            .fillMaxWidth()
            .qitsPitchTarget(targetId = "voice.live_bar", label = "Voice Live bar")
            .testTag("voice_live_bar"),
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
                when (state) {
                    is VoiceLiveState.Live -> {
                        val micIcon = if (state.muted) R.drawable.ic_mic_off else R.drawable.ic_mic
                        val micDescription = stringResource(if (state.muted) R.string.voice_unmute else R.string.voice_mute)
                        val micContainer = if (state.muted) {
                            MaterialTheme.colorScheme.surfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        }
                        val micContent = if (state.muted) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onError
                        }
                        FilledIconButton(
                            onClick = onToggleMute,
                            modifier = Modifier
                                .qitsPitchTarget(targetId = "voice.mic_toggle", label = "Voice mic toggle")
                                .testTag("voice_bar_mic_toggle"),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = micContainer,
                                contentColor = micContent,
                            ),
                        ) {
                            Icon(
                                painter = painterResource(micIcon),
                                contentDescription = micDescription,
                            )
                        }
                    }

                    is VoiceLiveState.Connecting -> {
                        FilledIconButton(
                            onClick = {},
                            enabled = false,
                            modifier = Modifier.testTag("voice_bar_mic_toggle"),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                disabledContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                disabledContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            ),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_mic),
                                contentDescription = stringResource(R.string.voice_status_connecting),
                            )
                        }
                    }

                    is VoiceLiveState.Error -> {
                        Icon(
                            painter = painterResource(R.drawable.ic_mic_off),
                            contentDescription = null,
                        )
                    }

                    VoiceLiveState.Idle -> Unit
                }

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
                    is VoiceLiveState.Live, is VoiceLiveState.Connecting -> {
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
