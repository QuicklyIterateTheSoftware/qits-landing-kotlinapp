package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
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
import eu.wohlben.qits.landing.web.NavigationAction
import eu.wohlben.qits.landing.web.WebAddress
import kotlinx.coroutines.flow.distinctUntilChanged

/** Identifies which release notes view to display in [ReleaseNotesDialog]. */
sealed interface ReleaseNotesRequest {
    /** Multi-version delta between [previousVersion] (exclusive) and [newVersion] (inclusive). */
    data class Delta(
        val previousVersion: String?,
        val newVersion: String,
    ) : ReleaseNotesRequest

    /** Lazily paginated list of all published releases, newest first. */
    data object AllReleases : ReleaseNotesRequest
}

private enum class ReleaseNotesMode { Delta, Older }

private sealed interface ReleaseNotesUiState {
    data object Loading : ReleaseNotesUiState
    data class Settled(val result: ReleaseNotesResult) : ReleaseNotesUiState
}

/**
 * Scrollable modal dialog showing release notes fetched from qits-artifacts: either a combined
 * multi-version delta ([ReleaseNotesRequest.Delta]) with an Older releases switch, or directly
 * the lazily paginated list of all published versions ([ReleaseNotesRequest.AllReleases]).
 * Cancels in-flight fetches automatically when dismissed.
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
    domain: String = "",
    onOpenInWeb: ((String) -> Unit)? = null,
) {
    val dialogScope = rememberCoroutineScope()
    var mode by remember(request) {
        mutableStateOf(
            if (request is ReleaseNotesRequest.AllReleases) ReleaseNotesMode.Older else ReleaseNotesMode.Delta,
        )
    }
    var attempt by remember(request) { mutableIntStateOf(0) }
    var uiState by remember(request) { mutableStateOf<ReleaseNotesUiState>(ReleaseNotesUiState.Loading) }
    var olderController by remember(request) {
        mutableStateOf(
            if (request is ReleaseNotesRequest.AllReleases) {
                OlderReleasesController(
                    scope = dialogScope,
                    listVersions = listVersions,
                    loadVersion = loadVersion,
                )
            } else {
                null
            },
        )
    }

    if (mode == ReleaseNotesMode.Delta && request is ReleaseNotesRequest.Delta) {
        LaunchedEffect(request, attempt) {
            uiState = ReleaseNotesUiState.Loading
            uiState = ReleaseNotesUiState.Settled(load(request.previousVersion, request.newVersion))
        }
    }

    LaunchedEffect(request) {
        if (request is ReleaseNotesRequest.AllReleases) {
            olderController?.start()
        }
    }

    val trimmedDomain = domain.trim()
    val openReleaseRequest: ((String) -> Unit)? = if (onOpenInWeb != null && trimmedDomain.isNotEmpty()) {
        { qualifiedId ->
            onDismiss()
            onOpenInWeb(WebAddress.releaseRequest(trimmedDomain, qualifiedId))
        }
    } else {
        null
    }
    val uriHandler = LocalUriHandler.current
    val openMarkdownLink: (String) -> Unit = remember(uriHandler, trimmedDomain, onOpenInWeb, onDismiss) {
        { url ->
            if (onOpenInWeb != null && trimmedDomain.isNotEmpty() &&
                WebAddress.classify(url, trimmedDomain) == NavigationAction.IN_APP
            ) {
                onDismiss()
                onOpenInWeb(url)
            } else {
                runCatching { uriHandler.openUri(url) }
            }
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
                    text = when {
                        mode == ReleaseNotesMode.Older || request !is ReleaseNotesRequest.Delta ->
                            stringResource(R.string.release_notes_all_releases)
                        request.previousVersion != null ->
                            stringResource(R.string.release_notes_range, request.previousVersion, request.newVersion)
                        else ->
                            stringResource(R.string.release_notes_version, request.newVersion)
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
                    onOpenReleaseRequest = openReleaseRequest,
                    onLinkClick = openMarkdownLink,
                )
                ReleaseNotesMode.Older -> {
                    val controller = olderController
                    if (controller != null) {
                        OlderReleasesBody(
                            controller = controller,
                            onOpenReleaseRequest = openReleaseRequest,
                            onLinkClick = openMarkdownLink,
                        )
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
    onOpenReleaseRequest: ((String) -> Unit)?,
    onLinkClick: (String) -> Unit,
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
                    VersionReleaseNotesSection(
                        entry = entry,
                        onOpenReleaseRequest = onOpenReleaseRequest,
                        onLinkClick = onLinkClick,
                    )
                }
            }
        }
    }
}

@Composable
private fun OlderReleasesBody(
    controller: OlderReleasesController,
    onOpenReleaseRequest: ((String) -> Unit)?,
    onLinkClick: (String) -> Unit,
) {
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
                            onOpenReleaseRequest = onOpenReleaseRequest,
                            onLinkClick = onLinkClick,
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
    onOpenReleaseRequest: ((String) -> Unit)?,
    onLinkClick: (String) -> Unit,
) {
    val releaseRequestQualifiedId = summary.releaseRequestQualifiedId
        ?: (state as? VersionNotesState.Loaded)?.entry?.releaseRequestQualifiedId
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ReleaseVersionHeader(
            version = summary.version,
            publishedAt = summary.publishedAt,
            releaseRequestQualifiedId = releaseRequestQualifiedId,
            onOpenReleaseRequest = onOpenReleaseRequest,
        )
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
                MarkdownContent(
                    markdown = state.entry.markdown,
                    onLinkClick = onLinkClick,
                )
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
private fun VersionReleaseNotesSection(
    entry: VersionReleaseNotes,
    onOpenReleaseRequest: ((String) -> Unit)?,
    onLinkClick: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ReleaseVersionHeader(
            version = entry.version,
            publishedAt = entry.publishedAt,
            releaseRequestQualifiedId = entry.releaseRequestQualifiedId,
            onOpenReleaseRequest = onOpenReleaseRequest,
        )
        SelectionContainer {
            MarkdownContent(
                markdown = entry.markdown,
                onLinkClick = onLinkClick,
            )
        }
    }
}

@Composable
private fun ReleaseVersionHeader(
    version: String,
    publishedAt: String?,
    releaseRequestQualifiedId: String?,
    onOpenReleaseRequest: ((String) -> Unit)?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = version,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        publishedAt?.let { published ->
            Quiet(localTime(published))
        }
        val qualifiedId = releaseRequestQualifiedId?.trim()?.takeIf { it.isNotEmpty() }
        if (qualifiedId != null) {
            val label = stringResource(R.string.release_notes_release_request, qualifiedId)
            if (onOpenReleaseRequest != null) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall.copy(
                        textDecoration = TextDecoration.Underline,
                    ),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable(
                            role = Role.Button,
                            onClick = { onOpenReleaseRequest(qualifiedId) },
                        )
                        .padding(vertical = 2.dp)
                        .testTag("release_notes_request_link_$version"),
                )
            } else {
                Quiet(
                    text = label,
                    modifier = Modifier.testTag("release_notes_request_link_$version"),
                )
            }
        }
    }
}
