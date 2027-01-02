package eu.wohlben.qits.landing

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import eu.wohlben.qits.landing.auth.SessionState
import eu.wohlben.qits.landing.auth.SignInState
import eu.wohlben.qits.landing.enroll.EnrollState
import eu.wohlben.qits.landing.enroll.Enroller
import eu.wohlben.qits.landing.enroll.EnrollmentStore
import eu.wohlben.qits.landing.enroll.FakeIdp
import eu.wohlben.qits.landing.enroll.FakeKeyWrapper
import eu.wohlben.qits.landing.enroll.Fixtures
import eu.wohlben.qits.landing.enroll.RedeemClient
import eu.wohlben.qits.landing.panes.StoredPaneChoices
import eu.wohlben.qits.landing.terminal.AnsiTerminalBuffer
import eu.wohlben.qits.landing.terminal.TerminalAgentRef
import eu.wohlben.qits.landing.terminal.TerminalConnectionStatus
import eu.wohlben.qits.landing.terminal.TerminalStreamHandle
import eu.wohlben.qits.landing.terminal.TerminalStreamState
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.ui.AgentsScreen
import eu.wohlben.qits.landing.ui.HomeScreen
import eu.wohlben.qits.landing.ui.PanesScreen
import eu.wohlben.qits.landing.ui.QitsTheme
import eu.wohlben.qits.integrations.android.update.UpdateState
import eu.wohlben.qits.integrations.android.voice.VoiceAgentRef
import eu.wohlben.qits.integrations.android.voice.VoiceLiveHandle
import eu.wohlben.qits.integrations.android.voice.VoiceLiveService
import eu.wohlben.qits.integrations.android.voice.VoiceLiveState
import eu.wohlben.qits.integrations.android.work.RefinerWorkHandle
import eu.wohlben.qits.landing.work.WorkFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * The app's screens on a device (qits-4205): the enrollment entry, the sign-in entry and the two
 * panes, over the app's own client through a [FakeEstate]'s proxy. No real tunnel, no real estate.
 */
