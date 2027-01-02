package eu.wohlben.qits.landing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import eu.wohlben.qits.integrations.android.api.ApiResult
import eu.wohlben.qits.integrations.android.pitch.AgentImagePitch
import eu.wohlben.qits.integrations.android.pitch.AgentImageRecord
import eu.wohlben.qits.integrations.android.pitch.AgentPitchFetcher
import eu.wohlben.qits.integrations.android.pitch.LocalPitchOverlayStore
import eu.wohlben.qits.integrations.android.pitch.LocalPitchScreen
import eu.wohlben.qits.integrations.android.pitch.LocalPitchTargetRegistry
import eu.wohlben.qits.integrations.android.pitch.PitchAgentsState
import eu.wohlben.qits.integrations.android.pitch.PitchCaptureHost
import eu.wohlben.qits.integrations.android.pitch.PitchOverlayController
import eu.wohlben.qits.integrations.android.pitch.PitchOverlayStore
import eu.wohlben.qits.integrations.android.pitch.PitchPreviewPill
import eu.wohlben.qits.integrations.android.pitch.PitchTargetRegistry
import eu.wohlben.qits.integrations.android.pitch.PitchViewMode
import eu.wohlben.qits.integrations.android.pitch.SyncPitchOverlayStore
import eu.wohlben.qits.integrations.android.pitch.TargetPitchOverlay
import eu.wohlben.qits.integrations.android.pitch.qitsPitchTarget
import eu.wohlben.qits.integrations.android.update.UpdateState
import eu.wohlben.qits.landing.auth.SessionState
import eu.wohlben.qits.landing.auth.SignInState
import eu.wohlben.qits.landing.enroll.EnrollState
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.ui.HomeScreen
import eu.wohlben.qits.landing.ui.PanesScreen
import eu.wohlben.qits.landing.ui.QitsTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Instrumented Compose tests for in-place agent-pitched PNG overlays and floating preview controls
 * (qits-6184).
 */
