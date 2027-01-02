package eu.wohlben.qits.landing.pitch

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.wohlben.qits.landing.R

private const val MAX_INLINE_VERSIONS = 3

/**
 * Synchronizes [PitchOverlayHandle.state] (and optional [forceSuppress]) into [overlayStore]
 * inside its own leaf recomposition scope so overlay bitmap updates redraw targeted
 * [Modifier.qitsPitchTarget] nodes without recomposing the caller's surrounding tree (qits-6184).
 */
@Composable
fun SyncPitchOverlayStore(
    pitchOverlay: PitchOverlayHandle?,
    overlayStore: PitchOverlayStore,
    forceSuppress: Boolean = false,
) {
    if (pitchOverlay == null) {
        SideEffect { overlayStore.clear() }
        return
    }
    // Read `.value` eagerly during this leaf composition (never via a Kotlin `by` delegate
    // deferred into the SideEffect lambda) so every state emission invalidates this scope and
    // triggers SideEffect to synchronize overlayStore.
    val currentState = pitchOverlay.state.collectAsState().value
    SideEffect {
        overlayStore.syncFrom(currentState, forceSuppress = forceSuppress)
    }
}

/**
 * Compact floating preview pill displayed while an agent-pitched PNG overlay is active (qits-6184).
 *
 * Lets the user toggle between **Original** and **Pitch v1 / v2 / …**, inspect the active pitch
 * note, switch between multiple pitched targets when present, retry failed PNG loads, or dismiss
 * the overlay cleanly.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PitchPreviewPill(
    overlay: TargetPitchOverlay,
    onSelectOriginal: () -> Unit,
    onSelectVersion: (Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    activeCount: Int = 1,
    activeIndex: Int = 0,
    targetVisibleOnScreen: Boolean = true,
    onCycleTarget: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
) {
    val pitches = overlay.pitches
    if (pitches.isEmpty()) return

    val selectedVersion = (overlay.mode as? PitchViewMode.Pitch)?.version
    val targetDisplayName = overlay.label?.takeIf { it.isNotBlank() } ?: overlay.targetId
    val note = overlay.selectedPitch?.note
    val showTargetMeta = activeCount > 1 || !targetVisibleOnScreen
    val showStatusRow = showTargetMeta || overlay.loadingBitmap || overlay.error != null || note != null

    Surface(
        modifier = modifier.testTag("pitch_preview_pill"),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 6.dp,
        shadowElevation = 6.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FlowRow(
                    modifier = Modifier.weight(1f, fill = false),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    PitchPillSegment(
                        text = stringResource(R.string.pitch_overlay_original),
                        selected = overlay.mode == PitchViewMode.Original,
                        onClick = onSelectOriginal,
                        modifier = Modifier.testTag("pitch_pill_original"),
                    )

                    if (pitches.size <= MAX_INLINE_VERSIONS) {
                        for (pitch in pitches) {
                            PitchPillSegment(
                                text = stringResource(R.string.pitch_overlay_version, pitch.version),
                                selected = selectedVersion == pitch.version,
                                onClick = { onSelectVersion(pitch.version) },
                                modifier = Modifier.testTag("pitch_pill_version_${pitch.version}"),
                            )
                        }
                    } else {
                        CompactVersionSelector(
                            pitches = pitches,
                            selectedVersion = selectedVersion,
                            onSelectVersion = onSelectVersion,
                        )
                    }
                }

                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(32.dp)
                        .testTag("pitch_pill_dismiss"),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = stringResource(R.string.pitch_overlay_dismiss),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            if (showStatusRow) {
                Row(
                    modifier = Modifier.padding(start = 2.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (activeCount > 1 && onCycleTarget != null) {
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(role = Role.Button, onClick = onCycleTarget)
                                .testTag("pitch_pill_target_switcher"),
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.pitch_overlay_target_counter,
                                    activeIndex + 1,
                                    activeCount,
                                    targetDisplayName,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    } else if (!targetVisibleOnScreen) {
                        Text(
                            text = stringResource(R.string.pitch_overlay_offscreen_target, targetDisplayName),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("pitch_pill_target_label"),
                        )
                    }

                    when {
                        overlay.loadingBitmap -> {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                strokeWidth = 1.5.dp,
                            )
                            Text(
                                text = stringResource(R.string.pitch_overlay_loading),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("pitch_pill_loading"),
                            )
                        }
                        overlay.error != null -> {
                            Text(
                                text = overlay.error,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .testTag("pitch_pill_error"),
                            )
                            if (onRetry != null) {
                                TextButton(
                                    onClick = onRetry,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier
                                        .heightIn(min = 24.dp)
                                        .testTag("pitch_pill_retry"),
                                ) {
                                    Text(
                                        text = stringResource(R.string.retry),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                        }
                        note != null -> {
                            Text(
                                text = note,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("pitch_pill_note"),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactVersionSelector(
    pitches: List<AgentImagePitch>,
    selectedVersion: Int?,
    onSelectVersion: (Int) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val activeIdx = selectedVersion?.let { ver -> pitches.indexOfFirst { it.version == ver } }
        ?.takeIf { it >= 0 }
        ?: (pitches.size - 1)
    val displayPitch = pitches[activeIdx]
    val canPrev = activeIdx > 0
    val canNext = activeIdx < pitches.lastIndex

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        PitchPillSegment(
            text = "‹",
            selected = false,
            enabled = canPrev,
            contentDescription = stringResource(R.string.pitch_overlay_prev_version),
            onClick = { if (canPrev) onSelectVersion(pitches[activeIdx - 1].version) },
            modifier = Modifier.testTag("pitch_pill_prev_version"),
        )
        Box {
            PitchPillSegment(
                text = stringResource(R.string.pitch_overlay_version, displayPitch.version),
                selected = selectedVersion != null,
                onClick = {
                    if (selectedVersion == null) {
                        onSelectVersion(displayPitch.version)
                    } else {
                        menuOpen = true
                    }
                },
                modifier = Modifier.testTag("pitch_pill_version_menu"),
            )
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
            ) {
                for (pitch in pitches) {
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    text = stringResource(R.string.pitch_overlay_version, pitch.version),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (pitch.version == selectedVersion) FontWeight.Bold else FontWeight.Normal,
                                )
                                pitch.note?.let { pitchNote ->
                                    Text(
                                        text = pitchNote,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        },
                        onClick = {
                            menuOpen = false
                            onSelectVersion(pitch.version)
                        },
                        modifier = Modifier.testTag("pitch_pill_version_${pitch.version}"),
                    )
                }
            }
        }
        PitchPillSegment(
            text = "›",
            selected = false,
            enabled = canNext,
            contentDescription = stringResource(R.string.pitch_overlay_next_version),
            onClick = { if (canNext) onSelectVersion(pitches[activeIdx + 1].version) },
            modifier = Modifier.testTag("pitch_pill_next_version"),
        )
    }
}

@Composable
private fun PitchPillSegment(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String? = null,
) {
    val containerColor = when {
        selected -> MaterialTheme.colorScheme.primary
        enabled -> MaterialTheme.colorScheme.surfaceVariant
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
    }
    val contentColor = when {
        selected -> MaterialTheme.colorScheme.onPrimary
        enabled -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    }
    Surface(
        modifier = modifier
            .heightIn(min = 32.dp)
            .clip(RoundedCornerShape(16.dp))
            .semantics {
                this.selected = selected
                if (contentDescription != null) {
                    this.contentDescription = contentDescription
                }
            }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
