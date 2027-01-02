package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import eu.wohlben.qits.integrations.android.pitch.qitsPitchTarget
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.terminal.AnsiColors
import eu.wohlben.qits.landing.terminal.TerminalConnectionStatus
import eu.wohlben.qits.landing.terminal.TerminalLine
import eu.wohlben.qits.landing.terminal.TerminalStreamState

private val TERMINAL_BG = Color(AnsiColors.DEFAULT_BG)
private val TERMINAL_HEADER_BG = Color(0xFF181B22)
private val TERMINAL_FG = Color(AnsiColors.DEFAULT_FG)
private val TERMINAL_MUTED = Color(0xFF9AA3B2)
private val TERMINAL_DIVIDER = Color(0xFF2A2F3A)
private val STATUS_LIVE_BG = Color(0xFF1B3A2A)
private val STATUS_LIVE_FG = Color(0xFF69DB7C)
private val STATUS_WARN_BG = Color(0xFF3E3118)
private val STATUS_WARN_FG = Color(0xFFFFD43B)
private val STATUS_ERR_BG = Color(0xFF421C22)
private val STATUS_ERR_FG = Color(0xFFFF6B6B)
private val STATUS_MUTED_BG = Color(0xFF252A34)

/**
 * Native Compose streaming terminal pane rendered inside `AgentsScreen` without WebView (qits-6085).
 *
 * Uses a dark monospace surface so ANSI SGR colors remain legible in both light and dark themes,
 * auto-follows incoming output at the tail, pauses auto-follow when the user scrolls up, and offers
 * a compact Jump-to-bottom control (`terminal_jump_to_bottom`).
 */
