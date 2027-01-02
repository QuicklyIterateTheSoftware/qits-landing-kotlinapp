package eu.wohlben.qits.landing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import eu.wohlben.qits.integrations.android.pitch.LocalPitchScreen
import eu.wohlben.qits.integrations.android.pitch.LocalPitchTargetRegistry
import eu.wohlben.qits.integrations.android.pitch.PitchTargetRegistry
import eu.wohlben.qits.integrations.android.pitch.PitchWindowCapturer
import eu.wohlben.qits.integrations.android.pitch.PixelCopyWindowCapturer
import eu.wohlben.qits.integrations.android.pitch.PixelRect
import eu.wohlben.qits.integrations.android.pitch.calculateCropRect
import eu.wohlben.qits.integrations.android.pitch.qitsPitchTarget
import eu.wohlben.qits.integrations.android.update.UpdateState
import eu.wohlben.qits.landing.auth.SessionState
import eu.wohlben.qits.landing.auth.SignInState
import eu.wohlben.qits.landing.enroll.EnrollState
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.ui.HomeScreen
import eu.wohlben.qits.landing.ui.PanesScreen
import eu.wohlben.qits.landing.ui.QitsTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Instrumented Compose tests for native UI element capture and agent image submission (qits-6183).
 */
@OptIn(ExperimentalTestApi::class)
class PitchCaptureOnDeviceTest {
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
    fun modifierQitsPitchTargetRegistersBoundsTracksDisposalAndHitTestsDeepestTarget() {
        val registry = PitchTargetRegistry()
        val showChild = mutableStateOf(true)

        compose.setContent {
            QitsTheme {
                CompositionLocalProvider(
                    LocalPitchTargetRegistry provides registry,
                    LocalPitchScreen provides "demo_screen",
                ) {
                    Box(
                        modifier = Modifier
                            .size(220.dp)
                            .qitsPitchTarget("demo.outer", label = "Outer container"),
                    ) {
                        if (showChild.value) {
                            Box(
                                modifier = Modifier
                                    .size(80.dp)
                                    .qitsPitchTarget("demo.inner", label = "Inner child"),
                            )
                        }
                    }
                }
            }
        }

        compose.waitUntil(WAIT) {
            registry.findTarget("demo.outer") != null && registry.findTarget("demo.inner") != null
        }

        val outer = registry.findTarget("demo.outer")!!
        val inner = registry.findTarget("demo.inner")!!
        assertEquals("demo_screen", outer.screen)
        assertTrue(outer.boundsInWindow.width > inner.boundsInWindow.width)
        assertTrue(outer.boundsInWindow.height > inner.boundsInWindow.height)

        // Deepest/smallest target wins at the inner target's center.
        val innerCenter = Offset(
            x = (inner.boundsInWindow.left + inner.boundsInWindow.right) / 2f,
            y = (inner.boundsInWindow.top + inner.boundsInWindow.bottom) / 2f,
        )
        assertEquals("demo.inner", registry.hitTest(innerCenter)?.targetId)

        // Outer target wins outside inner bounds.
        val outerOnly = Offset(
            x = outer.boundsInWindow.right - 10f,
            y = outer.boundsInWindow.bottom - 10f,
        )
        assertEquals("demo.outer", registry.hitTest(outerOnly)?.targetId)

        // Disposing the child removes it cleanly without disturbing the outer target.
        compose.runOnIdle { showChild.value = false }
        compose.waitUntil(WAIT) { registry.findTarget("demo.inner") == null }
        assertNotNull(registry.findTarget("demo.outer"))
        assertNull(registry.findTarget("demo.inner"))
    }

