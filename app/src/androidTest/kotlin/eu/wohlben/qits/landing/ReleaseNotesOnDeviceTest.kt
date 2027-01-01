package eu.wohlben.qits.landing

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import eu.wohlben.qits.landing.auth.SessionState
import eu.wohlben.qits.landing.auth.SignInState
import eu.wohlben.qits.landing.enroll.EnrollState
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.ui.HomeScreen
import eu.wohlben.qits.landing.ui.QitsTheme
import eu.wohlben.qits.landing.update.APK_NAME
import eu.wohlben.qits.landing.update.ApkRelease
import eu.wohlben.qits.landing.update.ReleaseNotesResult
import eu.wohlben.qits.landing.update.UpdateState
import eu.wohlben.qits.landing.update.UpdatedInfo
import eu.wohlben.qits.landing.update.VersionReleaseNotes
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Compose UI checks for the Release notes buttons on [UpdatedCard] and [UpdateOffer] and every
 * state of [ReleaseNotesDialog] (qits-6110).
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
        update: UpdateState = UpdateState.Idle,
        updated: UpdatedInfo? = null,
        onDismissUpdated: () -> Unit = {},
        onAcceptUpdate: () -> Unit = {},
        onLoadReleaseNotes: suspend (String?, String) -> ReleaseNotesResult,
    ) {
        compose.setContent {
            QitsTheme {
                HomeScreen(
                    info = info,
                    tunnel = TunnelController.State.Up(1080),
                    foregrounds = 1,
                    update = update,
                    enroll = EnrollState.Enrolled("peer", "pixel-8"),
                    defaultDeviceName = "pixel-8",
                    onEnroll = { _, _ -> },
                    session = SessionState.SignedIn,
                    signIn = SignInState.Idle,
                    onSignIn = {},
                    onSignOut = {},
                    onAcceptUpdate = onAcceptUpdate,
                    onDismissUpdate = {},
                    onAllowInstalls = {},
                    updated = updated,
                    onDismissUpdated = onDismissUpdated,
                    onLoadReleaseNotes = onLoadReleaseNotes,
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

    private companion object {
        const val WAIT = 5_000L
    }
}
