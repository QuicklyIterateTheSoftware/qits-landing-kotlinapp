package eu.wohlben.qits.landing.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import eu.wohlben.qits.integrations.android.agents.AgentSummary
import eu.wohlben.qits.integrations.android.pitch.AgentImageSubmitter
import eu.wohlben.qits.integrations.android.pitch.LocalPitchScreen
import eu.wohlben.qits.integrations.android.pitch.PitchAgentsState
import eu.wohlben.qits.integrations.android.pitch.PitchCaptureHost
import eu.wohlben.qits.integrations.android.pitch.PitchOverlayHandle
import eu.wohlben.qits.integrations.android.pitch.PitchOverlayState
import eu.wohlben.qits.integrations.android.pitch.PitchPreviewPill
import eu.wohlben.qits.integrations.android.pitch.PitchTargetRegistry
import eu.wohlben.qits.integrations.android.pitch.PitchViewMode
import eu.wohlben.qits.integrations.android.pitch.PitchWindowCapturer
import eu.wohlben.qits.integrations.android.pitch.PixelCopyWindowCapturer
import eu.wohlben.qits.integrations.android.pitch.qitsPitchTarget
import eu.wohlben.qits.integrations.android.voice.VoiceAgentRef
import eu.wohlben.qits.integrations.android.voice.VoiceLiveBar
import eu.wohlben.qits.integrations.android.voice.VoiceLiveHandle
import eu.wohlben.qits.integrations.android.voice.VoiceLiveState
import eu.wohlben.qits.integrations.android.work.QitsIntegrationDock
import eu.wohlben.qits.integrations.android.work.RefinerWorkHandle
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.panes.Panes
import eu.wohlben.qits.landing.panes.RequestKey
import eu.wohlben.qits.landing.terminal.TerminalAgentRef
import eu.wohlben.qits.landing.terminal.TerminalStreamHandle
import eu.wohlben.qits.landing.terminal.TerminalStreamState
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.web.WebAddress
import eu.wohlben.qits.landing.web.WebProxy
import eu.wohlben.qits.landing.web.WebSession
import eu.wohlben.qits.landing.work.Project
import kotlinx.coroutines.flow.StateFlow

/** The app's tabs once a person is signed in. */
enum class PaneTab(val label: Int, val icon: Int) {
    WORK(R.string.tab_work, R.drawable.ic_work),
    RELEASES(R.string.tab_releases, R.drawable.ic_releases),
    AGENTS(R.string.tab_agents, R.drawable.ic_agents),
    WEB(R.string.tab_web, R.drawable.ic_web),
    PHONE(R.string.tab_phone, R.drawable.ic_phone),
}

/**
 * The signed-in app: Work, Release requests (the open ones), Agents (with native Voice Live and
 * read-only streaming terminal), Web (when [webProxy] is supported) and Phone ([phone], the home
 * pane with the tunnel, sign-out and the update). What is visible is read when it opens and again
 * on every change of [foregrounds], so coming back to the app refreshes it. Back leaves a detail
 * first. [silent]: the edge does not answer this phone, so the panes (including Web) give way to
 * [EdgeSilentScreen].
 */
