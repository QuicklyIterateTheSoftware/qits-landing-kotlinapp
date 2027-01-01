package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.unit.dp
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.update.ReleaseNotesResult
import eu.wohlben.qits.landing.update.VersionReleaseNotes

/** Identifies the version delta to display in [ReleaseNotesDialog]. */
data class ReleaseNotesRequest(
    val previousVersion: String?,
    val newVersion: String,
)

private sealed interface ReleaseNotesUiState {
    data object Loading : ReleaseNotesUiState
    data class Settled(val result: ReleaseNotesResult) : ReleaseNotesUiState
}

/** Lightweight parsed Markdown block for release notes rendering without third-party dependencies. */
internal sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Bullet(val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data object Rule : MarkdownBlock
}

internal fun parseMarkdownBlocks(markdown: String): List<MarkdownBlock> {
    val blocks = mutableListOf<MarkdownBlock>()
    val paragraphLines = mutableListOf<String>()

    fun flushParagraph() {
        if (paragraphLines.isNotEmpty()) {
            blocks.add(MarkdownBlock.Paragraph(paragraphLines.joinToString(" ")))
            paragraphLines.clear()
        }
    }

    for (rawLine in markdown.replace("\r\n", "\n").lines()) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) {
            flushParagraph()
            continue
        }
        val headingMatch = HEADING_REGEX.matchEntire(trimmed)
        if (headingMatch != null) {
            flushParagraph()
            blocks.add(MarkdownBlock.Heading(headingMatch.groupValues[1].length, headingMatch.groupValues[2].trim()))
            continue
        }
        if (RULE_REGEX.matches(trimmed)) {
            flushParagraph()
            blocks.add(MarkdownBlock.Rule)
            continue
        }
        val bulletMatch = BULLET_REGEX.matchEntire(trimmed)
        if (bulletMatch != null) {
            flushParagraph()
            blocks.add(MarkdownBlock.Bullet(bulletMatch.groupValues[1].trim()))
            continue
        }
        paragraphLines.add(trimmed)
    }
    flushParagraph()
    return blocks
}

private val HEADING_REGEX = Regex("^(#{1,6})\\s+(.+)$")
private val BULLET_REGEX = Regex("^[-*]\\s+(.+)$")
private val RULE_REGEX = Regex("^(-{3,}|\\*{3,}|_{3,})$")

internal fun renderInlineMarkdown(text: String, codeBackground: Color): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < text.length) {
        when {
            text[i] == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    val start = length
                    append(text.substring(i + 1, end))
                    addStyle(
                        SpanStyle(fontFamily = FontFamily.Monospace, background = codeBackground),
                        start,
                        length,
                    )
                    i = end + 1
                } else {
                    append(text[i])
                    i++
                }
            }
            text.startsWith("**", i) -> {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    val start = length
                    append(text.substring(i + 2, end))
                    addStyle(SpanStyle(fontWeight = FontWeight.Bold), start, length)
                    i = end + 2
                } else {
                    append("**")
                    i += 2
                }
            }
            text[i] == '_' || text[i] == '*' -> {
                val marker = text[i]
                val end = text.indexOf(marker, i + 1)
                val validBoundary = (i == 0 || !text[i - 1].isLetterOrDigit()) &&
                    end > i + 1 &&
                    (end + 1 == text.length || !text[end + 1].isLetterOrDigit())
                if (validBoundary) {
                    val start = length
                    append(text.substring(i + 1, end))
                    addStyle(SpanStyle(fontStyle = FontStyle.Italic), start, length)
                    i = end + 1
                } else {
                    append(marker)
                    i++
                }
            }
            else -> {
                append(text[i])
                i++
            }
        }
    }
}

/**
 * Scrollable modal dialog showing combined multi-version delta release notes fetched from
 * qits-artifacts. Cancels in-flight fetches automatically when dismissed.
 */
@Composable
fun ReleaseNotesDialog(
    request: ReleaseNotesRequest,
    load: suspend (previousVersion: String?, newVersion: String) -> ReleaseNotesResult,
    onDismiss: () -> Unit,
) {
    var attempt by remember(request) { mutableIntStateOf(0) }
    var uiState by remember(request) { mutableStateOf<ReleaseNotesUiState>(ReleaseNotesUiState.Loading) }

    LaunchedEffect(request, attempt) {
        uiState = ReleaseNotesUiState.Loading
        uiState = ReleaseNotesUiState.Settled(load(request.previousVersion, request.newVersion))
    }

    AlertDialog(
        modifier = Modifier.testTag("release_notes_dialog"),
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.release_notes_title),
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    text = if (request.previousVersion != null) {
                        stringResource(R.string.release_notes_range, request.previousVersion, request.newVersion)
                    } else {
                        stringResource(R.string.release_notes_version, request.newVersion)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("release_notes_subtitle"),
                )
            }
        },
        text = {
            when (val current = uiState) {
                ReleaseNotesUiState.Loading -> Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(modifier = Modifier.testTag("release_notes_loading"))
                }
                is ReleaseNotesUiState.Settled -> when (val result = current.result) {
                    ReleaseNotesResult.Empty -> Text(
                        text = stringResource(R.string.release_notes_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("release_notes_empty"),
                    )
                    ReleaseNotesResult.NeedsSignIn -> Text(
                        text = stringResource(R.string.release_notes_needs_sign_in),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("release_notes_needs_sign_in"),
                    )
                    is ReleaseNotesResult.Failed -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ErrorText(
                            text = stringResource(R.string.release_notes_failed, result.reason),
                            modifier = Modifier.testTag("release_notes_error"),
                        )
                        TextButton(
                            onClick = { attempt++ },
                            modifier = Modifier.testTag("release_notes_retry"),
                        ) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                    is ReleaseNotesResult.Loaded -> SelectionContainer {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 420.dp)
                                .verticalScroll(rememberScrollState())
                                .testTag("release_notes_content"),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            result.entries.forEachIndexed { index, entry ->
                                if (index > 0) {
                                    HorizontalDivider()
                                }
                                VersionReleaseNotesSection(entry)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("release_notes_close"),
            ) {
                Text(stringResource(R.string.release_notes_close))
            }
        },
    )
}

@Composable
private fun VersionReleaseNotesSection(entry: VersionReleaseNotes) {
    val codeBackground = MaterialTheme.colorScheme.surfaceVariant
    val blocks = remember(entry.markdown) { parseMarkdownBlocks(entry.markdown) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = entry.version,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        entry.publishedAt?.let { published ->
            Quiet(localTime(published))
        }
        for (block in blocks) {
            when (block) {
                is MarkdownBlock.Heading -> Text(
                    text = renderInlineMarkdown(block.text, codeBackground),
                    style = if (block.level <= 2) {
                        MaterialTheme.typography.titleSmall
                    } else {
                        MaterialTheme.typography.labelLarge
                    },
                    modifier = Modifier.padding(top = 6.dp),
                )
                is MarkdownBlock.Bullet -> Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(start = 4.dp),
                ) {
                    Text(text = "•", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = renderInlineMarkdown(block.text, codeBackground),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                }
                is MarkdownBlock.Paragraph -> Text(
                    text = renderInlineMarkdown(block.text, codeBackground),
                    style = MaterialTheme.typography.bodyMedium,
                )
                MarkdownBlock.Rule -> HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            }
        }
    }
}
