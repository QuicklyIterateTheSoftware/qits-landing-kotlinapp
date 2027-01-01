package eu.wohlben.qits.landing.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class OlderReleasesControllerTest {
    private fun summary(version: String, releaseRequestQualifiedId: String? = null) =
        ReleaseVersionSummary(version, "2027-01-01T00:00:00Z", releaseRequestQualifiedId)

    private fun entry(
        version: String,
        md: String = "- Notes for $version",
        releaseRequestQualifiedId: String? = null,
    ) = VersionReleaseNotes(version, "2027-01-01T00:00:00Z", md, releaseRequestQualifiedId)

    @Test
    fun `sorts listed versions newest-first by numeric CalVer and reuses pre-seeded delta notes`() = runTest {
        val fetched = mutableListOf<String>()
        val controller = OlderReleasesController(
            scope = this,
            listVersions = {
                ReleaseVersionsResult.Loaded(
                    listOf(
                        summary("2026.919.80759"),
                        summary("2027.101.1532"),
                        summary("2027.101.905"),
                        summary("2026.1102.235059"),
                        summary("dev"),
                    ),
                )
            },
            loadVersion = { version, _ ->
                fetched += version
                SingleVersionNotesResult.Loaded(entry(version))
            },
            initialEntries = listOf(entry("2027.101.1532", "## Pre-seeded")),
        )

        controller.start()
        advanceUntilIdle()

        val loaded = assertInstanceOf(OlderVersionsState.Loaded::class.java, controller.state.value.versions)
        assertEquals(
            listOf("2027.101.1532", "2027.101.905", "2026.1102.235059", "2026.919.80759", "dev"),
            loaded.versions.map { it.version },
        )
        assertEquals(
            VersionNotesState.Loaded(entry("2027.101.1532", "## Pre-seeded")),
            controller.state.value.notesByVersion["2027.101.1532"],
        )
        // Before any visible range callback, nothing else has been fetched.
        assertEquals(emptyList<String>(), fetched)
        assertEquals(VersionNotesState.Idle, controller.state.value.notesByVersion["2027.101.905"])

        // Viewing index 0 triggers prefetch for index 1 only, skipping pre-seeded index 0.
        controller.onVisibleRangeChanged(0, 0)
        advanceUntilIdle()

        assertEquals(listOf("2027.101.905"), fetched)
        assertInstanceOf(VersionNotesState.Loaded::class.java, controller.state.value.notesByVersion["2027.101.905"])
        assertEquals(VersionNotesState.Idle, controller.state.value.notesByVersion["2026.1102.235059"])
        assertEquals(VersionNotesState.Idle, controller.state.value.notesByVersion["2026.919.80759"])
    }

    @Test
    fun `lazily fetches visible plus prefetch window, deduplicates scrolls, and bounds concurrency`() = runTest {
        val versions = (1..8).map { summary("2027.101.${100 * it}") } // sorted newest-first: 800..100
        val gates = versions.associate { it.version to CompletableDeferred<SingleVersionNotesResult>() }
        val fetchCounts = mutableMapOf<String, Int>()
        val active = AtomicInteger(0)
        val peakActive = AtomicInteger(0)

        val controller = OlderReleasesController(
            scope = this,
            listVersions = { ReleaseVersionsResult.Loaded(versions) },
            loadVersion = { version, _ ->
                fetchCounts[version] = (fetchCounts[version] ?: 0) + 1
                val now = active.incrementAndGet()
                peakActive.accumulateAndGet(now, ::maxOf)
                try {
                    gates.getValue(version).await()
                } finally {
                    active.decrementAndGet()
                }
            },
            maxConcurrency = 2,
        )

        controller.start()
        advanceUntilIdle()

        // Visible 0..2 -> schedules indices 0..3 (800, 700, 600, 500); 400..100 remain Idle.
        controller.onVisibleRangeChanged(0, 2)
        // Repeated scroll notification for same range must not duplicate fetches.
        controller.onVisibleRangeChanged(0, 2)
        controller.onVisibleRangeChanged(0, 1)
        testScheduler.runCurrent()

        assertEquals(2, peakActive.get())
        assertEquals(VersionNotesState.Loading, controller.state.value.notesByVersion["2027.101.800"])
        assertEquals(VersionNotesState.Loading, controller.state.value.notesByVersion["2027.101.500"])
        assertEquals(VersionNotesState.Idle, controller.state.value.notesByVersion["2027.101.400"])
        assertEquals(VersionNotesState.Idle, controller.state.value.notesByVersion["2027.101.100"])

        for (v in listOf("2027.101.800", "2027.101.700", "2027.101.600", "2027.101.500")) {
            gates.getValue(v).complete(SingleVersionNotesResult.Loaded(entry(v)))
        }
        advanceUntilIdle()

        assertEquals(2, peakActive.get())
        assertEquals(
            mapOf(
                "2027.101.800" to 1,
                "2027.101.700" to 1,
                "2027.101.600" to 1,
                "2027.101.500" to 1,
            ),
            fetchCounts,
        )
        assertEquals(VersionNotesState.Idle, controller.state.value.notesByVersion["2027.101.400"])

        // Scroll further down to 5..6 -> fetches 300, 200, 100 (prefetch +1).
        controller.onVisibleRangeChanged(5, 6)
        for (v in listOf("2027.101.300", "2027.101.200", "2027.101.100")) {
            gates.getValue(v).complete(SingleVersionNotesResult.Loaded(entry(v)))
        }
        advanceUntilIdle()

        assertEquals(1, fetchCounts["2027.101.100"])
        assertInstanceOf(VersionNotesState.Loaded::class.java, controller.state.value.notesByVersion["2027.101.100"])
        assertEquals(2, peakActive.get())
    }

    @Test
    fun `never auto-retries failed version on scroll and supports explicit retryVersions and retryVersion`() = runTest {
        var listAttempts = 0
        var versionAttempts = 0

        val controller = OlderReleasesController(
            scope = this,
            listVersions = {
                listAttempts++
                if (listAttempts == 1) {
                    ReleaseVersionsResult.Failed("HTTP 503")
                } else {
                    ReleaseVersionsResult.Loaded(listOf(summary("2027.101.1532"), summary("2027.101.905")))
                }
            },
            loadVersion = { version, _ ->
                if (version == "2027.101.1532") {
                    versionAttempts++
                    if (versionAttempts == 1) {
                        SingleVersionNotesResult.Failed("timeout")
                    } else {
                        SingleVersionNotesResult.Loaded(entry(version, "- Recovered"))
                    }
                } else {
                    SingleVersionNotesResult.Empty
                }
            },
        )

        controller.start()
        advanceUntilIdle()
        assertEquals(OlderVersionsState.Failed("HTTP 503"), controller.state.value.versions)

        controller.retryVersions()
        advanceUntilIdle()
        assertInstanceOf(OlderVersionsState.Loaded::class.java, controller.state.value.versions)

        controller.onVisibleRangeChanged(0, 0)
        advanceUntilIdle()
        assertEquals(VersionNotesState.Failed("timeout"), controller.state.value.notesByVersion["2027.101.1532"])
        assertEquals(VersionNotesState.Empty, controller.state.value.notesByVersion["2027.101.905"])
        assertEquals(1, versionAttempts)

        // Scrolling again over the failed version must NOT auto-retry it.
        controller.onVisibleRangeChanged(0, 1)
        advanceUntilIdle()
        assertEquals(1, versionAttempts)
        assertEquals(VersionNotesState.Failed("timeout"), controller.state.value.notesByVersion["2027.101.1532"])

        // Explicit retryVersion recovers cleanly.
        controller.retryVersion("2027.101.1532")
        advanceUntilIdle()
        assertEquals(2, versionAttempts)
        assertEquals(
            VersionNotesState.Loaded(entry("2027.101.1532", "- Recovered")),
            controller.state.value.notesByVersion["2027.101.1532"],
        )
    }

    @Test
    fun `maps empty and needs sign in states for both version list and individual versions`() = runTest {
        val emptyController = OlderReleasesController(
            scope = this,
            listVersions = { ReleaseVersionsResult.Empty },
            loadVersion = { _, _ -> SingleVersionNotesResult.Empty },
        )
        emptyController.start()
        advanceUntilIdle()
        assertEquals(OlderVersionsState.Empty, emptyController.state.value.versions)

        val signInListController = OlderReleasesController(
            scope = this,
            listVersions = { ReleaseVersionsResult.NeedsSignIn },
            loadVersion = { _, _ -> SingleVersionNotesResult.Empty },
        )
        signInListController.start()
        advanceUntilIdle()
        assertEquals(OlderVersionsState.NeedsSignIn, signInListController.state.value.versions)

        val signInItemController = OlderReleasesController(
            scope = this,
            listVersions = { ReleaseVersionsResult.Loaded(listOf(summary("2027.101.1532"))) },
            loadVersion = { _, _ -> SingleVersionNotesResult.NeedsSignIn },
        )
        signInItemController.start()
        advanceUntilIdle()
        signInItemController.onVisibleRangeChanged(0, 0)
        advanceUntilIdle()
        assertEquals(VersionNotesState.NeedsSignIn, signInItemController.state.value.notesByVersion["2027.101.1532"])
    }

    @Test
    fun `cancelling controller scope cancels in-flight version fetches cleanly`() = runTest {
        val childScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<SingleVersionNotesResult>()
        var cancelled = false

        val controller = OlderReleasesController(
            scope = childScope,
            listVersions = { ReleaseVersionsResult.Loaded(listOf(summary("2027.101.1532"))) },
            loadVersion = { _, _ ->
                try {
                    gate.await()
                } finally {
                    cancelled = true
                }
            },
        )

        controller.start()
        advanceUntilIdle()
        controller.onVisibleRangeChanged(0, 0)
        testScheduler.runCurrent()

        childScope.cancel()
        advanceUntilIdle()
        assertTrue(cancelled)
    }

    @Test
    fun `propagates summary releaseRequestQualifiedId onto lazy-loaded and pre-seeded entries`() = runTest {
        val controller = OlderReleasesController(
            scope = this,
            listVersions = {
                ReleaseVersionsResult.Loaded(
                    listOf(
                        summary("2027.101.1532", "qits-rr-42"),
                        summary("2027.101.905", "qits-rr-41"),
                        summary("2026.1231.212113", null),
                    ),
                )
            },
            loadVersion = { version, _ ->
                // Simulate single-version fetch that does not carry metadata of its own.
                SingleVersionNotesResult.Loaded(entry(version))
            },
            initialEntries = listOf(entry("2027.101.1532", "## Pre-seeded", releaseRequestQualifiedId = null)),
        )

        controller.start()
        advanceUntilIdle()

        val preSeeded = assertInstanceOf(
            VersionNotesState.Loaded::class.java,
            controller.state.value.notesByVersion["2027.101.1532"],
        )
        assertEquals("qits-rr-42", preSeeded.entry.releaseRequestQualifiedId)

        controller.onVisibleRangeChanged(0, 2)
        advanceUntilIdle()

        val lazyWithRr = assertInstanceOf(
            VersionNotesState.Loaded::class.java,
            controller.state.value.notesByVersion["2027.101.905"],
        )
        assertEquals("qits-rr-41", lazyWithRr.entry.releaseRequestQualifiedId)

        val lazyWithoutRr = assertInstanceOf(
            VersionNotesState.Loaded::class.java,
            controller.state.value.notesByVersion["2026.1231.212113"],
        )
        assertNull(lazyWithoutRr.entry.releaseRequestQualifiedId)
    }
}
