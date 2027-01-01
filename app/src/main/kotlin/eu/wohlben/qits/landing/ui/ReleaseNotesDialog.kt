package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.update.OlderReleasesController
import eu.wohlben.qits.landing.update.OlderVersionsState
import eu.wohlben.qits.landing.update.ReleaseNotesResult
import eu.wohlben.qits.landing.update.ReleaseVersionSummary
import eu.wohlben.qits.landing.update.ReleaseVersionsResult
import eu.wohlben.qits.landing.update.SingleVersionNotesResult
import eu.wohlben.qits.landing.update.VersionNotesState
import eu.wohlben.qits.landing.update.VersionReleaseNotes
import kotlinx.coroutines.flow.distinctUntilChanged

/** Identifies the version delta to display in [ReleaseNotesDialog]. */
data class ReleaseNotesRequest(
    val previousVersion: String?,
    val newVersion: String,
)

private enum class ReleaseNotesMode { Delta, Older }

private sealed interface ReleaseNotesUiState {
    data object Loading : ReleaseNotesUiState
    data class Settled(val result: ReleaseNotesResult) : ReleaseNotesUiState
}

/**
 * Scrollable modal dialog showing combined multi-version delta release notes fetched from
 * qits-artifacts, with an Older releases action that switches to a lazily paginated list of all
 * published versions. Cancels in-flight fetches automatically when dismissed.
 */