    @Test
    fun floatingCaptureEntersPickModeCropsTargetAndSubmitsPngWithMetadataAndNote() {
        val registry = PitchTargetRegistry()
        val capturedRects = mutableListOf<PixelRect>()
        val fakePng = validTestPngBytes()
        val fakeCapturer = PitchWindowCapturer { _, cropRect ->
            capturedRects += cropRect
            Result.success(fakePng)
        }

        estate.tunnel.onStart(NoOwner)
        compose.setContent {
            QitsTheme(darkTheme = true) {
                val foregrounds by estate.tunnel.foregrounds.collectAsState()
                PanesScreen(
                    panes = estate.panes,
                    foregrounds = foregrounds,
                    updateWaiting = false,
                    agentImages = estate.agentImages,
                    pitchRegistry = registry,
                    windowCapturer = fakeCapturer,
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

        // Tap floating capture control to enter pick mode.
        compose.onNodeWithTag("pitch_capture_fab").assertIsDisplayed().performClick()
        compose.onNodeWithTag("pitch_pick_overlay").assertIsDisplayed()

        // Tap the center of work.filter_chips in the pick overlay to highlight it.
        val chipsTarget = registry.findTarget("work.filter_chips")!!
        val overlayOrigin = compose.onNodeWithTag("pitch_pick_overlay").fetchSemanticsNode().positionInWindow
        val tapX = (chipsTarget.boundsInWindow.left + chipsTarget.boundsInWindow.right) / 2f - overlayOrigin.x
        val tapY = (chipsTarget.boundsInWindow.top + chipsTarget.boundsInWindow.bottom) / 2f - overlayOrigin.y
        compose.onNodeWithTag("pitch_pick_overlay").performTouchInput {
            click(Offset(tapX, tapY))
        }

        compose.waitUntilAtLeastOneExists(hasTestTag("pitch_pick_selected_label"), WAIT)
        compose.onNodeWithTag("pitch_pick_selected_label").assertIsDisplayed()
        compose.onNodeWithTag("pitch_pick_confirm").assertIsDisplayed().performClick()

        // Submission dialog opens with cropped preview, metadata, agent picker, and note field.
        compose.waitUntilAtLeastOneExists(hasTestTag("pitch_submission_dialog"), WAIT)
        assertEquals(1, capturedRects.size)
        val decor = compose.activity.window.decorView
        val expectedCrop = calculateCropRect(chipsTarget.boundsInWindow, decor.width, decor.height)
        assertEquals(expectedCrop, capturedRects.single())

        compose.onNodeWithTag("pitch_submission_metadata").assertIsDisplayed()
        compose.onNodeWithText("work.filter_chips", substring = true).assertIsDisplayed()
        compose.onNodeWithText("dark", substring = true).assertIsDisplayed()

        // Wait for active agents to populate and select the second running agent.
        compose.waitUntilAtLeastOneExists(hasTestTag("pitch_agent_picker"), WAIT)
        compose.onNodeWithTag("pitch_agent_picker").performClick()
        compose.waitUntilAtLeastOneExists(hasText("other-9"), WAIT)
        compose.onNodeWithText("other-9").performClick()

        // Enter a user note and send.
        compose.onNodeWithTag("pitch_note_input").performTextInput("Tighten chip spacing")
        compose.onNodeWithTag("pitch_send_button").performClick()

        // Wait for upload + prompt calls to hit FakeEstate and confirmation toast to show.
        compose.waitUntil(WAIT) {
            estate.uploadedImages.isNotEmpty() &&
                estate.count("POST /workspaces/api/agents/00000000-0000-4000-8000-0000000000a2/prompt") == 1
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("pitch_submission_toast"), WAIT)

        val (uploadedAgent, uploadedBytes) = estate.uploadedImages.single()
        assertEquals("00000000-0000-4000-8000-0000000000a2", uploadedAgent)
        assertArrayEquals(fakePng, uploadedBytes)

        val promptBody = estate.calls
            .single { it.method == "POST" && it.path == "/workspaces/api/agents/00000000-0000-4000-8000-0000000000a2/prompt" }
            .body
        assertTrue(promptBody.contains("Tighten chip spacing"))
        assertTrue(promptBody.contains("/workspace/.qits-images/0193a1b2-capture.png"))
        assertTrue(promptBody.contains("targetId: work.filter_chips"))
        assertTrue(promptBody.contains("screen: work"))
        assertTrue(promptBody.contains("theme: dark"))
    }

    @Test
    fun pixelCopyCapturerCapturesCroppedPngFromLiveWindow() {
        val registry = PitchTargetRegistry()
        compose.setContent {
            QitsTheme {
                CompositionLocalProvider(
                    LocalPitchTargetRegistry provides registry,
                    LocalPitchScreen provides "capture_test",
                ) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier
                                .size(width = 120.dp, height = 80.dp)
                                .background(Color(0xFF2563EB))
                                .qitsPitchTarget("capture.sample_box"),
                        )
                    }
                }
            }
        }

        compose.waitUntil(WAIT) { registry.findTarget("capture.sample_box") != null }
        compose.waitForIdle()

        val target = registry.findTarget("capture.sample_box")!!
        val decor = compose.activity.window.decorView
        val crop = calculateCropRect(target.boundsInWindow, decor.width, decor.height)
        assertNotNull(crop)

        val result = runBlocking {
            PixelCopyWindowCapturer.capture(compose.activity.window, crop!!)
        }
        assertTrue("Expected PixelCopy success, got: ${result.exceptionOrNull()}", result.isSuccess)
        val png = result.getOrThrow()
        assertTrue(png.size > 8)
        // Standard PNG signature: 89 50 4E 47 0D 0A 1A 0A.
        assertEquals(0x89.toByte(), png[0])
        assertEquals(0x50.toByte(), png[1])
        assertEquals(0x4E.toByte(), png[2])
        assertEquals(0x47.toByte(), png[3])

        val decoded = BitmapFactory.decodeByteArray(png, 0, png.size)
        assertNotNull(decoded)
        assertEquals(crop!!.width, decoded.width)
        assertEquals(crop.height, decoded.height)
        decoded.recycle()
    }

    private fun validTestPngBytes(): ByteArray {
        val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } finally {
            bmp.recycle()
        }
    }

    private object NoOwner : LifecycleOwner {
        override val lifecycle: Lifecycle get() = error("unused")
    }

    private companion object {
        const val WAIT = 5_000L
    }
}