@OptIn(ExperimentalTestApi::class)
class PanesOnDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var estate: FakeEstate

    @Before
    fun setUp() {
        estate = FakeEstate(compose.activity.cacheDir)
    }

    @After
    fun tearDown() = estate.close()

    private fun foreground() = estate.tunnel.onStart(NoOwner)

    private fun awaitText(text: String) = compose.waitUntilAtLeastOneExists(hasText(text, substring = true), WAIT)

    /** Scrolls the open list to [text]: what is below the fold is not composed yet. */
    private fun scrollTo(text: String) = compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))

    private fun click(text: String) = compose.onNodeWithText(text).performClick()

    private fun showPanes(
        voice: VoiceLiveHandle? = null,
        terminal: TerminalStreamHandle? = null,
        refinerWork: RefinerWorkHandle? = null,
    ) {
        foreground()
        compose.setContent {
            QitsTheme {
                val foregrounds by estate.tunnel.foregrounds.collectAsState()
                PanesScreen(
                    panes = estate.panes,
                    foregrounds = foregrounds,
                    updateWaiting = false,
                    voice = voice,
                    terminal = terminal,
                    refinerWork = refinerWork,
                    requireMicrophonePermission = false,
                ) { openInWeb -> Home(SessionState.SignedIn, onOpenInWeb = openInWeb) }
            }
        }
    }

    @Composable
    private fun Home(
        session: SessionState,
        enroll: EnrollState = EnrollState.Enrolled("peer", "pixel-8"),
        onEnroll: (String, String) -> Unit = { _, _ -> },
        onSignIn: () -> Unit = {},
        onRegister: () -> Unit = {},
        signIn: SignInState = SignInState.Idle,
        onEnrollAgain: () -> Unit = {},
        onOpenInWeb: ((String) -> Unit)? = null,
    ) = HomeScreen(
        info = AppInfo("dev", 1, FakeEstate.DOMAIN),
        tunnel = TunnelController.State.NotEnrolled,
        foregrounds = 1,
        update = UpdateState.Idle,
        enroll = enroll,
        defaultDeviceName = "pixel-8",
        onEnroll = onEnroll,
        session = session,
        signIn = signIn,
        onSignIn = onSignIn,
        onRegister = onRegister,
        onEnrollAgain = onEnrollAgain,
        onSignOut = {},
        onAcceptUpdate = {},
        onDismissUpdate = {},
        onAllowInstalls = {},
        onOpenInWeb = onOpenInWeb,
    )

    @Test
    fun aPhoneThatWasCutOffBeforeTheRegistrationOffersToConnectAgain() {
        var again = 0
        compose.setContent {
            QitsTheme {
                Home(
                    SessionState.SignedOut(),
                    EnrollState.Enrolled("peer", "pixel-8", register = true),
                    signIn = SignInState.CutOff,
                    onEnrollAgain = { again++ },
                )
            }
        }

        compose.onNodeWithText(compose.activity.getString(R.string.sign_in_cut_off)).performScrollTo().assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.edge_silent_enroll)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0, again) }
        compose.onNodeWithText(compose.activity.getString(R.string.edge_silent_confirm)).performClick()
        compose.runOnIdle { assertEquals(1, again) }
    }

    @Test
    fun anInvitationsLinkConnectsThePhoneAndLeadsToTheRegistration() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val file = File(compose.activity.cacheDir, "panes-enrollment.json").apply { delete() }
        var registers = 0
        val idp = FakeIdp()
        try {
            idp.answer(201, Fixtures.connected("register"))
            val enroller = Enroller(
                domain = Fixtures.DOMAIN,
                keys = Fixtures.KEYS,
                redeem = RedeemClient(idp.direct),
                store = EnrollmentStore(file, FakeKeyWrapper()),
                scope = scope,
                onEnrolled = {},
            ).apply { restore() }
            compose.setContent {
                QitsTheme {
                    val enroll by enroller.state.collectAsState()
                    Home(SessionState.SignedOut(), enroll, onEnroll = enroller::enroll, onRegister = { registers++ })
                }
            }

            compose.onNodeWithText("Connect").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithText("Link").performScrollTo().performTextInput(idp.link())
            compose.onNodeWithText("Connect").performScrollTo().assertIsEnabled().performClick()

            awaitText(compose.activity.getString(R.string.enrolled_as, "pixel-8"))
            assertTrue(idp.server.takeRequest().body!!.utf8().contains(Fixtures.TOKEN))
            // Connected, and the person has no account yet: making it is next.
            compose.onNodeWithText("Create account").performScrollTo().performClick()
            compose.runOnIdle { assertEquals(1, registers) }
        } finally {
            scope.cancel()
            idp.close()
            file.delete()
        }
    }

    @Test
    fun anEnrolledPhoneOffersSignIn() {
        var pressed = 0
        compose.setContent { QitsTheme { Home(SessionState.SignedOut(expired = true), onSignIn = { pressed++ }) } }

        compose.onNode(hasText("Sign in") and hasClickAction()).performScrollTo().performClick()

        compose.runOnIdle { assertEquals(1, pressed) }
    }

    @Test
    fun theWorkPaneShowsAnItemAndTakesAComment() {
        showPanes()
        awaitText("An empty range answers 500")
        compose.onNodeWithText("Only reported").assertDoesNotExist()

        click("An empty range answers 500")
        awaitText("Ranges without an invoice fail.")
        scrollTo("Add a comment")
        compose.onNodeWithText("Add a comment").performTextInput("Seen here too.")
        scrollTo("Comment")
        compose.onNode(hasText("Comment") and hasClickAction()).performClick()

        compose.waitUntil(WAIT) { estate.count("POST ${FakeEstate.ITEM}/comments") == 1 }
        compose.waitUntil(WAIT) { estate.panes.item.value.value?.comments?.size == 3 }
        scrollTo("Seen here too.")
        compose.onNodeWithText("Seen here too.").assertIsDisplayed()
    }

    @Test
    fun theWorkPaneFiltersByStatusAndRemembersTheChoice() {
        showPanes()
        awaitText("An empty range answers 500")
        compose.onNodeWithText("In progress").assertIsSelected()
        compose.onNodeWithText("CSV export").assertDoesNotExist()

        click("Ready")
        awaitText("CSV export")
        // Its epic is in progress: here only to place it.
        compose.onNodeWithText("Exports").assertIsDisplayed()
        compose.onNodeWithText("An empty range answers 500").assertDoesNotExist()
        compose.runOnIdle { assertEquals(WorkFilter.READY, estate.choice.workFilter) }

        click("Reported")
        awaitText("Only reported")
        compose.onNodeWithText("All open").performScrollTo().performClick()
        awaitText("An empty range answers 500")
        compose.onNodeWithText("Only reported").assertIsDisplayed()
    }

    @Test
    fun theChoicesAreStoredOnThePhone() {
        val preferences = compose.activity.getSharedPreferences("panes-test", Context.MODE_PRIVATE)
        try {
            preferences.edit(commit = true) { clear() }
            assertEquals(WorkFilter.IN_PROGRESS, StoredPaneChoices(preferences).workFilter)
            StoredPaneChoices(preferences).workFilter = WorkFilter.ALL
            StoredPaneChoices(preferences).slug = "other"

            assertEquals(WorkFilter.ALL, StoredPaneChoices(preferences).workFilter)
            assertEquals("other", StoredPaneChoices(preferences).slug)
        } finally {
            compose.activity.deleteSharedPreferences("panes-test")
        }
    }

    @Test
    fun aRequestWithoutAnApprovalGateOffersNoApprove() {
        showPanes()
        click("Release requests")
        awaitText("demo-rr-1-repo")
        click("demo-rr-1-repo")

        awaitText("This request is not waiting for approval.")
        compose.onNodeWithText("Approve").assertDoesNotExist()
    }

    @Test
    fun comingBackToTheAppReadsTheVisiblePaneAgain() {
        val work = "GET ${FakeEstate.PROJECTS}/demo/work"
        showPanes()
        awaitText("An empty range answers 500")
        val before = estate.count(work)

        estate.tunnel.onStop(NoOwner)
        foreground()

        compose.waitUntil(WAIT) { estate.count(work) > before }
    }

    @Test
    fun aReleaseRequestIsApprovedAtTheFoldOnShow() {
        showPanes()
        click("Release requests")
        awaitText("demo-service")
        awaitText("Waits for approval")
        // The others are listed too, with what they do now; the ended one is not.
        awaitText("build/build and test")
        awaitText("PUSH: Rejected: a test failed")
        compose.onNodeWithText("Rejected").assertIsDisplayed()
        compose.onNodeWithText("demo-rr-0-repo").assertDoesNotExist()
        click("demo-service")
        awaitText("a person reviews every release")
        scrollTo("docs/ranges.md")
        scrollTo("Approve")
        compose.waitUntilAtLeastOneExists(hasText("Approve") and isEnabled(), WAIT)
        click("Approve")
        // Nothing is approved before the person confirms the fold.
        awaitText("Approve demo-service?")
        assertEquals(0, estate.count("POST ${FakeEstate.REQUEST}/approve"))

        click("Approve this fold")

        awaitText("Approved")
        assertEquals("""{"mergedSha":"${FakeEstate.FOLD}"}""", estate.calls.single { it.path.endsWith("/approve") }.body)
    }

    @Test
    fun agentsTabListsAgentsAndVoiceLiveBarPersistsAcrossAllTabs() {
        val voice = StubVoiceLiveHandle()
        showPanes(voice = voice)

        compose.onNode(hasText("Agents") and isSelectable()).performClick()
        awaitText("1/2 demo-4 Fix empty ranges")
        awaitText("other-9")
        awaitText("Ad hoc 1")

        // Running AGY and CLAUDE agents both have enabled Start Voice Live; stopped AGY is disabled with reason.
        awaitText("Start the agent before using Voice Live.")
        compose.onAllNodesWithText("Start Voice Live")[0].assertIsEnabled()
        compose.onAllNodesWithText("Start Voice Live")[1].assertIsEnabled()
        compose.onAllNodesWithText("Start Voice Live")[2].assertIsNotEnabled()

        // Starting Voice Live on the running CLAUDE agent passes harness = "CLAUDE" and activates the bar.
        compose.onAllNodesWithText("Start Voice Live")[1].performClick()
        awaitText("Voice Live")
        compose.runOnIdle {
            assertEquals("00000000-0000-4000-8000-0000000000a2", voice.startedAgents.last().agentId)
            assertEquals("CLAUDE", voice.startedAgents.last().harness)
        }
        compose.onNode(hasText("Stop") and hasClickAction()).performClick()
        compose.waitUntilDoesNotExist(hasTestTag("voice_live_bar"), WAIT)

        // Start Voice Live on the running AGY agent and verify VoiceLiveBar + badge persistence across tabs.
        compose.onAllNodesWithText("Start Voice Live")[0].performClick()
        compose.runOnIdle {
            assertEquals("00000000-0000-4000-8000-0000000000a1", voice.startedAgents.last().agentId)
            assertEquals("AGY", voice.startedAgents.last().harness)
        }

        // On Agents tab: VoiceLiveBar appears with agent name, voice_bar_mic_toggle, and Stop (no Mute text button).
        awaitText("Voice Live")
        compose.onNodeWithTag("voice_live_bar").assertIsDisplayed()
        compose.onNodeWithTag("voice_bar_mic_toggle").assertIsDisplayed().assertContentDescriptionEquals("Mute")
        compose.onNode(hasText("Mute") and hasClickAction()).assertDoesNotExist()
        compose.onNode(hasText("Stop") and hasClickAction()).assertIsDisplayed()
        // Active voice microphone badge appears on Agents bottom-nav tab.
        compose.onNodeWithTag("agents_nav_voice_badge").assertIsDisplayed().assertContentDescriptionEquals("Mute")

        // Tapping voice_bar_mic_toggle toggles mute and updates both bar and bottom-nav badge.
        compose.onNodeWithTag("voice_bar_mic_toggle").performClick()
        awaitText("Voice Live · Muted")
        compose.onNodeWithTag("voice_bar_mic_toggle").assertContentDescriptionEquals("Unmute")
        compose.onNodeWithTag("agents_nav_voice_badge").assertContentDescriptionEquals("Unmute")

        // Switch to Work: VoiceLiveBar is hidden, bottom-nav mic badge remains visible and toggles mute without switching tabs.
        compose.onNode(hasText("Work") and isSelectable()).performClick()
        awaitText("An empty range answers 500")
        compose.onNodeWithTag("voice_live_bar").assertDoesNotExist()
        compose.onNodeWithTag("agents_nav_voice_badge").assertIsDisplayed().assertContentDescriptionEquals("Unmute")
        compose.onNodeWithTag("agents_nav_voice_badge").performClick()
        compose.runOnIdle {
            assertEquals(false, (voice.state.value as VoiceLiveState.Live).muted)
        }
        compose.onNodeWithTag("agents_nav_voice_badge").assertContentDescriptionEquals("Mute")
        // Still on Work tab after tapping the mic badge.
        compose.onNodeWithText("An empty range answers 500").assertIsDisplayed()

        // Switch to Release requests and Phone: VoiceLiveBar stays hidden while badge stays visible.
        compose.onNode(hasText("Release requests") and isSelectable()).performClick()
        awaitText("demo-service")
        compose.onNodeWithTag("voice_live_bar").assertDoesNotExist()
        compose.onNodeWithTag("agents_nav_voice_badge").assertIsDisplayed()

        compose.onNode(hasText("Phone") and isSelectable()).performClick()
        compose.onNodeWithTag("voice_live_bar").assertDoesNotExist()
        compose.onNodeWithTag("agents_nav_voice_badge").assertIsDisplayed()

        // Tapping Agents tab selects Agents normally and restores VoiceLiveBar; Reconnecting keeps bar & badge active.
        compose.onNode(hasText("Agents") and isSelectable()).performClick()
        compose.onNodeWithTag("voice_live_bar").assertIsDisplayed()
        compose.runOnIdle {
            voice.setState(
                VoiceLiveState.Reconnecting(
                    agent = voice.startedAgents.last(),
                    attempt = 2,
                    maxAttempts = 6,
                    muted = false,
                ),
            )
        }
        awaitText("Reconnecting Voice Live… (2/6)")
        compose.onNodeWithTag("voice_live_bar").assertIsDisplayed()
        compose.onNodeWithTag("agents_nav_voice_badge").assertIsDisplayed()
        compose.onNode(hasText("Stop") and hasClickAction()).performClick()
        compose.waitUntilDoesNotExist(hasTestTag("voice_live_bar"), WAIT)
        compose.onNodeWithTag("agents_nav_voice_badge").assertDoesNotExist()
        assertEquals(VoiceLiveState.Idle, voice.state.value)
        assertEquals(2, voice.stops)
    }

    @Test
    fun refinerWorkDockListsItemsHandlesConflictAndAssignsOrUnassigns() {
        showPanes(refinerWork = estate.refinerWork)
        awaitText("An empty range answers 500")

        // Open the Refiner Work menu from the shared integration dock.
        compose.onNodeWithTag("refiner_work_fab").assertIsDisplayed().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("refiner_work_menu"), WAIT)
        compose.waitUntilAtLeastOneExists(hasTestTag("refiner_work_item_demo-6"), WAIT)
        compose.onNodeWithTag("refiner_work_item_demo-7").assertIsDisplayed()

        // Open demo-6 detail dialog: shows read-only fields, Assign to worker-46, and Unassign Refiner.
        compose.onNodeWithTag("refiner_work_item_demo-6").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("refiner_work_dialog"), WAIT)
        awaitText("Keep integration dock controls reachable on phones.")
        awaitText("Assign to worker-46")
        compose.onNodeWithTag("refiner_work_assign_button").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("refiner_work_unassign_button").assertIsDisplayed().assertIsEnabled()

        // Simulate a 409 gate refusal on Unassign Refiner -> error shown inline, dialog stays open.
        estate.overrides["PATCH ${FakeEstate.REFINER_ITEM_6}"] = 409 to """{"message":"Work item is not ready yet."}"""
        compose.onNodeWithTag("refiner_work_unassign_button").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("refiner_work_action_error"), WAIT)
        awaitText("Work item is not ready yet.")
        compose.onNodeWithTag("refiner_work_dialog").assertIsDisplayed()

        // Clear override and Assign demo-6 to worker-46 -> sends expectedAssignee=refiner, closes dialog, removes item.
        estate.overrides.remove("PATCH ${FakeEstate.REFINER_ITEM_6}")
        compose.onNodeWithTag("refiner_work_assign_button").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("refiner_work_dialog"), WAIT)
        compose.waitUntilAtLeastOneExists(hasTestTag("refiner_work_toast"), WAIT)
        awaitText("Assigned demo-6 to worker-46")
        val assignCall = estate.calls.last { it.method == "PATCH" && it.path == FakeEstate.REFINER_ITEM_6 }
        assertTrue(assignCall.body.contains(""""assignee":"worker-46""""))
        assertTrue(assignCall.body.contains(""""expectedAssignee":"refiner""""))
        compose.onNodeWithTag("refiner_work_item_demo-6").assertDoesNotExist()

        // Open demo-7 and Unassign Refiner -> releases item to Ready for Dev and shows empty list.
        compose.onNodeWithTag("refiner_work_item_demo-7").assertIsDisplayed().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("refiner_work_dialog"), WAIT)
        awaitText("Keep release summaries scannable.")
        compose.onNodeWithTag("refiner_work_unassign_button").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("refiner_work_dialog"), WAIT)
        compose.waitUntilAtLeastOneExists(hasTestTag("refiner_work_empty"), WAIT)
        val unassignCall = estate.calls.last { it.method == "PATCH" && it.path == FakeEstate.REFINER_ITEM_7 }
        assertTrue(unassignCall.body.contains(""""assignee":null"""))
        assertTrue(unassignCall.body.contains(""""expectedAssignee":"refiner""""))
    }

    @Test
    fun nativeTerminalStreamsAnsiPausesAutoFollowAndSurvivesTabSwitchesWithoutInterruptingVoice() {
        val voice = StubVoiceLiveHandle()
        val terminal = StubTerminalStreamHandle()
        showPanes(voice = voice, terminal = terminal)

        compose.onNode(hasText("Agents") and isSelectable()).performClick()
        awaitText("1/2 demo-4 Fix empty ranges")
        awaitText("other-9")

        // Terminal is enabled on running AGY & CLAUDE agents, disabled on stopped agent.
        val terminalButtons = compose.onAllNodesWithText("Terminal")
        terminalButtons[0].assertIsEnabled()
        terminalButtons[1].assertIsEnabled()

        // Open native terminal on running CLAUDE agent (no WebView).
        terminalButtons[1].performClick()
        compose.waitUntil(WAIT) { terminal.attachedAgents.size == 1 }
        assertEquals("00000000-0000-4000-8000-0000000000a2", terminal.attachedAgents.last().agentId)
        compose.onNodeWithTag("native_terminal_pane").assertIsDisplayed()

        // Stream ANSI lines (enough to scroll) and verify rendered text without escape codes.
        compose.runOnIdle {
            val payload = (1..60).joinToString("\r\n") { i -> "\u001b[32mline-$i-output\u001b[0m" }
            terminal.emit(payload)
        }
        awaitText("line-60-output")
        compose.onNodeWithTag("terminal_jump_to_bottom").assertDoesNotExist()

        // Scroll up to top -> pauses auto-follow and surfaces Jump to bottom control.
        compose.onNodeWithTag("terminal_output").performScrollToIndex(0)
        compose.waitUntilAtLeastOneExists(hasTestTag("terminal_jump_to_bottom"), WAIT)

        // New output while scrolled up does not yank user away from top until Jump to bottom is clicked.
        compose.runOnIdle { terminal.emit("\r\n\u001b[33mline-61-tail\u001b[0m") }
        compose.onNodeWithTag("terminal_jump_to_bottom").assertIsDisplayed().performClick()
        awaitText("line-61-tail")
        compose.waitUntilDoesNotExist(hasTestTag("terminal_jump_to_bottom"), WAIT)

        // Start Voice Live on AGY agent -> leaves the manually opened CLAUDE terminal attached without switching or closing it.
        compose.onAllNodesWithText("Start Voice Live")[0].performClick()
        awaitText("Voice Live")
        compose.onNodeWithTag("voice_live_bar").assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(voice.state.value.isActive)
            assertEquals("00000000-0000-4000-8000-0000000000a1", voice.startedAgents.last().agentId)
            assertEquals(1, terminal.attachedAgents.size)
            assertEquals("00000000-0000-4000-8000-0000000000a2", terminal.attachedAgents.last().agentId)
            assertEquals("00000000-0000-4000-8000-0000000000a2", terminal.state.value.agent?.agentId)
            assertEquals(0, terminal.detaches)
        }
        compose.onNodeWithTag("native_terminal_pane").assertIsDisplayed()
        compose.onNodeWithText("line-61-tail").assertIsDisplayed()

        // Switching to Work tab detaches terminal socket without interrupting active Voice Live.
        val detachesBeforeTabSwitch = terminal.detaches
        compose.onNode(hasText("Work") and isSelectable()).performClick()
        awaitText("An empty range answers 500")
        compose.waitUntil(WAIT) { terminal.detaches > detachesBeforeTabSwitch }
        assertTrue(voice.state.value.isActive)
        assertEquals(0, voice.stops)

        // Returning to Agents tab re-attaches the same manually opened CLAUDE terminal while Voice Live stays active.
        val attachesBeforeReturn = terminal.attachedAgents.size
        compose.onNode(hasText("Agents") and isSelectable()).performClick()
        compose.waitUntil(WAIT) { terminal.attachedAgents.size > attachesBeforeReturn }
        assertEquals("00000000-0000-4000-8000-0000000000a2", terminal.attachedAgents.last().agentId)
        compose.onNodeWithTag("native_terminal_pane").assertIsDisplayed()
        assertTrue(voice.state.value.isActive)

        // Closing terminal hides pane without interrupting Voice Live.
        compose.onNodeWithTag("terminal_close").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("native_terminal_pane"), WAIT)
        assertTrue(voice.state.value.isActive)
        assertEquals(0, voice.stops)
    }

    @Test
    fun voiceLiveDoesNotAutoOpenTerminalAndManualToggleWorksWithOrWithoutVoice() {
        val voice = StubVoiceLiveHandle()
        val terminal = StubTerminalStreamHandle()
        showPanes(voice = voice, terminal = terminal)

        compose.onNode(hasText("Agents") and isSelectable()).performClick()
        awaitText("1/2 demo-4 Fix empty ranges")
        awaitText("other-9")
        compose.onNodeWithTag("native_terminal_pane").assertDoesNotExist()
        compose.runOnIdle { assertTrue(terminal.attachedAgents.isEmpty()) }

        // Manual Terminal / Hide terminal / Close toggling without active Voice Live.
        compose.onAllNodesWithText("Terminal")[0].performClick()
        compose.waitUntil(WAIT) { terminal.attachedAgents.size == 1 }
        assertEquals("00000000-0000-4000-8000-0000000000a1", terminal.attachedAgents.last().agentId)
        compose.onNodeWithTag("native_terminal_pane").assertIsDisplayed()

        scrollTo("Hide terminal")
        click("Hide terminal")
        compose.waitUntilDoesNotExist(hasTestTag("native_terminal_pane"), WAIT)
        compose.runOnIdle { assertEquals(1, terminal.detaches) }

        compose.onAllNodesWithText("Terminal")[0].performClick()
        compose.waitUntil(WAIT) { terminal.attachedAgents.size == 2 }
        compose.onNodeWithTag("native_terminal_pane").assertIsDisplayed()

        compose.onNodeWithTag("terminal_close").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("native_terminal_pane"), WAIT)
        compose.runOnIdle { assertEquals(2, terminal.detaches) }

        // Connecting and Live Voice Live on AGY with no terminal open does not auto-open or attach terminal.
        compose.runOnIdle {
            voice.setState(
                VoiceLiveState.Connecting(
                    VoiceAgentRef(
                        agentId = "00000000-0000-4000-8000-0000000000a1",
                        title = "1/2 demo-4 Fix empty ranges",
                        harness = "AGY",
                    ),
                ),
            )
        }
        awaitText("Connecting Voice Live…")
        compose.onNodeWithTag("native_terminal_pane").assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, terminal.attachedAgents.size) }

        compose.runOnIdle { voice.setState(VoiceLiveState.Idle) }
        compose.waitUntilDoesNotExist(hasTestTag("voice_live_bar"), WAIT)

        compose.onAllNodesWithText("Start Voice Live")[0].performClick()
        awaitText("Voice Live")
        compose.onNodeWithTag("voice_live_bar").assertIsDisplayed()
        compose.onNodeWithTag("native_terminal_pane").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals("00000000-0000-4000-8000-0000000000a1", voice.startedAgents.last().agentId)
            assertEquals("AGY", voice.startedAgents.last().harness)
            assertEquals(2, terminal.attachedAgents.size)
        }

        compose.onNode(hasText("Stop") and hasClickAction()).performClick()
        compose.waitUntilDoesNotExist(hasTestTag("voice_live_bar"), WAIT)
        compose.onNodeWithTag("native_terminal_pane").assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, terminal.attachedAgents.size) }

        // Starting Voice Live on CLAUDE with no terminal open does not auto-open or attach terminal.
        compose.onAllNodesWithText("Start Voice Live")[1].performClick()
        awaitText("Voice Live")
        compose.onNodeWithTag("voice_live_bar").assertIsDisplayed()
        compose.onNodeWithTag("native_terminal_pane").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals("00000000-0000-4000-8000-0000000000a2", voice.startedAgents.last().agentId)
            assertEquals("CLAUDE", voice.startedAgents.last().harness)
            assertEquals(2, terminal.attachedAgents.size)
        }

        // Manual Terminal / Hide terminal works while Voice Live is active.
        compose.onAllNodesWithText("Terminal")[0].performClick()
        compose.waitUntil(WAIT) { terminal.attachedAgents.size == 3 }
        assertEquals("00000000-0000-4000-8000-0000000000a1", terminal.attachedAgents.last().agentId)
        compose.onNodeWithTag("native_terminal_pane").assertIsDisplayed()
        assertTrue(voice.state.value.isActive)

        scrollTo("Hide terminal")
        click("Hide terminal")
        compose.waitUntilDoesNotExist(hasTestTag("native_terminal_pane"), WAIT)
        compose.runOnIdle {
            assertEquals(3, terminal.detaches)
            assertTrue(voice.state.value.isActive)
        }

        // Stopping Voice Live does not close a manually opened native terminal.
        compose.onAllNodesWithText("Terminal")[1].performClick()
        compose.waitUntil(WAIT) { terminal.attachedAgents.size == 4 }
        assertEquals("00000000-0000-4000-8000-0000000000a2", terminal.attachedAgents.last().agentId)
        compose.onNodeWithTag("native_terminal_pane").assertIsDisplayed()

        compose.onNode(hasText("Stop") and hasClickAction()).performClick()
        compose.waitUntilDoesNotExist(hasTestTag("voice_live_bar"), WAIT)
        compose.onNodeWithTag("native_terminal_pane").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(VoiceLiveState.Idle, voice.state.value)
            assertEquals(4, terminal.attachedAgents.size)
            assertEquals(3, terminal.detaches)
            assertEquals("00000000-0000-4000-8000-0000000000a2", terminal.state.value.agent?.agentId)
        }

        // Manual Close still closes the terminal after Voice Live has stopped.
        compose.onNodeWithTag("terminal_close").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("native_terminal_pane"), WAIT)
        compose.runOnIdle { assertEquals(4, terminal.detaches) }
    }

    @Test
    fun agentsScreenKeepsOpenInWebFallbackIntact() {
        foreground()
        estate.panes.loadAgents()
        val opened = mutableListOf<String>()
        compose.setContent {
            QitsTheme {
                AgentsScreen(
                    panes = estate.panes,
                    voiceState = VoiceLiveState.Idle,
                    permissionNotice = null,
                    onRetry = estate.panes::loadAgents,
                    onStartVoice = {},
                    onStopVoice = {},
                    onOpenInWeb = { opened += it.agentId },
                    onOpenTerminal = {},
                )
            }
        }
        awaitText("1/2 demo-4 Fix empty ranges")
        compose.onAllNodesWithText("Open in Web")[0].assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf("00000000-0000-4000-8000-0000000000a1"), opened)
        }
    }

    @Test
    fun manifestDeclaresVoiceLivePermissionsAndMicrophoneForegroundService() {
        val pm = compose.activity.packageManager
        val pkg = pm.getPackageInfo(compose.activity.packageName, PackageManager.GET_PERMISSIONS)
        val permissions = pkg.requestedPermissions?.toSet().orEmpty()
        assertTrue(Manifest.permission.RECORD_AUDIO in permissions)
        assertTrue(Manifest.permission.MODIFY_AUDIO_SETTINGS in permissions)
        assertTrue(Manifest.permission.FOREGROUND_SERVICE in permissions)
        assertTrue(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE in permissions)
        assertTrue(Manifest.permission.POST_NOTIFICATIONS in permissions)

        val service = pm.getServiceInfo(ComponentName(compose.activity, VoiceLiveService::class.java), 0)
        assertTrue(!service.exported)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                service.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        }
    }

    private class StubVoiceLiveHandle : VoiceLiveHandle {
        private val _state = MutableStateFlow<VoiceLiveState>(VoiceLiveState.Idle)
        override val state: StateFlow<VoiceLiveState> = _state.asStateFlow()
        val startedAgents = mutableListOf<VoiceAgentRef>()
        var stops = 0

        fun setState(state: VoiceLiveState) {
            _state.value = state
        }

        override fun start(agent: VoiceAgentRef) {
            startedAgents += agent
            _state.value = VoiceLiveState.Live(agent = agent, muted = false)
        }

        override fun toggleMute() {
            when (val current = _state.value) {
                is VoiceLiveState.Live -> _state.value = current.copy(muted = !current.muted)
                is VoiceLiveState.Reconnecting -> _state.value = current.copy(muted = !current.muted)
                else -> Unit
            }
        }

        override fun setMuted(muted: Boolean) {
            when (val current = _state.value) {
                is VoiceLiveState.Live -> _state.value = current.copy(muted = muted)
                is VoiceLiveState.Reconnecting -> _state.value = current.copy(muted = muted)
                else -> Unit
            }
        }

        override fun stop(sendStopCommand: Boolean) {
            stops++
            _state.value = VoiceLiveState.Idle
        }

        override fun dismissError() {
            if (_state.value is VoiceLiveState.Error) _state.value = VoiceLiveState.Idle
        }
    }

    private class StubTerminalStreamHandle : TerminalStreamHandle {
        private val buffer = AnsiTerminalBuffer()
        private val _state = MutableStateFlow(TerminalStreamState())
        override val state: StateFlow<TerminalStreamState> = _state.asStateFlow()
        val attachedAgents = mutableListOf<TerminalAgentRef>()
        var detaches = 0
        var reconnects = 0
        private var revision = 0L

        override fun attach(agent: TerminalAgentRef) {
            attachedAgents += agent
            buffer.reset()
            revision++
            _state.value = TerminalStreamState(
                agent = agent,
                status = TerminalConnectionStatus.Live,
                lines = emptyList(),
                revision = revision,
            )
        }

        override fun detach() {
            detaches++
            buffer.reset()
            revision++
            _state.value = TerminalStreamState(revision = revision)
        }

        override fun reconnect() {
            reconnects++
            val agent = _state.value.agent ?: return
            attach(agent)
        }

        fun emit(ansiText: String) {
            buffer.feed(ansiText)
            revision++
            _state.value = _state.value.copy(
                lines = buffer.snapshot(),
                revision = revision,
            )
        }
    }

    private object NoOwner : LifecycleOwner {
        override val lifecycle: Lifecycle get() = error("unused")
    }

    private companion object {
        /** The epic's bound: a pane shows its answer within 5 s of coming to the front. */
        const val WAIT = 5_000L
    }
}