@Composable
fun ReleaseNotesDialog(
    request: ReleaseNotesRequest,
    load: suspend (previousVersion: String?, newVersion: String) -> ReleaseNotesResult,
    onDismiss: () -> Unit,
    listVersions: suspend () -> ReleaseVersionsResult = { ReleaseVersionsResult.Empty },
    loadVersion: suspend (version: String, publishedAt: String?) -> SingleVersionNotesResult = { _, _ ->
        SingleVersionNotesResult.Empty
    },
) {
    var mode by remember(request) { mutableStateOf(ReleaseNotesMode.Delta) }
    var attempt by remember(request) { mutableIntStateOf(0) }
    var uiState by remember(request) { mutableStateOf<ReleaseNotesUiState>(ReleaseNotesUiState.Loading) }
    var olderController by remember(request) { mutableStateOf<OlderReleasesController?>(null) }
    val dialogScope = rememberCoroutineScope()

    if (mode == ReleaseNotesMode.Delta) {
        LaunchedEffect(request, attempt) {
            uiState = ReleaseNotesUiState.Loading
            uiState = ReleaseNotesUiState.Settled(load(request.previousVersion, request.newVersion))
        }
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
                    text = when (mode) {
                        ReleaseNotesMode.Older -> stringResource(R.string.release_notes_all_releases)
                        ReleaseNotesMode.Delta -> if (request.previousVersion != null) {
                            stringResource(R.string.release_notes_range, request.previousVersion, request.newVersion)
                        } else {
                            stringResource(R.string.release_notes_version, request.newVersion)
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("release_notes_subtitle"),
                )
            }
        },
        text = {
            when (mode) {
                ReleaseNotesMode.Delta -> DeltaReleaseNotesBody(
                    uiState = uiState,
                    onRetry = { attempt++ },
                )
                ReleaseNotesMode.Older -> {
                    val controller = olderController
                    if (controller != null) {
                        OlderReleasesBody(controller = controller)
                    }
                }
            }
        },
        dismissButton = if (mode == ReleaseNotesMode.Delta) {
            {
                TextButton(
                    onClick = {
                        val preSeeded = ((uiState as? ReleaseNotesUiState.Settled)?.result as? ReleaseNotesResult.Loaded)
                            ?.entries
                            .orEmpty()
                        val controller = OlderReleasesController(
                            scope = dialogScope,
                            listVersions = listVersions,
                            loadVersion = loadVersion,
                            initialEntries = preSeeded,
                        )
                        olderController = controller
                        mode = ReleaseNotesMode.Older
                        controller.start()
                    },
                    modifier = Modifier.testTag("release_notes_older"),
                ) {
                    Text(stringResource(R.string.release_notes_older))
                }
            }
        } else {
            null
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
private fun DeltaReleaseNotesBody(
    uiState: ReleaseNotesUiState,
    onRetry: () -> Unit,
) {
    when (uiState) {
        ReleaseNotesUiState.Loading -> Box(
            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(modifier = Modifier.testTag("release_notes_loading"))
        }
        is ReleaseNotesUiState.Settled -> when (val result = uiState.result) {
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
                    onClick = onRetry,
                    modifier = Modifier.testTag("release_notes_retry"),
                ) {
                    Text(stringResource(R.string.retry))
                }
            }
            is ReleaseNotesResult.Loaded -> Column(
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

@Composable
private fun OlderReleasesBody(controller: OlderReleasesController) {
    val state by controller.state.collectAsState()
    when (val versionsState = state.versions) {
        OlderVersionsState.Loading -> Box(
            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(modifier = Modifier.testTag("release_notes_loading"))
        }
        OlderVersionsState.Empty -> Text(
            text = stringResource(R.string.release_notes_older_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("release_notes_empty"),
        )
        OlderVersionsState.NeedsSignIn -> Text(
            text = stringResource(R.string.release_notes_needs_sign_in),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("release_notes_needs_sign_in"),
        )
        is OlderVersionsState.Failed -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ErrorText(
                text = stringResource(R.string.release_notes_failed, versionsState.reason),
                modifier = Modifier.testTag("release_notes_error"),
            )
            TextButton(
                onClick = controller::retryVersions,
                modifier = Modifier.testTag("release_notes_retry"),
            ) {
                Text(stringResource(R.string.retry))
            }
        }
        is OlderVersionsState.Loaded -> {
            val versions = versionsState.versions
            val listState = rememberLazyListState()

            LaunchedEffect(controller, versions) {
                if (versions.isNotEmpty()) {
                    controller.onVisibleRangeChanged(0, 0)
                }
            }

            LaunchedEffect(controller, listState, versions) {
                snapshotFlow {
                    val visible = listState.layoutInfo.visibleItemsInfo
                    if (visible.isEmpty()) null else visible.first().index to visible.last().index
                }
                    .distinctUntilChanged()
                    .collect { range ->
                        if (range != null) {
                            controller.onVisibleRangeChanged(range.first, range.second)
                        }
                    }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .testTag("release_notes_older_list"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                itemsIndexed(
                    items = versions,
                    key = { _, item -> item.version },
                ) { index, summary ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 96.dp)
                            .testTag("release_notes_version_${summary.version}"),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (index > 0) {
                            HorizontalDivider(modifier = Modifier.padding(bottom = 8.dp))
                        }
                        val noteState = state.notesByVersion[summary.version] ?: VersionNotesState.Idle
                        OlderReleaseVersionItem(
                            summary = summary,
                            state = noteState,
                            onRetry = { controller.retryVersion(summary.version) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OlderReleaseVersionItem(
    summary: ReleaseVersionSummary,
    state: VersionNotesState,
    onRetry: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = summary.version,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        summary.publishedAt?.let { published ->
            Quiet(localTime(published))
        }
        when (state) {
            VersionNotesState.Idle, VersionNotesState.Loading -> Row(
                modifier = Modifier
                    .padding(vertical = 8.dp)
                    .testTag("release_notes_version_loading_${summary.version}"),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                )
                Text(
                    text = stringResource(R.string.release_notes_version_loading),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            is VersionNotesState.Loaded -> SelectionContainer {
                MarkdownContent(markdown = state.entry.markdown)
            }
            VersionNotesState.Empty -> Text(
                text = stringResource(R.string.release_notes_version_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("release_notes_version_empty_${summary.version}"),
            )
            VersionNotesState.NeedsSignIn -> Text(
                text = stringResource(R.string.release_notes_needs_sign_in),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("release_notes_version_needs_sign_in_${summary.version}"),
            )
            is VersionNotesState.Failed -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ErrorText(
                    text = stringResource(R.string.release_notes_failed, state.reason),
                    modifier = Modifier.testTag("release_notes_version_error_${summary.version}"),
                )
                TextButton(
                    onClick = onRetry,
                    modifier = Modifier.testTag("release_notes_version_retry_${summary.version}"),
                ) {
                    Text(stringResource(R.string.retry))
                }
            }
        }
    }
}

@Composable
private fun VersionReleaseNotesSection(entry: VersionReleaseNotes) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = entry.version,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            entry.publishedAt?.let { published ->
                Quiet(localTime(published))
            }
            MarkdownContent(markdown = entry.markdown)
        }
    }
}