@Composable
fun NativeTerminalPane(
    state: TerminalStreamState,
    title: String,
    onReconnect: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val agentKey = state.agent?.agentId ?: title
    var autoFollow by remember(agentKey) { mutableStateOf(true) }
    var programmaticScroll by remember(agentKey) { mutableStateOf(false) }
    var lastAutoScrolledRevision by remember(agentKey) { mutableLongStateOf(-1L) }
    var lastAutoScrolledViewportHeight by remember(agentKey) { mutableIntStateOf(-1) }

    val viewportHeight by remember(listState) {
        derivedStateOf { listState.layoutInfo.viewportSize.height }
    }
    val laidOutCount by remember(listState) {
        derivedStateOf { listState.layoutInfo.totalItemsCount }
    }
    val currentRevision by rememberUpdatedState(state.revision)
    val currentLineCount by rememberUpdatedState(state.lines.size)

    LaunchedEffect(listState, agentKey) {
        snapshotFlow {
            ScrollSample(
                scrolling = listState.isScrollInProgress,
                canScrollForward = listState.canScrollForward,
                totalItems = listState.layoutInfo.totalItemsCount,
                viewportHeight = listState.layoutInfo.viewportSize.height,
                programmatic = programmaticScroll,
                autoScrolledRevision = lastAutoScrolledRevision,
                autoScrolledViewportHeight = lastAutoScrolledViewportHeight,
                revision = currentRevision,
                lineCount = currentLineCount,
            )
        }.collect { sample ->
            if (sample.programmatic || sample.totalItems == 0 || sample.lineCount == 0) {
                return@collect
            }
            if (sample.scrolling) {
                autoFollow = !sample.canScrollForward
                if (autoFollow && sample.totalItems == sample.lineCount) {
                    lastAutoScrolledRevision = sample.revision
                    lastAutoScrolledViewportHeight = sample.viewportHeight
                }
            } else if (
                autoFollow &&
                sample.canScrollForward &&
                sample.totalItems == sample.lineCount &&
                sample.autoScrolledRevision == sample.revision &&
                sample.autoScrolledViewportHeight == sample.viewportHeight
            ) {
                // Any non-programmatic move away from the tail after auto-follow settled on the
                // current revision and viewport height (including touch flicks, keyboard scroll,
                // or semantics ScrollToIndex) pauses auto-follow reliably even when snapshotFlow
                // conflates intermediate scroll positions.
                autoFollow = false
            } else if (
                !autoFollow &&
                !sample.canScrollForward &&
                sample.totalItems == sample.lineCount
            ) {
                autoFollow = true
                lastAutoScrolledRevision = sample.revision
                lastAutoScrolledViewportHeight = sample.viewportHeight
            }
        }
    }

    LaunchedEffect(state.revision, state.lines.size, laidOutCount, autoFollow, viewportHeight) {
        if (autoFollow && state.lines.isNotEmpty() && laidOutCount == state.lines.size && viewportHeight > 0) {
            programmaticScroll = true
            try {
                listState.scrollToItem(state.lines.lastIndex)
                if (listState.canScrollForward) {
                    listState.scrollBy(100_000f)
                }
                lastAutoScrolledRevision = state.revision
                lastAutoScrolledViewportHeight = listState.layoutInfo.viewportSize.height
            } finally {
                programmaticScroll = false
            }
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .qitsPitchTarget(targetId = "agents.terminal", label = "Terminal pane")
            .testTag("native_terminal_pane"),
        color = TERMINAL_BG,
        contentColor = TERMINAL_FG,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            TerminalHeader(
                title = title,
                status = state.status,
                onReconnect = onReconnect,
                onClose = onClose,
            )
            HorizontalDivider(color = TERMINAL_DIVIDER)
            val errorStatus = state.status as? TerminalConnectionStatus.Error
            if (errorStatus != null) {
                Text(
                    text = errorStatus.message,
                    color = STATUS_ERR_FG,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(STATUS_ERR_BG)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                if (state.lines.isEmpty()) {
                    val placeholder = when (state.status) {
                        TerminalConnectionStatus.Connecting -> stringResource(R.string.terminal_status_connecting)
                        is TerminalConnectionStatus.Reconnecting -> stringResource(R.string.terminal_status_reconnecting)
                        TerminalConnectionStatus.Live -> stringResource(R.string.terminal_waiting_output)
                        TerminalConnectionStatus.Ended -> stringResource(R.string.terminal_status_ended)
                        TerminalConnectionStatus.Lost -> stringResource(R.string.terminal_status_lost)
                        is TerminalConnectionStatus.Error -> ""
                        TerminalConnectionStatus.Idle -> ""
                    }
                    if (placeholder.isNotEmpty()) {
                        Text(
                            text = placeholder,
                            color = TERMINAL_MUTED,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().testTag("terminal_output"),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        itemsIndexed(
                            items = state.lines,
                            key = { index, _ -> index },
                        ) { _, line ->
                            val styled = remember(line) { line.toAnnotatedString() }
                            Text(
                                text = styled,
                                color = TERMINAL_FG,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                minLines = 1,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                if (!autoFollow && state.lines.isNotEmpty()) {
                    FilledTonalButton(
                        onClick = {
                            lastAutoScrolledRevision = -1L
                            autoFollow = true
                        },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(10.dp)
                            .testTag("terminal_jump_to_bottom"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.terminal_jump_to_bottom),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TerminalHeader(
    title: String,
    status: TerminalConnectionStatus,
    onReconnect: () -> Unit,
    onClose: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .qitsPitchTarget(targetId = "agents.terminal_header", label = "Terminal header")
            .background(TERMINAL_HEADER_BG)
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            color = TERMINAL_FG,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        TerminalStatusBadge(status)
        if (status is TerminalConnectionStatus.Lost ||
            status is TerminalConnectionStatus.Error ||
            status is TerminalConnectionStatus.Ended
        ) {
            TextButton(
                onClick = onReconnect,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Text(
                    text = stringResource(R.string.terminal_reconnect),
                    color = Color(0xFF74C0FC),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        TextButton(
            onClick = onClose,
            modifier = Modifier.testTag("terminal_close"),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
        ) {
            Text(
                text = stringResource(R.string.terminal_close),
                color = TERMINAL_MUTED,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun TerminalStatusBadge(status: TerminalConnectionStatus) {
    val (label, bg, fg) = when (status) {
        TerminalConnectionStatus.Connecting -> Triple(
            stringResource(R.string.terminal_status_connecting),
            STATUS_WARN_BG,
            STATUS_WARN_FG,
        )
        TerminalConnectionStatus.Live -> Triple(
            stringResource(R.string.terminal_status_live),
            STATUS_LIVE_BG,
            STATUS_LIVE_FG,
        )
        is TerminalConnectionStatus.Reconnecting -> Triple(
            stringResource(R.string.terminal_status_reconnecting),
            STATUS_WARN_BG,
            STATUS_WARN_FG,
        )
        TerminalConnectionStatus.Ended -> Triple(
            stringResource(R.string.terminal_status_ended),
            STATUS_MUTED_BG,
            TERMINAL_MUTED,
        )
        TerminalConnectionStatus.Lost -> Triple(
            stringResource(R.string.terminal_status_lost),
            STATUS_ERR_BG,
            STATUS_ERR_FG,
        )
        is TerminalConnectionStatus.Error -> Triple(
            stringResource(R.string.terminal_status_error),
            STATUS_ERR_BG,
            STATUS_ERR_FG,
        )
        TerminalConnectionStatus.Idle -> Triple("", STATUS_MUTED_BG, TERMINAL_MUTED)
    }
    if (label.isEmpty()) return
    Surface(
        color = bg,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            text = label,
            color = fg,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

private fun TerminalLine.toAnnotatedString(): AnnotatedString {
    if (spans.isEmpty()) return AnnotatedString("")
    return buildAnnotatedString {
        for (span in spans) {
            val s = span.style
            val baseFg = s.fg?.let { Color(it) } ?: TERMINAL_FG
            val baseBg = s.bg?.let { Color(it) } ?: Color.Unspecified
            val resolvedFg = if (s.reverse) {
                if (baseBg == Color.Unspecified) TERMINAL_BG else baseBg
            } else {
                baseFg
            }
            val resolvedBg = if (s.reverse) baseFg else baseBg
            val finalFg = if (s.dim) resolvedFg.copy(alpha = 0.6f) else resolvedFg
            withStyle(
                SpanStyle(
                    color = finalFg,
                    background = resolvedBg,
                    fontWeight = if (s.bold) FontWeight.Bold else null,
                    fontStyle = if (s.italic) FontStyle.Italic else null,
                    textDecoration = if (s.underline) TextDecoration.Underline else null,
                ),
            ) {
                append(span.text)
            }
        }
    }
}

private data class ScrollSample(
    val scrolling: Boolean,
    val canScrollForward: Boolean,
    val totalItems: Int,
    val viewportHeight: Int,
    val programmatic: Boolean,
    val autoScrolledRevision: Long,
    val autoScrolledViewportHeight: Int,
    val revision: Long,
    val lineCount: Int,
)
