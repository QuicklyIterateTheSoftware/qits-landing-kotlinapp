package eu.wohlben.qits.landing.pitch

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import eu.wohlben.qits.landing.api.ApiResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PitchOverlayControllerTest {

    private class FakeImageBitmap(
        val tag: String,
        override val width: Int = 64,
        override val height: Int = 32,
    ) : ImageBitmap {
        override val config: ImageBitmapConfig get() = ImageBitmapConfig.Argb8888
        override val colorSpace: ColorSpace get() = ColorSpaces.Srgb
        override val hasAlpha: Boolean get() = true
        override fun readPixels(
            buffer: IntArray,
            startX: Int,
            startY: Int,
            width: Int,
            height: Int,
            bufferOffset: Int,
            stride: Int,
        ) = Unit
        override fun prepareToDraw() = Unit
    }

    private class FakePitchFetcher : AgentPitchFetcher {
        val listings = HashMap<String, ApiResult<List<AgentImageRecord>>>()
        val pitchResponses = HashMap<Triple<String, String, Int>, ApiResult<ByteArray>>()
        var listCalls = 0
        val fetchCalls = mutableListOf<Triple<String, String, Int>>()

        override suspend fun listImages(agentId: String): ApiResult<List<AgentImageRecord>> {
            listCalls += 1
            return listings[agentId] ?: ApiResult.Ok(emptyList())
        }

        override suspend fun fetchPitchImage(agentId: String, imageId: String, version: Int): ApiResult<ByteArray> {
            val key = Triple(agentId, imageId, version)
            fetchCalls += key
            return pitchResponses[key] ?: ApiResult.Refused(404, "No such pitch")
        }
    }

    private fun fakePng(label: String): ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + label.encodeToByteArray()

    private fun decoderFor(vararg entries: Pair<ByteArray, ImageBitmap?>): PitchBitmapDecoder =
        PitchBitmapDecoder { bytes ->
            entries.firstOrNull { (raw, _) -> raw.contentEquals(bytes) }?.second
        }

    @Test
    fun `maps submitted capture to targetId, fetches latest pitch PNG, and toggles Original and versions with caching`() = runTest {
        val fetcher = FakePitchFetcher()
        val pngV1 = fakePng("v1")
        val pngV2 = fakePng("v2")
        val bmpV1 = FakeImageBitmap("v1")
        val bmpV2 = FakeImageBitmap("v2")
        fetcher.listings["agent-1"] = ApiResult.Ok(
            listOf(
                AgentImageRecord(
                    id = "img-1.png",
                    path = "/var/tmp/qits-agent-images/agent-1/img-1.png",
                    pitches = listOf(
                        AgentImagePitch(version = 1, note = "Tighter padding", createdAt = "2027-01-01T00:01:00Z"),
                        AgentImagePitch(version = 2, note = "Higher contrast", createdAt = "2027-01-01T00:02:00Z"),
                    ),
                    latestPitchVersion = 2,
                    latestPitchAt = "2027-01-01T00:02:00Z",
                ),
            ),
        )
        fetcher.pitchResponses[Triple("agent-1", "img-1.png", 1)] = ApiResult.Ok(pngV1)
        fetcher.pitchResponses[Triple("agent-1", "img-1.png", 2)] = ApiResult.Ok(pngV2)

        val controller = PitchOverlayController(
            fetcher = fetcher,
            scope = backgroundScope,
            bitmapDecoder = decoderFor(pngV1 to bmpV1, pngV2 to bmpV2),
            pollIntervalMs = 0L,
        )

        controller.trackSubmission(
            agentId = "agent-1",
            imagePathOrId = "/var/tmp/qits-agent-images/agent-1/img-1.png",
            targetId = "work.filter_chips",
            screen = "work",
            label = "Work filters",
        )
        runCurrent()

        val initial = controller.state.value
        val overlay = initial.overlaysByTargetId["work.filter_chips"]
        assertNotNull(overlay)
        assertEquals(PitchViewMode.Pitch(2), overlay!!.mode)
        assertEquals("Work filters", overlay.label)
        assertEquals("Higher contrast", overlay.selectedPitch?.note)
        assertSame(bmpV2, initial.activeBitmapFor("work.filter_chips"))
        assertEquals(listOf(Triple("agent-1", "img-1.png", 2)), fetcher.fetchCalls)

        // Toggle to Original: activeBitmap becomes null, but overlay remains visible in the pill.
        controller.showOriginal("work.filter_chips")
        assertNull(controller.state.value.activeBitmapFor("work.filter_chips"))
        assertEquals(PitchViewMode.Original, controller.state.value.overlaysByTargetId["work.filter_chips"]?.mode)
        assertTrue(controller.state.value.overlaysByTargetId["work.filter_chips"]!!.isOverlayVisible)

        // Select Pitch v1: fetches v1 PNG once and displays it.
        controller.selectPitchVersion("work.filter_chips", 1)
        runCurrent()
        assertSame(bmpV1, controller.state.value.activeBitmapFor("work.filter_chips"))
        assertEquals("Tighter padding", controller.state.value.overlaysByTargetId["work.filter_chips"]?.selectedPitch?.note)
        assertEquals(2, fetcher.fetchCalls.size)

        // Switch back to v2: uses cached bitmap without making another HTTP call.
        controller.selectPitchVersion("work.filter_chips", 2)
        runCurrent()
        assertSame(bmpV2, controller.state.value.activeBitmapFor("work.filter_chips"))
        assertEquals(2, fetcher.fetchCalls.size)
    }

    @Test
    fun `preserves Original mode on unchanged poll and auto-activates when newer pitch version arrives`() = runTest {
        val fetcher = FakePitchFetcher()
        val pngV1 = fakePng("v1")
        val pngV2 = fakePng("v2")
        val bmpV1 = FakeImageBitmap("v1")
        val bmpV2 = FakeImageBitmap("v2")

        fetcher.listings["agent-1"] = ApiResult.Ok(
            listOf(
                AgentImageRecord(
                    id = "img-1.png",
                    pitches = listOf(AgentImagePitch(version = 1, note = "First try")),
                    latestPitchVersion = 1,
                ),
            ),
        )
        fetcher.pitchResponses[Triple("agent-1", "img-1.png", 1)] = ApiResult.Ok(pngV1)
        fetcher.pitchResponses[Triple("agent-1", "img-1.png", 2)] = ApiResult.Ok(pngV2)

        val controller = PitchOverlayController(
            fetcher = fetcher,
            scope = backgroundScope,
            bitmapDecoder = decoderFor(pngV1 to bmpV1, pngV2 to bmpV2),
            pollIntervalMs = 0L,
        )

        controller.trackSubmission("agent-1", "img-1.png", "voice.live_bar")
        runCurrent()
        assertSame(bmpV1, controller.state.value.activeBitmapFor("voice.live_bar"))

        // User toggles to Original and dismisses v1.
        controller.showOriginal("voice.live_bar")
        controller.dismiss("voice.live_bar")
        assertNull(controller.state.value.activeBitmapFor("voice.live_bar"))
        assertTrue(controller.state.value.activeOverlays.isEmpty())

        // Polling again with the same latestVersion == 1 keeps it dismissed.
        controller.refreshNow()
        assertTrue(controller.state.value.activeOverlays.isEmpty())
        assertNull(controller.state.value.activeBitmapFor("voice.live_bar"))

        // Agent publishes v2 -> overlay automatically un-dismisses and activates v2.
        fetcher.listings["agent-1"] = ApiResult.Ok(
            listOf(
                AgentImageRecord(
                    id = "img-1.png",
                    pitches = listOf(
                        AgentImagePitch(version = 1, note = "First try"),
                        AgentImagePitch(version = 2, note = "Fixed alignment"),
                    ),
                    latestPitchVersion = 2,
                ),
            ),
        )
        controller.refreshNow()

        val afterV2 = controller.state.value.overlaysByTargetId["voice.live_bar"]!!
        assertFalse(afterV2.dismissed)
        assertEquals(PitchViewMode.Pitch(2), afterV2.mode)
        assertSame(bmpV2, controller.state.value.activeBitmapFor("voice.live_bar"))
    }

    @Test
    fun `falls back to targetId annotation in pitch note and selects newest capture per targetId`() = runTest {
        val fetcher = FakePitchFetcher()
        val pngOld = fakePng("old")
        val pngNew = fakePng("new")
        val pngAnnotated = fakePng("annotated")
        val bmpOld = FakeImageBitmap("old")
        val bmpNew = FakeImageBitmap("new")
        val bmpAnnotated = FakeImageBitmap("annotated")

        fetcher.listings["agent-1"] = ApiResult.Ok(
            listOf(
                AgentImageRecord(
                    id = "old.png",
                    pitches = listOf(AgentImagePitch(version = 1, note = "Old capture")),
                ),
                AgentImageRecord(
                    id = "new.png",
                    pitches = listOf(AgentImagePitch(version = 1, note = "New capture")),
                ),
                AgentImageRecord(
                    id = "untracked.png",
                    pitches = listOf(AgentImagePitch(version = 1, note = "[targetId: nav.bottom_bar] Larger icons")),
                ),
            ),
        )
        fetcher.pitchResponses[Triple("agent-1", "old.png", 1)] = ApiResult.Ok(pngOld)
        fetcher.pitchResponses[Triple("agent-1", "new.png", 1)] = ApiResult.Ok(pngNew)
        fetcher.pitchResponses[Triple("agent-1", "untracked.png", 1)] = ApiResult.Ok(pngAnnotated)

        val controller = PitchOverlayController(
            fetcher = fetcher,
            scope = backgroundScope,
            bitmapDecoder = decoderFor(pngOld to bmpOld, pngNew to bmpNew, pngAnnotated to bmpAnnotated),
            pollIntervalMs = 0L,
        )

        // Submit two captures for the same targetId; the second submission must win.
        controller.trackSubmission("agent-1", "old.png", "work.item_header")
        controller.trackSubmission("agent-1", "new.png", "work.item_header")
        runCurrent()

        assertEquals("new.png", controller.state.value.overlaysByTargetId["work.item_header"]?.imageId)
        assertSame(bmpNew, controller.state.value.activeBitmapFor("work.item_header"))

        // Untracked image with note targetId annotation also mapped cleanly.
        assertSame(bmpAnnotated, controller.state.value.activeBitmapFor("nav.bottom_bar"))

        // Dismissing focused target shifts focus to the remaining active overlay.
        val focusedBefore = controller.state.value.focusedTargetId
        assertNotNull(focusedBefore)
        controller.dismiss(focusedBefore!!)
        val remaining = controller.state.value.activeOverlays
        assertEquals(1, remaining.size)
        assertEquals(remaining.single().targetId, controller.state.value.focusedTargetId)
    }

    @Test
    fun `handles decode failure, network refusal, and SignedOut gracefully`() = runTest {
        val fetcher = FakePitchFetcher()
        val corruptPng = fakePng("corrupt")
        fetcher.listings["agent-1"] = ApiResult.Ok(
            listOf(
                AgentImageRecord(
                    id = "img-1.png",
                    pitches = listOf(AgentImagePitch(version = 1, note = "Broken PNG")),
                ),
            ),
        )
        fetcher.pitchResponses[Triple("agent-1", "img-1.png", 1)] = ApiResult.Ok(corruptPng)

        val controller = PitchOverlayController(
            fetcher = fetcher,
            scope = backgroundScope,
            bitmapDecoder = decoderFor(corruptPng to null),
            pollIntervalMs = 0L,
        )

        controller.trackSubmission("agent-1", "img-1.png", "agents.header")
        runCurrent()

        val overlay = controller.state.value.overlaysByTargetId["agents.header"]!!
        assertFalse(overlay.loadingBitmap)
        assertNull(overlay.activeBitmap)
        assertEquals("Could not decode pitch PNG.", overlay.error)

        // Listing refusal sets lastError without dropping the existing overlay.
        fetcher.listings["agent-1"] = ApiResult.Refused(503, "Workspace unreachable")
        controller.refreshNow()
        assertEquals("Workspace unreachable", controller.state.value.lastError)
        assertNotNull(controller.state.value.overlaysByTargetId["agents.header"])

        // SignedOut clears everything cleanly.
        fetcher.listings["agent-1"] = ApiResult.SignedOut
        controller.refreshNow()
        assertTrue(controller.state.value.overlaysByTargetId.isEmpty())
        assertNull(controller.state.value.focusedTargetId)
    }

    @Test
    fun `polls periodically while active and stops when paused or cleared`() {
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        scope.runTest {
            val fetcher = FakePitchFetcher()
            val pngV1 = fakePng("v1")
            val bmpV1 = FakeImageBitmap("v1")
            fetcher.listings["agent-1"] = ApiResult.Ok(emptyList())
            fetcher.pitchResponses[Triple("agent-1", "img-1.png", 1)] = ApiResult.Ok(pngV1)

            val controller = PitchOverlayController(
                fetcher = fetcher,
                scope = backgroundScope,
                bitmapDecoder = decoderFor(pngV1 to bmpV1),
                pollIntervalMs = 2_000L,
            )

            controller.setPollingActive(true)
            controller.trackSubmission("agent-1", "img-1.png", "work.filter_chips")
            runCurrent()
            assertEquals(1, fetcher.listCalls)
            assertNull(controller.state.value.activeBitmapFor("work.filter_chips"))

            // Agent pitches before the next poll interval.
            fetcher.listings["agent-1"] = ApiResult.Ok(
                listOf(
                    AgentImageRecord(
                        id = "img-1.png",
                        pitches = listOf(AgentImagePitch(version = 1, note = "Updated")),
                    ),
                ),
            )
            advanceTimeBy(2_000L)
            runCurrent()
            assertEquals(2, fetcher.listCalls)
            assertSame(bmpV1, controller.state.value.activeBitmapFor("work.filter_chips"))

            // Pausing polling stops further background polls.
            controller.setPollingActive(false)
            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(2, fetcher.listCalls)
        }
    }

    @Test
    fun `PitchOverlayStore syncs active bitmaps and honors forceSuppress`() {
        val bmp = FakeImageBitmap("v1")
        val state = PitchOverlayState(
            overlaysByTargetId = mapOf(
                "work.filter_chips" to TargetPitchOverlay(
                    targetId = "work.filter_chips",
                    agentId = "agent-1",
                    imageId = "img-1.png",
                    pitches = listOf(AgentImagePitch(version = 1)),
                    mode = PitchViewMode.Pitch(1),
                    bitmapsByVersion = mapOf(1 to bmp),
                    lastSeenVersion = 1,
                ),
            ),
            focusedTargetId = "work.filter_chips",
        )
        val store = PitchOverlayStore()
        store.syncFrom(state, forceSuppress = false)
        assertSame(bmp, store.activeBitmap("work.filter_chips"))

        store.syncFrom(state, forceSuppress = true)
        assertNull(store.activeBitmap("work.filter_chips"))

        store.syncFrom(state, forceSuppress = false)
        assertSame(bmp, store.activeBitmap("work.filter_chips"))

        val dismissed = state.copy(
            overlaysByTargetId = mapOf(
                "work.filter_chips" to state.overlaysByTargetId["work.filter_chips"]!!.copy(dismissed = true),
            ),
        )
        store.syncFrom(dismissed)
        assertNull(store.activeBitmap("work.filter_chips"))
    }

    @Test
    fun `PitchOverlayStore notifies snapshot observers on bitmap and suppression mutations`() {
        val store = PitchOverlayStore()
        val bmpV1 = FakeImageBitmap("v1")
        val bmpV2 = FakeImageBitmap("v2")
        val observedReads = HashSet<Any>()
        val appliedWrites = HashSet<Any>()

        val readSnapshot = Snapshot.takeSnapshot(readObserver = { observedReads += it })
        try {
            readSnapshot.enter {
                assertNull(store.activeBitmap("demo.banner"))
            }
        } finally {
            readSnapshot.dispose()
        }
        assertTrue(observedReads.isNotEmpty())

        val handle = Snapshot.registerApplyObserver { changed, _ -> appliedWrites.addAll(changed) }
        try {
            Snapshot.withMutableSnapshot {
                store.setBitmap("demo.banner", bmpV1)
            }
            assertTrue(appliedWrites.any { it in observedReads })
            assertSame(bmpV1, store.activeBitmap("demo.banner"))

            // Swapping to a new bitmap notifies snapshot observers again.
            appliedWrites.clear()
            Snapshot.withMutableSnapshot {
                store.setBitmap("demo.banner", bmpV2)
            }
            assertTrue(appliedWrites.any { it in observedReads })
            assertSame(bmpV2, store.activeBitmap("demo.banner"))

            // Toggling suppressed notifies snapshot observers and hides activeBitmap.
            appliedWrites.clear()
            Snapshot.withMutableSnapshot {
                store.suppressed = true
            }
            assertTrue(appliedWrites.any { it in observedReads })
            assertNull(store.activeBitmap("demo.banner"))

            // Clearing resets both bitmaps and suppressed.
            Snapshot.withMutableSnapshot {
                store.clear()
            }
            assertFalse(store.suppressed)
            assertNull(store.activeBitmap("demo.banner"))
        } finally {
            handle.dispose()
        }
    }

    @Test
    fun `activeOverlayFor prefers visible focused target, then visible target, then fallback`() {
        val o1 = TargetPitchOverlay(
            targetId = "work.filter_chips",
            agentId = "a1",
            imageId = "1.png",
            pitches = listOf(AgentImagePitch(version = 1)),
            mode = PitchViewMode.Pitch(1),
        )
        val o2 = TargetPitchOverlay(
            targetId = "agents.header",
            agentId = "a1",
            imageId = "2.png",
            pitches = listOf(AgentImagePitch(version = 1)),
            mode = PitchViewMode.Pitch(1),
        )
        val state = PitchOverlayState(
            overlaysByTargetId = linkedMapOf(o1.targetId to o1, o2.targetId to o2),
            focusedTargetId = o1.targetId,
        )

        // Focused target is visible -> returns o1.
        assertEquals("work.filter_chips", state.activeOverlayFor(setOf("work.filter_chips", "agents.header"))?.targetId)
        // Focused target not visible, o2 is visible -> returns o2.
        assertEquals("agents.header", state.activeOverlayFor(setOf("agents.header"))?.targetId)
        // Neither visible (e.g. scrolled out of LazyColumn) -> falls back to focused o1.
        assertEquals("work.filter_chips", state.activeOverlayFor(emptySet())?.targetId)
    }

    @Test
    fun `extractTargetIdFromPitchNote parses valid annotations and ignores plain notes`() {
        assertEquals("work.filter_chips", extractTargetIdFromPitchNote("targetId: work.filter_chips"))
        assertEquals("nav.bottom_bar", extractTargetIdFromPitchNote("Updated [targetId: nav.bottom_bar] spacing"))
        assertNull(extractTargetIdFromPitchNote("Make chips tighter"))
        assertNull(extractTargetIdFromPitchNote(null))
    }
}
