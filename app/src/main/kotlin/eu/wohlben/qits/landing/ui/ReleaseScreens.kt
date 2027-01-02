package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import eu.wohlben.qits.integrations.android.pitch.qitsPitchTarget
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.panes.Panes
import eu.wohlben.qits.landing.panes.RequestDetail
import eu.wohlben.qits.landing.panes.RequestKey
import eu.wohlben.qits.landing.panes.WriteState
import eu.wohlben.qits.landing.releases.ReleaseRequest

/** The project's open release requests; those that wait for an approval come first and stand out. */
@Composable
fun ReleasesScreen(panes: Panes, picker: @Composable () -> Unit, onRetry: () -> Unit, onOpen: (String) -> Unit) {
    val requests by panes.requests.collectAsState()
    Column(modifier = Modifier.fillMaxSize()) {
        picker()
        LoadedPane(requests, onRetry) { open ->
            if (open.isEmpty()) EmptyNote(stringResource(R.string.releases_none))
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(open, key = { it.qualifiedId }) { RequestLine(it, onOpen) }
            }
        }
    }
}

@Composable
private fun RequestLine(request: ReleaseRequest, onOpen: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = { onOpen(request.qualifiedId) },
        modifier = Modifier
            .fillMaxWidth()
            .qitsPitchTarget(targetId = "releases.row.${request.qualifiedId}", label = request.qualifiedId),
        color = if (request.awaitsApproval) colors.secondaryContainer else colors.surface,
    ) {
        Column {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(text = request.title, style = MaterialTheme.typography.titleSmall)
                Text(text = carried(request), style = MaterialTheme.typography.bodyMedium)
                if (request.awaitsApproval) {
                    Text(text = stringResource(R.string.release_awaits), style = MaterialTheme.typography.labelLarge)
                }
                if (request.hasFailed) ErrorText(words(request.state))
                Quiet(listOfNotNull(request.qualifiedId, words(request.state).takeUnless { request.hasFailed }).joinToString(" · "))
                (request.now ?: request.detail)?.let { Quiet(it) }
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun carried(request: ReleaseRequest): String =
    request.branches.joinToString(", ").ifEmpty { stringResource(R.string.release_main_only) }

/**
 * One release request: what it carries, why it needs a person, the files its fold changes, and
 * Approve, for exactly the fold on show and only after a second press that names it.
 */
@Composable
fun ReleaseRequestScreen(panes: Panes, key: RequestKey, onBack: () -> Unit, onOpenInWeb: (() -> Unit)? = null) {
    val loaded by panes.request.collectAsState()
    val approving by panes.approving.collectAsState()
    // What is loaded may still be the request opened before, for one frame.
    val shown = loaded.takeIf { it.value == null || it.value?.request?.qualifiedId == key.qualifiedId } ?: loaded.copy(value = null, loading = true)
    // The fold the person pressed Approve on: a refresh behind the dialog never changes it.
    var confirming by remember(key) { mutableStateOf<Pair<ReleaseRequest, String>?>(null) }
    Column(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.qitsPitchTarget(targetId = "releases.detail_header", label = key.qualifiedId)) {
            DetailHead(key.qualifiedId, shown.value?.request?.repoName, onBack, onOpenInWeb)
        }
        LoadedPane(shown, onRetry = panes::refreshRequest) { detail ->
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item(key = "facts") { RequestFacts(detail) }
                item(key = "approval") {
                    Approval(detail, approving, loaded.loading) { sha -> confirming = detail.request to sha }
                }
                item(key = "files") { SectionTitle(stringResource(R.string.release_files, detail.changes.files.size)) }
                detail.changes.detail?.let { item(key = "why") { Quiet(it) } }
                items(detail.changes.files, key = { "file:${it.path}" }) { file ->
                    Column {
                        Text(text = file.path, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        Quiet(file.oldPath?.let { stringResource(R.string.release_file_from, words(file.changeType), it) } ?: words(file.changeType))
                    }
                }
                if (detail.changes.truncated) item(key = "more") { Quiet(stringResource(R.string.release_files_truncated)) }
            }
        }
    }
    confirming?.let { (request, sha) ->
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text(stringResource(R.string.approve_confirm_title, request.title)) },
            text = { Text(stringResource(R.string.approve_confirm_text, request.qualifiedId, sha.take(SHORT_SHA))) },
            confirmButton = {
                Button(
                    onClick = {
                        confirming = null
                        panes.approve(key, sha)
                    },
                ) { Text(stringResource(R.string.approve_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun RequestFacts(detail: RequestDetail) {
    val request = detail.request
    Column(
        modifier = Modifier.qitsPitchTarget(targetId = "releases.detail_facts", label = "Release request details"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Quiet(
            listOfNotNull(
                words(request.state),
                request.mergedSha?.let { stringResource(R.string.release_fold, it.take(SHORT_SHA)) },
            ).joinToString(" · "),
        )
        Text(text = stringResource(R.string.release_carries, carried(request)), style = MaterialTheme.typography.bodyMedium)
        request.detail?.let { Text(text = it, style = MaterialTheme.typography.bodyMedium) }
        if (request.approvalRequirements.isNotEmpty()) SectionTitle(stringResource(R.string.requirements_title))
        request.approvalRequirements.forEach { requirement ->
            val mark = if (requirement.satisfied) "✓" else "•"
            Text(text = "$mark ${requirement.reason ?: requirement.id}", style = MaterialTheme.typography.bodyMedium)
            requirement.detail.forEach { Quiet(it, modifier = Modifier.padding(start = 16.dp)) }
        }
    }
}

@Composable
private fun Approval(detail: RequestDetail, approving: WriteState, reading: Boolean, onApprove: (String) -> Unit) {
    val request = detail.request
    val sha = detail.approvable
    Column(
        modifier = Modifier
            .padding(top = 8.dp)
            .qitsPitchTarget(targetId = "releases.approval", label = "Approval section"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        (approving as? WriteState.Failed)?.let { ErrorText(errorText(it.error)) }
        when {
            request.approvalState == "APPROVED" -> Text(stringResource(R.string.approve_done), style = MaterialTheme.typography.titleSmall)
            sha != null -> Button(
                onClick = { onApprove(sha) },
                // Never on something that is being read again: the fold on show may be the old one.
                enabled = approving != WriteState.Sending && !reading,
            ) {
                Text(stringResource(if (approving == WriteState.Sending) R.string.approve_sending else R.string.approve))
            }
            !request.awaitsApproval -> Quiet(stringResource(R.string.approve_not_waiting))
            !detail.changesAreOfThisFold -> Quiet(stringResource(R.string.approve_moved))
            !detail.mayApprove -> Quiet(stringResource(R.string.approve_not_you))
            else -> Quiet(stringResource(R.string.approve_no_fold))
        }
    }
}

private const val SHORT_SHA = 10
