package eu.wohlben.qits.landing.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.panes.Panes
import eu.wohlben.qits.landing.panes.RequestKey
import eu.wohlben.qits.landing.work.Project

/** The app's tabs once a person is signed in. */
enum class PaneTab(val label: Int, val icon: Int) {
    WORK(R.string.tab_work, R.drawable.ic_work),
    RELEASES(R.string.tab_releases, R.drawable.ic_releases),
    PHONE(R.string.tab_phone, R.drawable.ic_phone),
}

/**
 * The signed-in app: Work, Release requests (the open ones) and Phone ([phone], the home
 * pane with the tunnel, sign-out and the update). What is visible is read when it opens and again on
 * every change of [foregrounds], so coming back to the app refreshes it. Back leaves a detail first.
 * [silent]: the edge does not answer this phone, so the panes give way to [EdgeSilentScreen].
 */
@Composable
fun PanesScreen(
    panes: Panes,
    foregrounds: Long,
    updateWaiting: Boolean,
    silent: Boolean = false,
    onEnrollAgain: () -> Unit = {},
    phone: @Composable () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(PaneTab.WORK) }
    var openItem by rememberSaveable { mutableStateOf<String?>(null) }
    var openRequest by rememberSaveable { mutableStateOf<String?>(null) }

    // Keeps a comment that is being written while its item is not shown.
    val drafts = rememberSaveableStateHolder()

    val projects by panes.projects.collectAsState()
    val slug by panes.slug.collectAsState()
    val project = panes.selected(projects.value, slug)

    LaunchedEffect(foregrounds) { panes.loadProjects() }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        bottomBar = {
            NavigationBar {
                PaneTab.entries.forEach { entry ->
                    NavigationBarItem(
                        selected = tab == entry,
                        onClick = {
                            // The tab that is open already: back to its list.
                            if (tab == entry) {
                                if (entry == PaneTab.WORK) openItem = null
                                if (entry == PaneTab.RELEASES) openRequest = null
                            }
                            tab = entry
                        },
                        icon = {
                            BadgedBox(badge = { if (entry == PaneTab.PHONE && updateWaiting) Badge() }) {
                                Icon(painterResource(entry.icon), contentDescription = null)
                            }
                        },
                        label = { Text(stringResource(entry.label)) },
                    )
                }
            }
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (tab == PaneTab.PHONE) {
                phone()
                return@Box
            }
            if (silent) {
                EdgeSilentScreen(reading = projects.loading, onRetry = panes::loadProjects, onEnrollAgain = onEnrollAgain)
                return@Box
            }
            if (project == null) {
                LoadedPane(projects, onRetry = panes::loadProjects) { EmptyNote(stringResource(R.string.projects_none)) }
                return@Box
            }
            val picker = @Composable {
                ProjectPicker(
                    projects = projects.value.orEmpty(),
                    selected = project,
                    onSelect = {
                        openItem = null
                        openRequest = null
                        panes.choose(it)
                    },
                )
            }
            val item = openItem
            val request = openRequest
            when {
                tab == PaneTab.WORK && item != null -> {
                    BackHandler { openItem = null }
                    LaunchedEffect(item) { panes.openItem(item) }
                    RefreshOnReturn(foregrounds) { panes.refreshItem() }
                    drafts.SaveableStateProvider(item) { WorkItemScreen(panes, item, onBack = { openItem = null }) }
                }
                tab == PaneTab.WORK -> {
                    LaunchedEffect(project.slug, foregrounds) { panes.loadBoard(project.slug) }
                    WorkScreen(panes, picker, onRetry = { panes.loadBoard(project.slug) }, onOpen = { openItem = it })
                }
                request != null -> {
                    val key = RequestKey(project.slug, request)
                    BackHandler { openRequest = null }
                    LaunchedEffect(key) { panes.openRequest(key) }
                    RefreshOnReturn(foregrounds) { panes.refreshRequest() }
                    ReleaseRequestScreen(panes, key, onBack = { openRequest = null })
                }
                else -> {
                    LaunchedEffect(project.slug, foregrounds) { panes.loadRequests(project.slug) }
                    ReleasesScreen(panes, picker, onRetry = { panes.loadRequests(project.slug) }, onOpen = { openRequest = it })
                }
            }
        }
    }
}

/** Runs [refresh] when [foregrounds] changes while this is shown, not when it is first shown. */
@Composable
private fun RefreshOnReturn(foregrounds: Long, refresh: () -> Unit) {
    val opened = remember { foregrounds }
    LaunchedEffect(foregrounds) { if (foregrounds != opened) refresh() }
}

@Composable
private fun ProjectPicker(projects: List<Project>, selected: Project, onSelect: (Project) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        OutlinedButton(onClick = { open = true }) { Text(stringResource(R.string.project_picker, selected.name)) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            projects.forEach { project ->
                DropdownMenuItem(
                    text = { Text(project.name) },
                    onClick = {
                        open = false
                        onSelect(project)
                    },
                )
            }
        }
    }
}
