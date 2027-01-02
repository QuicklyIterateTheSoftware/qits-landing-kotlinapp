package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import eu.wohlben.qits.integrations.android.pitch.qitsPitchTarget
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.panes.Panes
import eu.wohlben.qits.landing.panes.WorkDetail
import eu.wohlben.qits.landing.panes.WriteState
import eu.wohlben.qits.landing.work.WorkBoard
import eu.wohlben.qits.landing.work.WorkComment
import eu.wohlben.qits.landing.work.WorkFilter
import eu.wohlben.qits.landing.work.WorkRow

/** The project's open work of one filter, nested epic › feature › task. */
@Composable
fun WorkScreen(panes: Panes, picker: @Composable () -> Unit, onRetry: () -> Unit, onOpen: (String) -> Unit) {
    val board by panes.board.collectAsState()
    val filter by panes.workFilter.collectAsState()
    Column(modifier = Modifier.fillMaxSize()) {
        picker()
        FilterChips(filter, onFilter = panes::filterWork)
        LoadedPane(board, onRetry) { entries ->
            val rows = remember(entries, filter) { WorkBoard.rows(entries, filter) }
            if (rows.isEmpty()) EmptyNote(stringResource(R.string.work_none, stringResource(filter.label)))
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(rows, key = { it.entry.qualifiedId }) { row -> WorkLine(row, onOpen) }
            }
        }
    }
}

private val WorkFilter.label: Int
    get() = when (this) {
        WorkFilter.IN_PROGRESS -> R.string.filter_in_progress
        WorkFilter.READY -> R.string.filter_ready
        WorkFilter.REPORTED -> R.string.filter_reported
        WorkFilter.ALL -> R.string.filter_all
    }

@Composable
private fun FilterChips(selected: WorkFilter, onFilter: (WorkFilter) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .qitsPitchTarget(targetId = "work.filter_chips", label = "Work filters")
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WorkFilter.entries.forEach { filter ->
            FilterChip(
                selected = filter == selected,
                onClick = { onFilter(filter) },
                label = { Text(stringResource(filter.label)) },
            )
        }
    }
}

@Composable
private fun WorkLine(row: WorkRow, onOpen: (String) -> Unit) {
    val entry = row.entry
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .qitsPitchTarget(targetId = "work.row.${entry.qualifiedId}", label = entry.qualifiedId)
            .clickable { onOpen(entry.qualifiedId) },
    ) {
        Column(modifier = Modifier.padding(start = 16.dp + 16.dp * row.depth, end = 16.dp, top = 10.dp, bottom = 10.dp)) {
            Text(
                text = entry.title,
                style = if (row.depth == 0) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                color = if (row.context) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            )
            val facts = listOfNotNull(
                entry.qualifiedId,
                entry.status?.let(::words),
                if (entry.blocked) stringResource(R.string.work_blocked) else null,
                if (entry.unmetNeeds > 0) stringResource(R.string.work_waits, entry.unmetNeeds) else null,
            )
            Quiet(facts.joinToString(" · "))
        }
        HorizontalDivider()
    }
}

/** One work item: its texts, what it needs, its thread, and a box to comment. */
@Composable
fun WorkItemScreen(panes: Panes, qualifiedId: String, onBack: () -> Unit, onOpenInWeb: (() -> Unit)? = null) {
    val loaded by panes.item.collectAsState()
    val commenting by panes.commenting.collectAsState()
    // What is loaded may still be the item opened before, for one frame.
    val shown = loaded.takeIf { it.value == null || it.value?.item?.qualifiedId == qualifiedId } ?: loaded.copy(value = null, loading = true)
    Column(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.qitsPitchTarget(targetId = "work.item_header", label = qualifiedId)) {
            DetailHead(qualifiedId, shown.value?.item?.title, onBack, onOpenInWeb)
        }
        LoadedPane(shown, onRetry = panes::refreshItem) { detail ->
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "facts") { ItemFacts(detail) }
                item(key = "comments") { SectionTitle(stringResource(R.string.comments_title)) }
                if (detail.comments.isEmpty()) item(key = "none") { Quiet(stringResource(R.string.comments_none)) }
                itemsIndexed(detail.comments) { index, comment -> CommentCard(index, comment) }
                item(key = "compose") {
                    CommentBox(qualifiedId, commenting, onSend = { panes.comment(qualifiedId, it) }, onSeen = panes::commentSeen)
                }
            }
        }
    }
}

@Composable
private fun ItemFacts(detail: WorkDetail) {
    val item = detail.item
    Column(
        modifier = Modifier.qitsPitchTarget(targetId = "work.item_facts", label = "Work item details"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Quiet(
            listOfNotNull(
                words(item.archetype),
                item.status?.let(::words),
                if (item.blocked) stringResource(R.string.work_blocked) else null,
                item.assignee?.let { stringResource(R.string.work_assignee, it) },
            ).joinToString(" · "),
        )
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item.impetus?.let { Text(text = it, style = MaterialTheme.typography.bodyMedium) }
                item.description?.let { Text(text = it, style = MaterialTheme.typography.bodyMedium) }
            }
        }
        if (item.acceptanceCriteria.isNotEmpty()) {
            SectionTitle(stringResource(R.string.criteria_title))
            item.acceptanceCriteria.forEach { Text(text = "• $it", style = MaterialTheme.typography.bodyMedium) }
        }
        if (item.needs.isNotEmpty()) {
            SectionTitle(stringResource(R.string.needs_title))
            item.needs.forEach { need ->
                val line = if (need.met) R.string.need_met else R.string.need_open
                Text(
                    text = stringResource(line, need.qualifiedId, need.title, words(need.status)),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun CommentCard(index: Int, comment: WorkComment) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .qitsPitchTarget(targetId = "work.comment.$index", label = "Comment"),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val author = comment.authorAgentOf?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.comment_agent, it) }
                ?: comment.author ?: stringResource(R.string.comment_someone)
            Quiet("$author · ${localTime(comment.createdAt)}")
            SelectionContainer { Text(text = comment.body, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

/** The text stays until the comment is in the thread: a refusal costs nothing typed. */
@Composable
private fun CommentBox(qualifiedId: String, state: WriteState, onSend: (String) -> Unit, onSeen: () -> Unit) {
    var text by rememberSaveable(qualifiedId) { mutableStateOf("") }
    val sending = state == WriteState.Sending
    LaunchedEffect(state) {
        if (state == WriteState.Done) {
            text = ""
            onSeen()
        }
    }
    Column(
        modifier = Modifier.qitsPitchTarget(targetId = "work.comment_box", label = "Comment box"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text(stringResource(R.string.comment_add)) },
            enabled = !sending,
            minLines = 2,
            modifier = Modifier.fillMaxWidth(),
        )
        (state as? WriteState.Failed)?.let { ErrorText(errorText(it.error)) }
        Button(onClick = { onSend(text) }, enabled = !sending && text.isNotBlank()) {
            Text(stringResource(if (sending) R.string.comment_sending else R.string.comment_send))
        }
    }
}