@Composable
fun PanesScreen(
    panes: Panes,
    foregrounds: Long,
    updateWaiting: Boolean,
    silent: Boolean = false,
    onEnrollAgain: () -> Unit = {},
    webDomain: String = "",
    tunnelState: StateFlow<TunnelController.State>? = null,
    webProxy: WebProxy? = null,
    webSession: WebSession? = null,
    voice: VoiceLiveHandle? = null,
    terminal: TerminalStreamHandle? = null,
    agentImages: AgentImageSubmitter? = null,
    pitchOverlay: PitchOverlayHandle? = null,
    refinerWork: RefinerWorkHandle? = null,
    pitchRegistry: PitchTargetRegistry? = null,
    windowCapturer: PitchWindowCapturer = PixelCopyWindowCapturer,
    requireMicrophonePermission: Boolean = true,
    phone: @Composable (onOpenInWeb: ((String) -> Unit)?) -> Unit,
) {
    val context = LocalContext.current
    val webAvailable = webProxy != null && tunnelState != null && webProxy.supported && webDomain.isNotBlank()
    val visibleTabs = remember(webAvailable) {
        PaneTab.entries.filter { it != PaneTab.WEB || webAvailable }
    }

    var tab by rememberSaveable { mutableStateOf(PaneTab.WORK) }
    var previousNativeTab by rememberSaveable { mutableStateOf(PaneTab.WORK) }
    var openItem by rememberSaveable { mutableStateOf<String?>(null) }
    var openRequest by rememberSaveable { mutableStateOf<String?>(null) }
    var webOpened by rememberSaveable { mutableStateOf(false) }
    var webUrl by rememberSaveable(webDomain) {
        mutableStateOf(if (webDomain.isNotBlank()) WebAddress.landingRoot(webDomain) else "")
    }
    var navSeq by remember { mutableLongStateOf(0L) }
    var webNavigateRequest by remember { mutableStateOf<Pair<Long, String>?>(null) }
    var pendingVoiceAgent by remember { mutableStateOf<VoiceAgentRef?>(null) }
    var voicePermissionDenied by remember { mutableStateOf(false) }
    var webVoicePermissionError by remember { mutableStateOf<VoiceLiveState.Error?>(null) }
    var askedNotifications by remember { mutableStateOf(false) }
    val voicePermissionDeniedMessage = stringResource(R.string.voice_permission_denied)
    val voicePermissionNotice = if (voicePermissionDenied) voicePermissionDeniedMessage else null

    var selectedTerminalAgentId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedTerminalAgentTitle by rememberSaveable { mutableStateOf<String?>(null) }

    val selectedTerminalAgent = selectedTerminalAgentId?.let { id ->
        TerminalAgentRef(id, selectedTerminalAgentTitle ?: id.take(8))
    }

    val voiceState by (voice?.state?.collectAsState() ?: remember { mutableStateOf<VoiceLiveState>(VoiceLiveState.Idle) })
    val terminalState by (terminal?.state?.collectAsState() ?: remember { mutableStateOf<TerminalStreamState?>(null) })

    LaunchedEffect(voiceState) {
        if (voiceState !is VoiceLiveState.Idle) {
            webVoicePermissionError = null
        }
    }

    val activeVoiceAgent: VoiceAgentRef? = when (val vs = voiceState) {
        is VoiceLiveState.Connecting -> vs.agent
        is VoiceLiveState.Reconnecting -> vs.agent
        is VoiceLiveState.Live -> vs.agent
        else -> null
    }

    // Bind streaming terminal socket lifecycle strictly to being on the Agents tab with an open
    // terminal — leaving Agents detaches the terminal socket without ever touching Voice Live.
    val activeTerminalAgent = if (tab == PaneTab.AGENTS && !silent) selectedTerminalAgent else null
    DisposableEffect(terminal, activeTerminalAgent?.agentId) {
        if (terminal != null && activeTerminalAgent != null) {
            terminal.attach(activeTerminalAgent)
        }
        onDispose {
            if (terminal != null && activeTerminalAgent != null) {
                terminal.detach()
            }
        }
    }

    fun hasRecordAudio(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun needsNotificationPrompt(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !askedNotifications &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED

    val voicePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val agent = pendingVoiceAgent
        pendingVoiceAgent = null
        if (agent == null || voice == null) return@rememberLauncherForActivityResult
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasRecordAudio()
        if (micGranted) {
            voicePermissionDenied = false
            webVoicePermissionError = null
            voice.start(agent)
        } else {
            voicePermissionDenied = true
            webVoicePermissionError = VoiceLiveState.Error(agent, voicePermissionDeniedMessage)
        }
    }

    val startVoiceLiveRef: (VoiceAgentRef) -> Unit = { agent ->
        if (voice != null) {
            webVoicePermissionError = null
            if (!requireMicrophonePermission) {
                voicePermissionDenied = false
                voice.start(agent)
            } else {
                val micGranted = hasRecordAudio()
                val askNotif = needsNotificationPrompt()
                if (!micGranted) {
                    val toAsk = buildList {
                        add(Manifest.permission.RECORD_AUDIO)
                        if (askNotif && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            askedNotifications = true
                            add(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }.toTypedArray()
                    pendingVoiceAgent = agent
                    try {
                        voicePermissionLauncher.launch(toAsk)
                    } catch (_: ActivityNotFoundException) {
                        pendingVoiceAgent = null
                        voicePermissionDenied = true
                        webVoicePermissionError = VoiceLiveState.Error(agent, voicePermissionDeniedMessage)
                    } catch (_: SecurityException) {
                        pendingVoiceAgent = null
                        voicePermissionDenied = true
                        webVoicePermissionError = VoiceLiveState.Error(agent, voicePermissionDeniedMessage)
                    } catch (_: IllegalStateException) {
                        pendingVoiceAgent = null
                        voicePermissionDenied = true
                        webVoicePermissionError = VoiceLiveState.Error(agent, voicePermissionDeniedMessage)
                    }
                } else if (askNotif && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    askedNotifications = true
                    pendingVoiceAgent = agent
                    try {
                        voicePermissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                    } catch (_: Exception) {
                        pendingVoiceAgent = null
                        voicePermissionDenied = false
                        voice.start(agent)
                    }
                } else {
                    voicePermissionDenied = false
                    voice.start(agent)
                }
            }
        }
    }

    val startVoiceLive: (AgentSummary) -> Unit = { agent ->
        startVoiceLiveRef(VoiceAgentRef(agent.agentId, agent.title, agent.harness))
    }

    if (!webAvailable && tab == PaneTab.WEB) {
        tab = PaneTab.WORK
    }

    // Keeps a comment that is being written while its item is not shown.
    val drafts = rememberSaveableStateHolder()

    val projects by panes.projects.collectAsState()
    val slug by panes.slug.collectAsState()
    val project = panes.selected(projects.value, slug)

    LaunchedEffect(foregrounds) { panes.loadProjects() }

    val openInWeb: ((String) -> Unit)? = if (webAvailable) {
        { targetUrl ->
            if (tab != PaneTab.WEB) previousNativeTab = tab
            webUrl = targetUrl
            webOpened = true
            navSeq += 1
            webNavigateRequest = navSeq to targetUrl
            tab = PaneTab.WEB
        }
    } else {
        null
    }

    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val showBottomBar = !(tab == PaneTab.WEB && imeVisible)
    val showVoiceBar = when (voiceState) {
        is VoiceLiveState.Connecting,
        is VoiceLiveState.Reconnecting,
        is VoiceLiveState.Live,
        -> tab == PaneTab.AGENTS
        is VoiceLiveState.Error -> true
        VoiceLiveState.Idle -> false
    }
    val agentsState by panes.agents.collectAsState()
    val agentsErrorText = agentsState.error?.let { errorText(it) }
    val overlayState by (pitchOverlay?.state?.collectAsState() ?: remember { mutableStateOf(PitchOverlayState()) })
    val effectiveRegistry = pitchRegistry ?: remember { PitchTargetRegistry() }

    LaunchedEffect(foregrounds, pitchOverlay) {
        if (foregrounds > 0) pitchOverlay?.refresh()
    }
    val currentPitchScreen = when {
        silent -> "edge_silent"
        tab == PaneTab.WORK && openItem != null -> "work/$openItem"
        tab == PaneTab.WORK -> "work"
        tab == PaneTab.RELEASES && openRequest != null -> "releases/$openRequest"
        tab == PaneTab.RELEASES -> "releases"
        tab == PaneTab.AGENTS -> "agents"
        tab == PaneTab.PHONE -> "phone"
        tab == PaneTab.WEB -> "web"
        else -> "native"
    }

    PitchCaptureHost(
        currentScreen = currentPitchScreen,
        agentsState = PitchAgentsState(
            agents = agentsState.value,
            loading = agentsState.loading,
            error = agentsErrorText,
        ),
        onRefreshAgents = panes::loadAgents,
        activeVoiceAgentId = activeVoiceAgent?.agentId,
        activeTerminalAgentId = selectedTerminalAgent?.agentId,
        submitter = agentImages,
        pitchOverlay = pitchOverlay,
        registry = effectiveRegistry,
        windowCapturer = windowCapturer,
    ) { showCaptureButton, onStartCapture, showPitchControls ->
        CompositionLocalProvider(LocalPitchScreen provides currentPitchScreen) {
            Scaffold(
                modifier = Modifier.fillMaxSize().imePadding(),
                bottomBar = {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (voice != null && showVoiceBar) {
                            VoiceLiveBar(
                                state = voiceState,
                                onToggleMute = voice::toggleMute,
                                onStop = { voice.stop(sendStopCommand = true) },
                                onDismissError = voice::dismissError,
                            )
                        }
                        if (showBottomBar) {
                            NavigationBar(
                                modifier = Modifier.qitsPitchTarget(
                                    targetId = "nav.bottom_bar",
                                    label = "Bottom navigation",
                                ),
                            ) {
                                visibleTabs.forEach { entry ->
                                    val onTabClick = {
                                        // The tab that is open already: back to its list.
                                        if (tab == entry) {
                                            if (entry == PaneTab.WORK) openItem = null
                                            if (entry == PaneTab.RELEASES) openRequest = null
                                        }
                                        if (entry == PaneTab.WEB) {
                                            if (tab != PaneTab.WEB) previousNativeTab = tab
                                            webOpened = true
                                        } else {
                                            previousNativeTab = entry
                                        }
                                        tab = entry
                                    }
                                    if (entry == PaneTab.AGENTS) {
                                        // Material 3 NavigationBarItem wraps its `icon` slot in
                                        // `Modifier.clearAndSetSemantics {}` whenever `label != null`,
                                        // which would strip an interactive badge's semantics and testTag.
                                        // Overlay the active Voice Live badge as a sibling above the tab
                                        // slot so it remains visually anchored to the Agents icon,
                                        // accessible, and tappable to toggle mute without switching tabs.
                                        Box(modifier = Modifier.weight(1f)) {
                                            Row(modifier = Modifier.fillMaxWidth()) {
                                                NavigationBarItem(
                                                    selected = tab == entry,
                                                    onClick = onTabClick,
                                                    icon = {
                                                        Icon(painterResource(entry.icon), contentDescription = null)
                                                    },
                                                    label = {
                                                        Text(
                                                            text = stringResource(entry.label),
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    },
                                                )
                                            }
                                            if (voice != null && voiceState.isActive) {
                                                Box(
                                                    modifier = Modifier
                                                        .align(Alignment.TopCenter)
                                                        .padding(start = 28.dp, top = 8.dp),
                                                ) {
                                                    AgentsVoiceNavBadge(
                                                        voiceState = voiceState,
                                                        onToggleMute = voice::toggleMute,
                                                    )
                                                }
                                            }
                                        }
                                    } else {
                                        NavigationBarItem(
                                            selected = tab == entry,
                                            onClick = onTabClick,
                                            icon = {
                                                BadgedBox(
                                                    badge = {
                                                        if (entry == PaneTab.PHONE && updateWaiting) {
                                                            Badge()
                                                        }
                                                    },
                                                ) {
                                                    Icon(painterResource(entry.icon), contentDescription = null)
                                                }
                                            },
                                            label = {
                                                Text(
                                                    text = stringResource(entry.label),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                },
            ) { padding ->
                Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                    if (webOpened && webProxy != null && tunnelState != null && webProxy.supported && webDomain.isNotBlank()) {
                        WebAppScreen(
                            domain = webDomain,
                            url = webUrl,
                            navigateRequest = webNavigateRequest,
                            tunnelState = tunnelState,
                            webProxy = webProxy,
                            webSession = webSession,
                            visible = tab == PaneTab.WEB && !silent,
                            onUrlChanged = { webUrl = it },
                            onBackToNative = { tab = previousNativeTab },
                            activeVoiceAgentId = activeVoiceAgent?.agentId,
                            voiceState = if (voice != null) voiceState else null,
                            voicePermissionError = if (voice != null) webVoicePermissionError else null,
                            onStartNativeVoice = if (voice != null) startVoiceLiveRef else null,
                            onStopNativeVoice = if (voice != null) {
                                { sendStopCommand ->
                                    pendingVoiceAgent = null
                                    webVoicePermissionError = null
                                    voice.stop(sendStopCommand = sendStopCommand)
                                }
                            } else {
                                null
                            },
                            onToggleNativeVoiceMute = if (voice != null) voice::toggleMute else null,
                            onSetNativeVoiceMuted = if (voice != null) voice::setMuted else null,
                        )
                    }
                    if (tab != PaneTab.WEB || silent) {
                        Surface(modifier = Modifier.fillMaxSize()) {
                            if (tab == PaneTab.PHONE) {
                                phone(openInWeb)
                            } else if (silent) {
                                EdgeSilentScreen(
                                    reading = projects.loading,
                                    onRetry = panes::loadProjects,
                                    onEnrollAgain = onEnrollAgain,
                                )
                            } else if (tab == PaneTab.AGENTS) {
                                LaunchedEffect(foregrounds) { panes.loadAgents() }
                                AgentsScreen(
                                    panes = panes,
                                    voiceState = voiceState,
                                    permissionNotice = voicePermissionNotice,
                                    onRetry = panes::loadAgents,
                                    onStartVoice = startVoiceLive,
                                    onStopVoice = { voice?.stop(sendStopCommand = true) },
                                    onOpenInWeb = openInWeb?.let { open ->
                                        { agent -> open(WebAddress.agent(webDomain, agent.agentId)) }
                                    },
                                    selectedTerminalAgent = selectedTerminalAgent,
                                    terminalState = terminalState,
                                    onOpenTerminal = terminal?.let {
                                        { agent ->
                                            selectedTerminalAgentId = agent.agentId
                                            selectedTerminalAgentTitle = agent.title
                                        }
                                    },
                                    onCloseTerminal = {
                                        selectedTerminalAgentId = null
                                        selectedTerminalAgentTitle = null
                                    },
                                    onReconnectTerminal = { terminal?.reconnect() },
                                )
                            } else if (project == null) {
                                LoadedPane(projects, onRetry = panes::loadProjects) {
                                    EmptyNote(stringResource(R.string.projects_none))
                                }
                            } else {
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
                                        drafts.SaveableStateProvider(item) {
                                            WorkItemScreen(
                                                panes = panes,
                                                qualifiedId = item,
                                                onBack = { openItem = null },
                                                onOpenInWeb = openInWeb?.let { open ->
                                                    { open(WebAddress.workItem(webDomain, item)) }
                                                },
                                            )
                                        }
                                    }
                                    tab == PaneTab.WORK -> {
                                        LaunchedEffect(project.slug, foregrounds) { panes.loadBoard(project.slug) }
                                        WorkScreen(
                                            panes = panes,
                                            picker = picker,
                                            onRetry = { panes.loadBoard(project.slug) },
                                            onOpen = { openItem = it },
                                        )
                                    }
                                    request != null -> {
                                        val key = RequestKey(project.slug, request)
                                        BackHandler { openRequest = null }
                                        LaunchedEffect(key) { panes.openRequest(key) }
                                        RefreshOnReturn(foregrounds) { panes.refreshRequest() }
                                        ReleaseRequestScreen(
                                            panes = panes,
                                            key = key,
                                            onBack = { openRequest = null },
                                            onOpenInWeb = openInWeb?.let { open ->
                                                { open(WebAddress.releaseRequest(webDomain, request)) }
                                            },
                                        )
                                    }
                                    else -> {
                                        LaunchedEffect(project.slug, foregrounds) { panes.loadRequests(project.slug) }
                                        ReleasesScreen(
                                            panes = panes,
                                            picker = picker,
                                            onRetry = { panes.loadRequests(project.slug) },
                                            onOpen = { openRequest = it },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    // Shared floating QITS integration dock (element capture + Refiner Work menu):
                    // shown only on native Compose tabs (never over WebView so it cannot clash
                    // with the web app's own picker/dock) and hidden during capture pick/PixelCopy.
                    val showNativeOverlayChrome = tab != PaneTab.WEB && !silent
                    val currentProjectSlug = project?.slug.orEmpty()
                    val showRefinerWorkButton = showPitchControls && refinerWork != null && currentProjectSlug.isNotBlank()
                    if (showNativeOverlayChrome && showPitchControls) {
                        QitsIntegrationDock(
                            showCaptureButton = showCaptureButton,
                            onStartCapture = onStartCapture,
                            refinerWork = refinerWork,
                            projectSlug = currentProjectSlug,
                        )
                    }
                    // Floating pitch preview pill (qits-6184): toggles Original <-> Pitch v1/v2...
                    // or dismisses the active in-place pitch overlay without colliding with the dock.
                    if (showPitchControls && showNativeOverlayChrome && pitchOverlay != null) {
                        val visibleTargetIds = effectiveRegistry.targets.mapTo(HashSet()) { it.targetId }
                        val activeOverlay = overlayState.activeOverlayFor(visibleTargetIds)
                        if (activeOverlay != null) {
                            val activeList = overlayState.activeOverlays
                            val activeIndex = activeList.indexOfFirst { it.targetId == activeOverlay.targetId }
                                .coerceAtLeast(0)
                            val dockButtons = (if (showCaptureButton) 1 else 0) + (if (showRefinerWorkButton) 1 else 0)
                            val pillStartPadding = when (dockButtons) {
                                2 -> 112.dp
                                1 -> 64.dp
                                else -> 12.dp
                            }
                            PitchPreviewPill(
                                overlay = activeOverlay,
                                activeCount = activeList.size,
                                activeIndex = activeIndex,
                                targetVisibleOnScreen = activeOverlay.targetId in visibleTargetIds,
                                onSelectOriginal = { pitchOverlay.showOriginal(activeOverlay.targetId) },
                                onSelectVersion = { version ->
                                    pitchOverlay.selectPitchVersion(activeOverlay.targetId, version)
                                },
                                onCycleTarget = if (activeList.size > 1) {
                                    {
                                        val nextIndex = (activeIndex + 1) % activeList.size
                                        pitchOverlay.focusTarget(activeList[nextIndex].targetId)
                                    }
                                } else {
                                    null
                                },
                                onRetry = {
                                    val selectedVer = (activeOverlay.mode as? PitchViewMode.Pitch)?.version
                                    if (selectedVer != null) {
                                        pitchOverlay.selectPitchVersion(activeOverlay.targetId, selectedVer)
                                    } else {
                                        pitchOverlay.refresh()
                                    }
                                },
                                onDismiss = { pitchOverlay.dismiss(activeOverlay.targetId) },
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(
                                        start = pillStartPadding,
                                        end = 12.dp,
                                        bottom = 12.dp,
                                    ),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Compact active Voice Live indicator styled with Material 3 [Badge], visually anchored to the
 * `PaneTab.AGENTS` icon as a sibling of [NavigationBarItem] (qits-6085). Placing it outside
 * `NavigationBarItem`'s `icon` slot avoids Material 3's `clearAndSetSemantics {}` wrapper so
 * accessibility and UI tests see the badge, and tapping it while Live toggles mute without
 * switching tabs while tapping the Agents icon/label selects `PaneTab.AGENTS` normally.
 */
@Composable
private fun AgentsVoiceNavBadge(
    voiceState: VoiceLiveState,
    onToggleMute: () -> Unit,
) {
    val isLive = voiceState is VoiceLiveState.Live
    val canToggleMute = isLive || voiceState is VoiceLiveState.Reconnecting
    val isMuted = when (voiceState) {
        is VoiceLiveState.Live -> voiceState.muted
        is VoiceLiveState.Reconnecting -> voiceState.muted
        else -> false
    }
    val containerColor = when {
        isMuted -> MaterialTheme.colorScheme.surfaceVariant
        isLive -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = when {
        isMuted -> MaterialTheme.colorScheme.onSurfaceVariant
        isLive -> MaterialTheme.colorScheme.onError
        else -> MaterialTheme.colorScheme.onSecondaryContainer
    }
    val description = when {
        isMuted -> stringResource(R.string.voice_unmute)
        canToggleMute -> stringResource(R.string.voice_mute)
        else -> stringResource(R.string.voice_status_connecting)
    }
    val badgeModifier = Modifier
        .qitsPitchTarget(targetId = "nav.voice_badge", label = "Voice Live badge")
        .testTag("agents_nav_voice_badge")
        .then(
            if (canToggleMute) {
                Modifier.clickable(
                    role = Role.Button,
                    onClickLabel = description,
                    onClick = onToggleMute,
                )
            } else {
                Modifier.semantics(mergeDescendants = true) {}
            },
        )
    Badge(
        modifier = badgeModifier,
        containerColor = containerColor,
        contentColor = contentColor,
    ) {
        Icon(
            painter = painterResource(if (isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic),
            contentDescription = description,
            modifier = Modifier.size(12.dp),
        )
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
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .qitsPitchTarget(targetId = "common.project_picker", label = "Project picker")
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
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
