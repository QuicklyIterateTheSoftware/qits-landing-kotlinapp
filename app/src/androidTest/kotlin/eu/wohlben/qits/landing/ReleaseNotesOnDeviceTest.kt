package eu.wohlben.qits.landing

import androidx.activity.ComponentActivity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import eu.wohlben.qits.integrations.android.update.ApkRelease
import eu.wohlben.qits.integrations.android.update.DownloadProgress
import eu.wohlben.qits.integrations.android.update.SegmentState
import eu.wohlben.qits.integrations.android.update.UpdateState
import eu.wohlben.qits.integrations.android.update.UpdatedInfo
import eu.wohlben.qits.landing.auth.SessionState
import eu.wohlben.qits.landing.auth.SignInState
import eu.wohlben.qits.landing.enroll.EnrollState
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.ui.HomeScreen
import eu.wohlben.qits.landing.ui.QitsTheme
import eu.wohlben.qits.landing.update.APK_NAME
import eu.wohlben.qits.landing.update.ReleaseNotesResult
import eu.wohlben.qits.landing.update.ReleaseVersionSummary
import eu.wohlben.qits.landing.update.ReleaseVersionsResult
import eu.wohlben.qits.landing.update.SingleVersionNotesResult
import eu.wohlben.qits.landing.update.VersionReleaseNotes
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Compose UI checks for the Release notes buttons on [UpdatedCard] and [UpdateOffer], Markdown
 * rendering, and the lazily paginated Older releases view in [ReleaseNotesDialog] (qits-6110, qits-6138).
 */