@OptIn(ExperimentalTestApi::class)
class PitchOverlayOnDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var estate: FakeEstate

    @Before
    fun setUp() {
        estate = FakeEstate(compose.activity.cacheDir)
    }

    @After
    fun tearDown() = estate.close()

    @Test
    fun modifierQitsPitchTargetSuperimposesActivePitchPngAndMovesNaturallyWhenScrolled() {
        val registry = PitchTargetRegistry()
        val overlayStore = PitchOverlayStore()
        val redPitch = solidImageBitmap(android.graphics.Color.RED)
        val greenPitch = solidImageBitmap(android.graphics.Color.GREEN)
        lateinit var scrollState: androidx.compose.foundation.ScrollState
        var scrollDeltaPx = 0

        compose.setContent {
            QitsTheme {
                scrollState = rememberScrollState()
                scrollDeltaPx = with(LocalDensity.current) { 60.dp.roundToPx() }
                CompositionLocalProvider(
                    LocalPitchTargetRegistry provides registry,
                    LocalPitchOverlayStore provides overlayStore,
                    LocalPitchScreen provides "scroll_demo",
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(scrollState)
                            .testTag("scroll_container"),
                    ) {
                        Spacer(modifier = Modifier.height(120.dp))
                        Box(
                            modifier = Modifier
                                .size(width = 180.dp, height = 96.dp)
                                .background(Color(0xFF0000FF))
                                .qitsPitchTarget("demo.card", label = "Demo card")
                                .testTag("demo_card"),
                        )
                        Spacer(modifier = Modifier.height(900.dp))
                    }
                }
            }
        }

        compose.waitUntil(WAIT) { registry.findTarget("demo.card") != null }
        val initialTop = registry.findTarget("demo.card")!!.boundsInWindow.top

        // Before any pitch is active: renders original Blue background.
        assertCenterPixelColor("demo_card", expectRed = false, expectGreen = false, expectBlue = true)

        // Activate Red pitch PNG -> Modifier.qitsPitchTarget superimposes Red directly over the box.
        compose.runOnIdle { overlayStore.setBitmap("demo.card", redPitch) }
        compose.waitForIdle()
        assertCenterPixelColor("demo_card", expectRed = true, expectGreen = false, expectBlue = false)

        // Swap to Green v2 pitch PNG -> redraws immediately in place.
        compose.runOnIdle { overlayStore.setBitmap("demo.card", greenPitch) }
        compose.waitForIdle()
        assertCenterPixelColor("demo_card", expectRed = false, expectGreen = true, expectBlue = false)

        // Scroll the container by 60dp and verify the target moved upward while keeping the Green overlay glued to it.
        compose.runOnIdle { runBlocking { scrollState.scrollTo(scrollDeltaPx) } }
        compose.waitForIdle()
        val scrolledTop = registry.findTarget("demo.card")!!.boundsInWindow.top
        assertTrue(
            "Expected card to move up after scrolling (initialTop=$initialTop, scrolledTop=$scrolledTop)",
            scrolledTop < initialTop,
        )
        assertCenterPixelColor("demo_card", expectRed = false, expectGreen = true, expectBlue = false)

        // Suppressing overlays (e.g. during PixelCopy) temporarily restores original Blue pixels.
        compose.runOnIdle { overlayStore.suppressed = true }
        compose.waitForIdle()
        assertCenterPixelColor("demo_card", expectRed = false, expectGreen = false, expectBlue = true)

        // Un-suppressing restores Green; clearing restores Blue permanently.
        compose.runOnIdle { overlayStore.suppressed = false }
        compose.waitForIdle()
        assertCenterPixelColor("demo_card", expectRed = false, expectGreen = true, expectBlue = false)

        compose.runOnIdle { overlayStore.setBitmap("demo.card", null) }
        compose.waitForIdle()
        assertCenterPixelColor("demo_card", expectRed = false, expectGreen = false, expectBlue = true)
    }

    @Test
    fun modifierQitsPitchTargetRedrawsWithoutEnclosingGraphicsLayer() {
        val registry = PitchTargetRegistry()
        val overlayStore = PitchOverlayStore()
        val redPitch = solidImageBitmap(android.graphics.Color.RED)
        val greenPitch = solidImageBitmap(android.graphics.Color.GREEN)

        compose.setContent {
            QitsTheme {
                CompositionLocalProvider(
                    LocalPitchTargetRegistry provides registry,
                    LocalPitchOverlayStore provides overlayStore,
                    LocalPitchScreen provides "plain_box_demo",
                ) {
                    Box(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .size(width = 180.dp, height = 96.dp)
                                .background(Color(0xFF0000FF))
                                .qitsPitchTarget("demo.plain_box", label = "Plain box")
                                .testTag("demo_plain_box"),
                        )
                    }
                }
            }
        }

        compose.waitUntil(WAIT) { registry.findTarget("demo.plain_box") != null }
        assertCenterPixelColor("demo_plain_box", expectRed = false, expectGreen = false, expectBlue = true)

        compose.runOnIdle { overlayStore.setBitmap("demo.plain_box", redPitch) }
        compose.waitForIdle()
        assertCenterPixelColor("demo_plain_box", expectRed = true, expectGreen = false, expectBlue = false)

        compose.runOnIdle { overlayStore.setBitmap("demo.plain_box", greenPitch) }
        compose.waitForIdle()
        assertCenterPixelColor("demo_plain_box", expectRed = false, expectGreen = true, expectBlue = false)

        compose.runOnIdle { overlayStore.suppressed = true }
        compose.waitForIdle()
        assertCenterPixelColor("demo_plain_box", expectRed = false, expectGreen = false, expectBlue = true)

        compose.runOnIdle { overlayStore.suppressed = false }
        compose.waitForIdle()
        assertCenterPixelColor("demo_plain_box", expectRed = false, expectGreen = true, expectBlue = false)

        compose.runOnIdle { overlayStore.setBitmap("demo.plain_box", null) }
        compose.waitForIdle()
        assertCenterPixelColor("demo_plain_box", expectRed = false, expectGreen = false, expectBlue = true)
    }

    @Test
    fun floatingPreviewPillTogglesOriginalAndPitchVersionsAndDismissesOverlay() {
        val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val redPng = solidPngBytes(android.graphics.Color.RED)
        val greenPng = solidPngBytes(android.graphics.Color.GREEN)
        val fetcher = object : AgentPitchFetcher {
            override suspend fun listImages(agentId: String): ApiResult<List<AgentImageRecord>> =
                ApiResult.Ok(
                    listOf(
                        AgentImageRecord(
                            id = "0193a1b2-banner.png",
                            path = "/var/tmp/qits-agent-images/$agentId/0193a1b2-banner.png",
                            pitches = listOf(
                                AgentImagePitch(version = 1, note = "Tighter spacing"),
                                AgentImagePitch(version = 2, note = "Higher contrast"),
                            ),
                            latestPitchVersion = 2,
                        ),
                    ),
                )

            override suspend fun fetchPitchImage(agentId: String, imageId: String, version: Int): ApiResult<ByteArray> =
                when (version) {
                    1 -> ApiResult.Ok(redPng)
                    2 -> ApiResult.Ok(greenPng)
                    else -> ApiResult.Refused(404, "No such pitch")
                }
        }
        val controller = PitchOverlayController(
            fetcher = fetcher,
            scope = controllerScope,
            pollIntervalMs = 0L,
        )

        try {
            val registry = PitchTargetRegistry()
            val overlayStore = PitchOverlayStore()
            compose.setContent {
                QitsTheme {
                    SyncPitchOverlayStore(
                        pitchOverlay = controller,
                        overlayStore = overlayStore,
                    )
                    val overlayState by controller.state.collectAsState()

                    CompositionLocalProvider(
                        LocalPitchTargetRegistry provides registry,
                        LocalPitchOverlayStore provides overlayStore,
                        LocalPitchScreen provides "pill_demo",
                    ) {
                        Box(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .size(width = 200.dp, height = 96.dp)
                                    .background(Color(0xFF0000FF))
                                    .qitsPitchTarget("demo.banner", label = "Banner")
                                    .testTag("demo_banner"),
                            )
                            val active = overlayState.activeOverlayFor(
                                registry.targets.mapTo(HashSet()) { it.targetId },
                            )
                            if (active != null) {
                                PitchPreviewPill(
                                    overlay = active,
                                    onSelectOriginal = { controller.showOriginal(active.targetId) },
                                    onSelectVersion = { ver -> controller.selectPitchVersion(active.targetId, ver) },
                                    onDismiss = { controller.dismiss(active.targetId) },
                                    modifier = Modifier.align(Alignment.BottomEnd),
                                )
                            }
                        }
                    }
                }
            }

            // Track submission -> controller fetches latest pitch (v2, Green) and displays the pill.
            controller.trackSubmission(
                agentId = "agent-1",
                imagePathOrId = "/var/tmp/qits-agent-images/agent-1/0193a1b2-banner.png",
                targetId = "demo.banner",
                label = "Banner",
            )

            compose.waitUntilAtLeastOneExists(hasTestTag("pitch_preview_pill"), WAIT)
            compose.waitUntilAtLeastOneExists(hasText("Higher contrast"), WAIT)
            compose.waitUntil(WAIT) { overlayStore.activeBitmap("demo.banner") != null }
            compose.waitForIdle()

            compose.onNodeWithTag("pitch_pill_version_2").assertIsDisplayed().assertIsSelected()
            compose.onNodeWithTag("pitch_pill_note").assertIsDisplayed()
            compose.onNodeWithText("Higher contrast").assertIsDisplayed()
            assertCenterPixelColor("demo_banner", expectRed = false, expectGreen = true, expectBlue = false)

            // Toggle to Original -> pixel returns to Blue.
            compose.onNodeWithTag("pitch_pill_original").assertIsDisplayed().performClick()
            compose.waitUntil(WAIT) { overlayStore.activeBitmap("demo.banner") == null }
            compose.waitForIdle()
            compose.onNodeWithTag("pitch_pill_original").assertIsSelected()
            assertCenterPixelColor("demo_banner", expectRed = false, expectGreen = false, expectBlue = true)

            // Switch to Pitch v1 -> fetches Red PNG and updates note.
            compose.onNodeWithTag("pitch_pill_version_1").assertIsDisplayed().performClick()
            compose.waitUntilAtLeastOneExists(hasText("Tighter spacing"), WAIT)
            compose.waitUntil(WAIT) {
                val expected = controller.state.value.overlaysByTargetId["demo.banner"]?.let {
                    if (it.mode == PitchViewMode.Pitch(1)) it.activeBitmap else null
                }
                expected != null && overlayStore.activeBitmap("demo.banner") === expected
            }
            compose.waitForIdle()
            compose.onNodeWithTag("pitch_pill_version_1").assertIsSelected()
            compose.onNodeWithText("Tighter spacing").assertIsDisplayed()
            assertCenterPixelColor("demo_banner", expectRed = true, expectGreen = false, expectBlue = false)

            // Switch back to Pitch v2 -> instant cached Green PNG.
            compose.onNodeWithTag("pitch_pill_version_2").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Higher contrast"), WAIT)
            compose.waitUntil(WAIT) {
                val expected = controller.state.value.overlaysByTargetId["demo.banner"]?.let {
                    if (it.mode == PitchViewMode.Pitch(2)) it.activeBitmap else null
                }
                expected != null && overlayStore.activeBitmap("demo.banner") === expected
            }
            compose.waitForIdle()
            assertCenterPixelColor("demo_banner", expectRed = false, expectGreen = true, expectBlue = false)

            // Dismiss overlay -> pill disappears and original Blue composable is restored.
            compose.onNodeWithTag("pitch_pill_dismiss").assertIsDisplayed().performClick()
            compose.waitUntil(WAIT) { overlayStore.activeBitmap("demo.banner") == null }
            compose.waitForIdle()
            compose.onNodeWithTag("pitch_preview_pill").assertDoesNotExist()
            assertCenterPixelColor("demo_banner", expectRed = false, expectGreen = false, expectBlue = true)
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun pitchCaptureHostSyncsControllerUpdatesIntoOverlayStoreAndDrawsPixels() {
        val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val greenPng = solidPngBytes(android.graphics.Color.GREEN)
        val fetcher = object : AgentPitchFetcher {
            override suspend fun listImages(agentId: String): ApiResult<List<AgentImageRecord>> =
                ApiResult.Ok(
                    listOf(
                        AgentImageRecord(
                            id = "host-card.png",
                            pitches = listOf(AgentImagePitch(version = 1, note = "Host pitch")),
                            latestPitchVersion = 1,
                        ),
                    ),
                )

            override suspend fun fetchPitchImage(agentId: String, imageId: String, version: Int): ApiResult<ByteArray> =
                ApiResult.Ok(greenPng)
        }
        val controller = PitchOverlayController(
            fetcher = fetcher,
            scope = controllerScope,
            pollIntervalMs = 0L,
        )

        try {
            val registry = PitchTargetRegistry()
            var hostOverlayStore: PitchOverlayStore? = null
            compose.setContent {
                QitsTheme {
                    PitchCaptureHost(
                        currentScreen = "host_demo",
                        agentsState = PitchAgentsState(agents = emptyList()),
                        onRefreshAgents = {},
                        activeVoiceAgentId = null,
                        activeTerminalAgentId = null,
                        submitter = null,
                        pitchOverlay = controller,
                        registry = registry,
                    ) { _, _, _ ->
                        hostOverlayStore = LocalPitchOverlayStore.current
                        Box(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .size(width = 180.dp, height = 96.dp)
                                    .background(Color(0xFF0000FF))
                                    .qitsPitchTarget("demo.host_card", label = "Host card")
                                    .testTag("demo_host_card"),
                            )
                        }
                    }
                }
            }

            compose.waitUntil(WAIT) { registry.findTarget("demo.host_card") != null && hostOverlayStore != null }
            assertCenterPixelColor("demo_host_card", expectRed = false, expectGreen = false, expectBlue = true)

            controller.trackSubmission(
                agentId = "agent-1",
                imagePathOrId = "host-card.png",
                targetId = "demo.host_card",
                label = "Host card",
            )
            compose.waitUntil(WAIT) { hostOverlayStore?.activeBitmap("demo.host_card") != null }
            compose.waitForIdle()
            assertCenterPixelColor("demo_host_card", expectRed = false, expectGreen = true, expectBlue = false)

            compose.runOnIdle { controller.showOriginal("demo.host_card") }
            compose.waitUntil(WAIT) { hostOverlayStore?.activeBitmap("demo.host_card") == null }
            compose.waitForIdle()
            assertCenterPixelColor("demo_host_card", expectRed = false, expectGreen = false, expectBlue = true)

            compose.runOnIdle { controller.selectPitchVersion("demo.host_card", 1) }
            compose.waitUntil(WAIT) { hostOverlayStore?.activeBitmap("demo.host_card") != null }
            compose.waitForIdle()
            assertCenterPixelColor("demo_host_card", expectRed = false, expectGreen = true, expectBlue = false)

            compose.runOnIdle { controller.dismiss("demo.host_card") }
            compose.waitUntil(WAIT) { hostOverlayStore?.activeBitmap("demo.host_card") == null }
            compose.waitForIdle()
            assertCenterPixelColor("demo_host_card", expectRed = false, expectGreen = false, expectBlue = true)
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun floatingPreviewPillSupportsCompactSelectorWhenMoreThanThreeVersionsExist() {
        val pitches = (1..4).map { v -> AgentImagePitch(version = v, note = "Revision $v") }
        val overlayState = TargetPitchOverlay(
            targetId = "work.filter_chips",
            agentId = "agent-1",
            imageId = "img.png",
            pitches = pitches,
            mode = PitchViewMode.Pitch(4),
            lastSeenVersion = 4,
        )
        val selectedVersions = mutableListOf<Int>()

        compose.setContent {
            QitsTheme {
                Box(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                    PitchPreviewPill(
                        overlay = overlayState,
                        onSelectOriginal = {},
                        onSelectVersion = { ver -> selectedVersions += ver },
                        onDismiss = {},
                        modifier = Modifier.align(Alignment.BottomEnd),
                    )
                }
            }
        }

        compose.onNodeWithTag("pitch_preview_pill").assertIsDisplayed()
        compose.onNodeWithTag("pitch_pill_prev_version").assertIsDisplayed().performClick()
        assertEquals(listOf(3), selectedVersions)

        // Open the version dropdown menu and pick v1 directly.
        compose.onNodeWithTag("pitch_pill_version_menu").assertIsDisplayed().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("pitch_pill_version_1"), WAIT)
        compose.onNodeWithTag("pitch_pill_version_1").performClick()
        assertEquals(listOf(3, 1), selectedVersions)
    }

    @Test
    fun panesScreenFetchesPitchesFromFakeEstateMapsToTargetIdAndControlsOverlay() {
        val agentId = "00000000-0000-4000-8000-0000000000a1"
        val imageId = "0193a1b2-capture.png"
        val redPng = solidPngBytes(android.graphics.Color.RED)
        val greenPng = solidPngBytes(android.graphics.Color.GREEN)

        estate.agentImageListings[agentId] = """
            {
              "images": [
                {
                  "id": "$imageId",
                  "filename": "$imageId",
                  "contentType": "image/png",
                  "size": ${redPng.size},
                  "createdAt": "2027-01-01T00:00:00Z",
                  "width": 16,
                  "height": 16,
                  "path": "/workspace/.qits-images/$imageId",
                  "pitches": [
                    {
                      "version": 1,
                      "note": "Compact chips v1",
                      "hasHtml": false,
                      "width": 16,
                      "height": 16,
                      "imageSize": ${redPng.size},
                      "createdAt": "2027-01-01T00:01:00Z",
                      "imagePath": "/workspace/.qits-images/$imageId.pitches/v1.png"
                    },
                    {
                      "version": 2,
                      "note": "Rounded chips v2",
                      "hasHtml": false,
                      "width": 16,
                      "height": 16,
                      "imageSize": ${greenPng.size},
                      "createdAt": "2027-01-01T00:02:00Z",
                      "imagePath": "/workspace/.qits-images/$imageId.pitches/v2.png"
                    }
                  ],
                  "latestPitchVersion": 2,
                  "latestPitchAt": "2027-01-01T00:02:00Z"
                }
              ]
            }
        """.trimIndent()
        estate.pitchImages["$agentId/$imageId/1"] = redPng
        estate.pitchImages["$agentId/$imageId/2"] = greenPng

        val registry = PitchTargetRegistry()
        estate.tunnel.onStart(NoOwner)
        compose.setContent {
            QitsTheme {
                val foregrounds by estate.tunnel.foregrounds.collectAsState()
                PanesScreen(
                    panes = estate.panes,
                    foregrounds = foregrounds,
                    updateWaiting = false,
                    agentImages = estate.agentImages,
                    pitchOverlay = estate.pitchOverlay,
                    refinerWork = estate.refinerWork,
                    pitchRegistry = registry,
                    requireMicrophonePermission = false,
                ) { openInWeb ->
                    HomeScreen(
                        info = AppInfo("dev", 1, FakeEstate.DOMAIN),
                        tunnel = TunnelController.State.NotEnrolled,
                        foregrounds = 1,
                        update = UpdateState.Idle,
                        enroll = EnrollState.Enrolled("peer", "pixel-8"),
                        defaultDeviceName = "pixel-8",
                        onEnroll = { _, _ -> },
                        session = SessionState.SignedIn,
                        signIn = SignInState.Idle,
                        onSignIn = {},
                        onSignOut = {},
                        onAcceptUpdate = {},
                        onDismissUpdate = {},
                        onAllowInstalls = {},
                        onOpenInWeb = openInWeb,
                    )
                }
            }
        }

        compose.waitUntilAtLeastOneExists(hasText("An empty range answers 500"), WAIT)
        compose.waitUntil(WAIT) { registry.findTarget("work.filter_chips") != null }

        // Track submitted capture -> fetches listing + v2 PNG over authenticated tunnel to FakeEstate.
        estate.pitchOverlay.trackSubmission(
            agentId = agentId,
            imagePathOrId = "/workspace/.qits-images/$imageId",
            targetId = "work.filter_chips",
            screen = "work",
            label = "Work filters",
        )

        compose.waitUntilAtLeastOneExists(hasTestTag("pitch_preview_pill"), WAIT)
        compose.waitUntilAtLeastOneExists(hasText("Rounded chips v2"), WAIT)
        compose.waitUntil(WAIT) { estate.pitchOverlay.state.value.activeBitmapFor("work.filter_chips") != null }
        compose.waitForIdle()

        // Integration dock buttons and preview pill are visible without colliding.
        compose.onNodeWithTag("pitch_capture_fab").assertIsDisplayed()
        compose.onNodeWithTag("refiner_work_fab").assertIsDisplayed()
        compose.onNodeWithTag("pitch_preview_pill").assertIsDisplayed()
        compose.onNodeWithText("Rounded chips v2").assertIsDisplayed()
        assertEquals(1, estate.count("GET /workspaces/agent/$agentId/images/$imageId/pitches/2/image"))

        // Toggle Original -> Pitch v1 -> Dismiss.
        compose.onNodeWithTag("pitch_pill_original").performClick()
        compose.waitUntil(WAIT) { estate.pitchOverlay.state.value.activeBitmapFor("work.filter_chips") == null }
        compose.waitForIdle()

        compose.onNodeWithTag("pitch_pill_version_1").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Compact chips v1"), WAIT)
        compose.waitUntil(WAIT) {
            estate.pitchOverlay.state.value.overlaysByTargetId["work.filter_chips"]?.let {
                it.mode == PitchViewMode.Pitch(1) && it.activeBitmap != null
            } == true
        }
        compose.waitForIdle()
        compose.onNodeWithText("Compact chips v1").assertIsDisplayed()
        assertEquals(1, estate.count("GET /workspaces/agent/$agentId/images/$imageId/pitches/1/image"))

        compose.onNodeWithTag("pitch_pill_dismiss").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("pitch_preview_pill").assertDoesNotExist()
    }

    private fun assertCenterPixelColor(
        tag: String,
        expectRed: Boolean,
        expectGreen: Boolean,
        expectBlue: Boolean,
    ) {
        val image = compose.onNodeWithTag(tag).captureToImage()
        val pixels = image.toPixelMap()
        val color = pixels[pixels.width / 2, pixels.height / 2]
        assertTrue(
            "Unexpected pixel at center of $tag: r=${color.red}, g=${color.green}, b=${color.blue} " +
                "(expected R=$expectRed, G=$expectGreen, B=$expectBlue)",
            (if (expectRed) color.red > 0.85f else color.red < 0.15f) &&
                (if (expectGreen) color.green > 0.85f else color.green < 0.15f) &&
                (if (expectBlue) color.blue > 0.85f else color.blue < 0.15f),
        )
    }

    private fun solidPngBytes(argb: Int): ByteArray {
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(argb) }
        return try {
            ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun solidImageBitmap(argb: Int): ImageBitmap {
        val png = solidPngBytes(argb)
        val decoded = BitmapFactory.decodeByteArray(png, 0, png.size)
        assertNotNull(decoded)
        return decoded.asImageBitmap()
    }

    private object NoOwner : LifecycleOwner {
        override val lifecycle: Lifecycle get() = error("unused")
    }

    private companion object {
        const val WAIT = 5_000L
    }
}