@OptIn(ExperimentalTestApi::class)
class ReleaseNotesOnDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun release(version: String) = ApkRelease(
        name = APK_NAME,
        version = version,
        versionCode = 2,
        sha256 = "0".repeat(64),
        sizeBytes = 1024,
        url = "https://registry.qits.example.test/artifacts/apk/$APK_NAME/latest",
    )

    private fun showHome(
        info: AppInfo = AppInfo("2026.1231.212113", 1, "example.test"),
        enroll: EnrollState = EnrollState.Enrolled("peer", "pixel-8"),
        session: SessionState = SessionState.SignedIn,
        update: UpdateState = UpdateState.Idle,
        updated: UpdatedInfo? = null,
        onDismissUpdated: () -> Unit = {},
        onAcceptUpdate: () -> Unit = {},
        onLoadReleaseNotes: suspend (String?, String) -> ReleaseNotesResult = { _, _ -> ReleaseNotesResult.Empty },
        onListReleaseVersions: suspend () -> ReleaseVersionsResult = { ReleaseVersionsResult.Empty },
        onLoadVersionReleaseNotes: suspend (String, String?) -> SingleVersionNotesResult = { _, _ ->
            SingleVersionNotesResult.Empty
        },
        onOpenInWeb: ((String) -> Unit)? = null,
    ) {
        compose.setContent {
            QitsTheme {
                HomeScreen(
                    info = info,
                    tunnel = TunnelController.State.Up(1080),
                    foregrounds = 1,
                    update = update,
                    enroll = enroll,
                    defaultDeviceName = "pixel-8",
                    onEnroll = { _, _ -> },
                    session = session,
                    signIn = SignInState.Idle,
                    onSignIn = {},
                    onSignOut = {},
                    onAcceptUpdate = onAcceptUpdate,
                    onDismissUpdate = {},
                    onAllowInstalls = {},
                    updated = updated,
                    onDismissUpdated = onDismissUpdated,
                    onLoadReleaseNotes = onLoadReleaseNotes,
                    onListReleaseVersions = onListReleaseVersions,
                    onLoadVersionReleaseNotes = onLoadVersionReleaseNotes,
                    onOpenInWeb = onOpenInWeb,
                )
            }
        }
    }

    @Test
    fun updatedCardShowsReleaseNotesRightOfOkAndOpensMultiVersionDialogWithoutDismissing() {
        var dismissed = 0
        val requests = mutableListOf<Pair<String?, String>>()
        showHome(
            updated = UpdatedInfo(version = "2027.101.1532", previousVersion = "2026.1231.212113"),
            onDismissUpdated = { dismissed++ },
            onLoadReleaseNotes = { from, to ->
                requests += from to to
                ReleaseNotesResult.Loaded(
                    listOf(
                        VersionReleaseNotes(
                            version = "2027.101.1532",
                            publishedAt = "2027-01-01T00:15:32Z",
                            markdown = "## Features\n\n- Added multi-version release notes",
                        ),
                        VersionReleaseNotes(
                            version = "2027.101.905",
                            publishedAt = "2027-01-01T00:09:05Z",
                            markdown = "## Fixes\n\n- Fixed reconnect loop",
                        ),
                    ),
                )
            },
        )

        val ok = compose.onNodeWithTag("updated_dismiss").performScrollTo().assertIsDisplayed()
        val notes = compose.onNodeWithTag("updated_release_notes").performScrollTo().assertIsDisplayed()
        assertTrue(notes.getUnclippedBoundsInRoot().left >= ok.getUnclippedBoundsInRoot().right)

        notes.performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_content"), WAIT)
        compose.onNodeWithTag("release_notes_subtitle").assertIsDisplayed()
        compose.onNodeWithText("2026.1231.212113 → 2027.101.1532").assertIsDisplayed()
        compose.onNodeWithText("Added multi-version release notes", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Fixed reconnect loop", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("release_notes_older").assertIsDisplayed()

        compose.onNodeWithTag("release_notes_close").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("release_notes_dialog"), WAIT)
        assertEquals(0, dismissed)
        assertEquals(listOf("2026.1231.212113" to "2027.101.1532"), requests)
        compose.onNodeWithTag("updated_dismiss").assertIsDisplayed()
    }

    @Test
    fun updateOfferShowsReleaseNotesAndDoesNotBlockInstall() {
        var accepted = 0
        val requests = mutableListOf<Pair<String?, String>>()
        showHome(
            info = AppInfo("2026.1231.212113", 1, "example.test"),
            update = UpdateState.Available(release("2027.101.1532")),
            onAcceptUpdate = { accepted++ },
            onLoadReleaseNotes = { from, to ->
                requests += from to to
                ReleaseNotesResult.Loaded(
                    listOf(VersionReleaseNotes("2027.101.1532", null, "## Features\n\n- Offer notes")),
                )
            },
        )

        compose.onNodeWithTag("update_offer_release_notes").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_content"), WAIT)
        compose.onNodeWithText("Offer notes", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("release_notes_close").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("release_notes_dialog"), WAIT)

        assertEquals(listOf("2026.1231.212113" to "2027.101.1532"), requests)
        compose.onNodeWithText(compose.activity.getString(R.string.update_accept)).performScrollTo().performClick()
        assertEquals(1, accepted)
    }

    @Test
    fun dialogRendersRichMarkdownWithoutRawLinkSyntax() {
        val richMarkdown = """
            # qits-landing-kotlinapp 2027.101.1532

            ## Tickets

            - [`qits-6129`](https://qits.wohlben.eu/projects/qits/work/detail/qits-6129) — Add **pull-to-refresh**
              - Nested detail with _italic_ and `inline_code`

            1. First ordered step
            2. Second ordered step

            > Quoted highlight

            ```kotlin
            val ready = true
            ```
        """.trimIndent()

        showHome(
            updated = UpdatedInfo(version = "2027.101.1532", previousVersion = "2027.101.905"),
            onLoadReleaseNotes = { _, _ ->
                ReleaseNotesResult.Loaded(
                    listOf(VersionReleaseNotes("2027.101.1532", null, richMarkdown)),
                )
            },
        )

        compose.onNodeWithTag("updated_release_notes").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_content"), WAIT)

        compose.onNodeWithText("qits-6129 — Add pull-to-refresh").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Nested detail with italic and inline_code").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("First ordered step").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Quoted highlight").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("val ready = true").performScrollTo().assertIsDisplayed()
        // Raw Markdown link syntax must never leak onto screen.
        compose.onNodeWithText("https://qits.wohlben.eu", substring = true).assertDoesNotExist()
        compose.onNodeWithText("[`qits-6129`]", substring = true).assertDoesNotExist()
    }

    @Test
    fun olderReleasesButtonSitsBesideCloseAndLazilyFetchesOnScrollReusingDeltaCache() {
        val versions = (1..12).map { i ->
            ReleaseVersionSummary("2027.101.${i * 100}", "2027-01-01T00:00:00Z")
        }
        val fetched = CopyOnWriteArrayList<String>()

        showHome(
            updated = UpdatedInfo(version = "2027.101.1200", previousVersion = "2027.101.1100"),
            onLoadReleaseNotes = { _, _ ->
                ReleaseNotesResult.Loaded(
                    listOf(
                        VersionReleaseNotes(
                            version = "2027.101.1200",
                            publishedAt = "2027-01-01T00:00:00Z",
                            markdown = "## Features\n\n- Preloaded newest entry",
                        ),
                    ),
                )
            },
            onListReleaseVersions = { ReleaseVersionsResult.Loaded(versions) },
            onLoadVersionReleaseNotes = { version, publishedAt ->
                fetched += version
                SingleVersionNotesResult.Loaded(
                    VersionReleaseNotes(
                        version = version,
                        publishedAt = publishedAt,
                        markdown = "- Lazy changelog body for $version",
                    ),
                )
            },
        )

        compose.onNodeWithTag("updated_release_notes").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_content"), WAIT)

        val olderBtn = compose.onNodeWithTag("release_notes_older").assertIsDisplayed()
        val closeBtn = compose.onNodeWithTag("release_notes_close").assertIsDisplayed()
        assertTrue(olderBtn.getUnclippedBoundsInRoot().right <= closeBtn.getUnclippedBoundsInRoot().left + 4.dp)

        olderBtn.performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_older_list"), WAIT)
        compose.onNodeWithText(compose.activity.getString(R.string.release_notes_all_releases)).assertIsDisplayed()
        compose.onNodeWithTag("release_notes_older").assertDoesNotExist()

        // Newest pre-seeded entry renders immediately and is NOT re-fetched.
        compose.waitUntilAtLeastOneExists(hasText("Preloaded newest entry", substring = true), WAIT)
        compose.waitUntilAtLeastOneExists(hasText("Lazy changelog body for 2027.101.1100", substring = true), WAIT)
        assertFalse("Pre-seeded newest version must not be re-fetched", "2027.101.1200" in fetched)
        // Far-down version must NOT be fetched eagerly before scrolling.
        assertFalse("Far-down version must stay unfetched before scrolling", "2027.101.100" in fetched)

        // Scroll to the bottom version and verify it loads on demand.
        compose.onNodeWithTag("release_notes_older_list").performScrollToKey("2027.101.100")
        compose.waitUntilAtLeastOneExists(hasText("Lazy changelog body for 2027.101.100", substring = true), WAIT)
        assertEquals(1, fetched.count { it == "2027.101.100" })
        assertFalse("2027.101.1200" in fetched)
    }

    @Test
    fun olderReleasesHandlesListAndPerVersionLoadingEmptySignInAndRetryStates() {
        val listGate = CompletableDeferred<ReleaseVersionsResult>()
        val itemGate = CompletableDeferred<SingleVersionNotesResult>()
        var listCalls = 0
        var v2Calls = 0

        showHome(
            updated = UpdatedInfo(version = "2027.101.400", previousVersion = null),
            onLoadReleaseNotes = { _, _ -> ReleaseNotesResult.Empty },
            onListReleaseVersions = {
                listCalls++
                when (listCalls) {
                    1 -> listGate.await()
                    2 -> ReleaseVersionsResult.Loaded(
                        listOf(
                            ReleaseVersionSummary("2027.101.400", null),
                            ReleaseVersionSummary("2027.101.300", null),
                            ReleaseVersionSummary("2027.101.200", null),
                            ReleaseVersionSummary("2027.101.100", null),
                        ),
                    )
                    3 -> ReleaseVersionsResult.Empty
                    else -> ReleaseVersionsResult.NeedsSignIn
                }
            },
            onLoadVersionReleaseNotes = { version, _ ->
                when (version) {
                    "2027.101.400" -> {
                        v2Calls++
                        if (v2Calls == 1) itemGate.await() else SingleVersionNotesResult.Loaded(
                            VersionReleaseNotes(version, null, "- Item recovered"),
                        )
                    }
                    "2027.101.300" -> SingleVersionNotesResult.Empty
                    "2027.101.200" -> SingleVersionNotesResult.NeedsSignIn
                    else -> SingleVersionNotesResult.Loaded(VersionReleaseNotes(version, null, "- Loaded"))
                }
            },
        )

        // Open dialog (delta is Empty; Older releases button is still available).
        compose.onNodeWithTag("updated_release_notes").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_empty"), WAIT)
        compose.onNodeWithTag("release_notes_older").assertIsDisplayed().performClick()

        // Version list loading -> failed -> retry -> loaded.
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_loading"), WAIT)
        listGate.complete(ReleaseVersionsResult.Failed("HTTP 503"))
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_error"), WAIT)
        compose.onNodeWithTag("release_notes_retry").performClick()

        // Per-version loading -> failed -> retry -> loaded, alongside empty & sign-in versions.
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_older_list"), WAIT)
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_version_loading_2027.101.400"), WAIT)
        itemGate.complete(SingleVersionNotesResult.Failed("timeout"))
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_version_error_2027.101.400"), WAIT)
        compose.onNodeWithTag("release_notes_version_retry_2027.101.400").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Item recovered", substring = true), WAIT)
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_version_empty_2027.101.300"), WAIT)
        compose.onNodeWithTag("release_notes_older_list").performScrollToKey("2027.101.200")
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_version_needs_sign_in_2027.101.200"), WAIT)

        // Reopen and switch to Older -> Empty list.
        compose.onNodeWithTag("release_notes_close").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("release_notes_dialog"), WAIT)
        compose.onNodeWithTag("updated_release_notes").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_older"), WAIT)
        compose.onNodeWithTag("release_notes_older").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_empty"), WAIT)

        // Reopen and switch to Older -> NeedsSignIn list.
        compose.onNodeWithTag("release_notes_close").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("release_notes_dialog"), WAIT)
        compose.onNodeWithTag("updated_release_notes").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_older"), WAIT)
        compose.onNodeWithTag("release_notes_older").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_needs_sign_in"), WAIT)
    }

    @Test
    fun dialogHandlesLoadingEmptySignInAndRetryableErrorStates() {
        val gate = CompletableDeferred<ReleaseNotesResult>()
        var callCount = 0
        showHome(
            updated = UpdatedInfo(version = "2027.101.1532", previousVersion = null),
            onLoadReleaseNotes = { _, _ ->
                callCount++
                when (callCount) {
                    1 -> gate.await()
                    2 -> ReleaseNotesResult.Empty
                    3 -> ReleaseNotesResult.NeedsSignIn
                    else -> ReleaseNotesResult.Loaded(
                        listOf(VersionReleaseNotes("2027.101.1532", null, "- Recovered after retry")),
                    )
                }
            },
        )

        compose.onNodeWithTag("updated_release_notes").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_loading"), WAIT)
        compose.onNodeWithText("Version 2027.101.1532").assertIsDisplayed()

        // Complete first request with an error, then retry -> Empty.
        gate.complete(ReleaseNotesResult.Failed("HTTP 503"))
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_error"), WAIT)
        compose.onNodeWithTag("release_notes_retry").assertIsDisplayed().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_empty"), WAIT)

        // Close and reopen -> NeedsSignIn.
        compose.onNodeWithTag("release_notes_close").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("release_notes_dialog"), WAIT)
        compose.onNodeWithTag("updated_release_notes").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_needs_sign_in"), WAIT)

        // Close and reopen -> Loaded.
        compose.onNodeWithTag("release_notes_close").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("release_notes_dialog"), WAIT)
        compose.onNodeWithTag("updated_release_notes").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasText("Recovered after retry", substring = true), WAIT)
    }

    @Test
    fun updateOfferRendersSegmentedDownloadProgressSpeedAndRetryingStatus() {
        val mib = 1024L * 1024L
        val progress = DownloadProgress(
            bytesDownloaded = 25 * mib,
            totalBytes = 100 * mib,
            bytesPerSecond = (4.5 * mib).toLong(),
            segmentStates = listOf(
                SegmentState.VERIFIED,
                SegmentState.VERIFIED,
                SegmentState.RETRYING,
                SegmentState.PENDING,
            ),
            activeSegmentIndex = 2,
            retryingSegmentIndex = 2,
            retryAttempt = 2,
            maxRetries = 5,
        )
        showHome(
            update = UpdateState.Downloading(release("2027.101.194241"), progress),
            onLoadReleaseNotes = { _, _ -> ReleaseNotesResult.Empty },
        )

        compose.onNodeWithText("Downloading the update… 25%").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("update_download_progress").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("update_download_transfer").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("25.0 / 100.0 MB · 4.5 MB/s").assertIsDisplayed()
        compose.onNodeWithTag("update_download_segments").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Segments verified: 2 / 4").assertIsDisplayed()
        compose.onNodeWithTag("update_download_retrying").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Retrying segment 3 (attempt 2/5)…").assertIsDisplayed()
    }

    @Test
    fun pastReleasesButtonAlwaysVisibleWhenSignedInAndOpensAllReleasesDirectly() {
        val versions = (1..10).map { i ->
            ReleaseVersionSummary(
                version = "2027.101.${i * 100}",
                publishedAt = "2027-01-01T00:00:00Z",
                releaseRequestQualifiedId = if (i % 2 == 0) "qits-rr-$i" else null,
            )
        }
        var deltaCalls = 0
        val fetched = CopyOnWriteArrayList<String>()

        showHome(
            update = UpdateState.UpToDate("2027.101.1000"),
            updated = null,
            onLoadReleaseNotes = { _, _ ->
                deltaCalls++
                ReleaseNotesResult.Empty
            },
            onListReleaseVersions = { ReleaseVersionsResult.Loaded(versions) },
            onLoadVersionReleaseNotes = { version, publishedAt ->
                fetched += version
                SingleVersionNotesResult.Loaded(
                    VersionReleaseNotes(version, publishedAt, "- Body for $version"),
                )
            },
        )

        compose.onNodeWithTag("updated_release_notes").assertDoesNotExist()
        compose.onNodeWithTag("update_offer_release_notes").assertDoesNotExist()
        compose.onNodeWithTag("home_past_releases").performScrollTo().assertIsDisplayed().performClick()

        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_older_list"), WAIT)
        compose.onNodeWithText(compose.activity.getString(R.string.release_notes_all_releases)).assertIsDisplayed()
        compose.onNodeWithTag("release_notes_older").assertDoesNotExist()
        assertEquals("Opening Past releases must not run a delta fetch", 0, deltaCalls)

        compose.waitUntilAtLeastOneExists(hasText("Body for 2027.101.1000", substring = true), WAIT)
        assertFalse("Far-down version must stay unfetched before scrolling", "2027.101.100" in fetched)

        compose.onNodeWithTag("release_notes_older_list").performScrollToKey("2027.101.100")
        compose.waitUntilAtLeastOneExists(hasText("Body for 2027.101.100", substring = true), WAIT)
        assertEquals(0, deltaCalls)
    }

    @Test
    fun pastReleasesButtonHiddenWhenSignedOut() {
        showHome(session = SessionState.SignedOut())
        compose.onNodeWithTag("home_past_releases").assertDoesNotExist()
    }

    @Test
    fun releaseRequestLinkRendersInDeltaAndAllReleasesAndNavigatesToWeb() {
        val openedUrls = mutableListOf<String>()
        showHome(
            info = AppInfo("2026.1231.212113", 1, "example.test"),
            updated = UpdatedInfo(version = "2027.101.1532", previousVersion = "2026.1231.212113"),
            onLoadReleaseNotes = { _, _ ->
                ReleaseNotesResult.Loaded(
                    listOf(
                        VersionReleaseNotes(
                            version = "2027.101.1532",
                            publishedAt = "2027-01-01T00:15:32Z",
                            markdown = "- Delta item with RR",
                            releaseRequestQualifiedId = "qits-rr-42",
                        ),
                        VersionReleaseNotes(
                            version = "2027.101.905",
                            publishedAt = "2027-01-01T00:09:05Z",
                            markdown = "- Delta item without RR",
                            releaseRequestQualifiedId = null,
                        ),
                    ),
                )
            },
            onListReleaseVersions = {
                ReleaseVersionsResult.Loaded(
                    listOf(
                        ReleaseVersionSummary("2027.101.1532", "2027-01-01T00:15:32Z", "qits-rr-42"),
                        ReleaseVersionSummary("2027.101.905", "2027-01-01T00:09:05Z", "qits-rr-41"),
                        ReleaseVersionSummary("2.0", "2027-01-01T00:00:00Z", null),
                    ),
                )
            },
            onLoadVersionReleaseNotes = { version, publishedAt ->
                SingleVersionNotesResult.Loaded(
                    VersionReleaseNotes(version, publishedAt, "- All releases body for $version"),
                )
            },
            onOpenInWeb = { openedUrls += it },
        )

        // 1. Delta mode: link shown when present, omitted when absent, clicking dismisses & opens in Web.
        compose.onNodeWithTag("updated_release_notes").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_content"), WAIT)
        compose.onNodeWithTag("release_notes_request_link_2027.101.905").assertDoesNotExist()
        val deltaLink = compose.onNodeWithTag("release_notes_request_link_2027.101.1532")
            .assertIsDisplayed()
            .assert(hasClickAction())
        compose.onNodeWithText("Release request qits-rr-42").assertIsDisplayed()
        deltaLink.performClick()

        compose.waitUntilDoesNotExist(hasTestTag("release_notes_dialog"), WAIT)
        assertEquals(listOf("https://qits.example.test/releases/requests/qits-rr-42"), openedUrls)

        // 2. All releases mode (via Past releases): link shown when present, omitted when absent, clicking opens in Web.
        compose.onNodeWithTag("home_past_releases").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_older_list"), WAIT)
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_request_link_2027.101.905"), WAIT)
        compose.onNodeWithTag("release_notes_older_list").performScrollToKey("2.0")
        compose.waitUntilAtLeastOneExists(hasText("All releases body for 2.0", substring = true), WAIT)
        compose.onNodeWithTag("release_notes_request_link_2.0").assertDoesNotExist()

        compose.onNodeWithTag("release_notes_older_list").performScrollToKey("2027.101.905")
        compose.onNodeWithTag("release_notes_request_link_2027.101.905")
            .assertIsDisplayed()
            .assert(hasClickAction())
            .performClick()

        compose.waitUntilDoesNotExist(hasTestTag("release_notes_dialog"), WAIT)
        assertEquals(
            listOf(
                "https://qits.example.test/releases/requests/qits-rr-42",
                "https://qits.example.test/releases/requests/qits-rr-41",
            ),
            openedUrls,
        )
    }

    @Test
    fun releaseRequestLinkRendersAsNonClickableMutedTextWhenWebUnavailable() {
        showHome(
            updated = UpdatedInfo(version = "2027.101.1532", previousVersion = null),
            onLoadReleaseNotes = { _, _ ->
                ReleaseNotesResult.Loaded(
                    listOf(
                        VersionReleaseNotes(
                            version = "2027.101.1532",
                            publishedAt = null,
                            markdown = "- Notes",
                            releaseRequestQualifiedId = "qits-rr-42",
                        ),
                    ),
                )
            },
            onOpenInWeb = null,
        )

        compose.onNodeWithTag("updated_release_notes").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_content"), WAIT)
        compose.onNodeWithTag("release_notes_request_link_2027.101.1532")
            .assertIsDisplayed()
            .assert(hasClickAction().not())
    }

    @Test
    fun inDomainMarkdownLinkInReleaseNotesOpensInWebAndDismissesDialog() {
        val openedUrls = mutableListOf<String>()
        showHome(
            info = AppInfo("2026.1231.212113", 1, "example.test"),
            updated = UpdatedInfo(version = "2027.101.1532", previousVersion = null),
            onLoadReleaseNotes = { _, _ ->
                ReleaseNotesResult.Loaded(
                    listOf(
                        VersionReleaseNotes(
                            version = "2027.101.1532",
                            publishedAt = null,
                            markdown = "See [qits-6171](https://qits.example.test/work/detail/qits-6171) for details.",
                        ),
                    ),
                )
            },
            onOpenInWeb = { openedUrls += it },
        )

        compose.onNodeWithTag("updated_release_notes").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_content"), WAIT)
        compose.onNodeWithText("See qits-6171 for details.").performFirstLinkClick()

        compose.waitUntilDoesNotExist(hasTestTag("release_notes_dialog"), WAIT)
        assertEquals(listOf("https://qits.example.test/work/detail/qits-6171"), openedUrls)
    }

    private companion object {
        const val WAIT = 5_000L
    }
}
