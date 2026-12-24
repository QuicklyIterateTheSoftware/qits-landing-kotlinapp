package eu.wohlben.qits.landing

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import eu.wohlben.qits.landing.enroll.FakeKeyWrapper
import eu.wohlben.qits.landing.enroll.Fixtures
import eu.wohlben.qits.landing.enroll.RedeemClient
import eu.wohlben.qits.landing.panes.StoredPaneChoices
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.ui.HomeScreen
import eu.wohlben.qits.landing.ui.PanesScreen
import eu.wohlben.qits.landing.ui.QitsTheme
import eu.wohlben.qits.landing.update.ApkStore
import eu.wohlben.qits.landing.update.UpdateState
import eu.wohlben.qits.landing.work.WorkFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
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

    private fun showPanes() {
        foreground()
        compose.setContent {
            QitsTheme {
                val foregrounds by estate.tunnel.foregrounds.collectAsState()
                PanesScreen(estate.panes, foregrounds, updateWaiting = false) { Home(SessionState.SignedIn) }
            }
        }
    }

    @Composable
    private fun Home(
        session: SessionState,
        enroll: EnrollState = EnrollState.Enrolled("peer", "pixel-8"),
        onEnroll: (String, String) -> Unit = { _, _ -> },
        onSignIn: () -> Unit = {},
    ) = HomeScreen(
        info = AppInfo("dev", 1, FakeEstate.DOMAIN),
        tunnel = TunnelController.State.NotEnrolled,
        foregrounds = 1,
        update = UpdateState.Idle,
        enroll = enroll,
        defaultDeviceName = "pixel-8",
        onEnroll = onEnroll,
        session = session,
        signIn = SignInState.Idle,
        onSignIn = onSignIn,
        onSignOut = {},
        onAcceptUpdate = {},
        onDismissUpdate = {},
        onAllowInstalls = {},
    )

    @Test
    fun aDeviceTokenEnrollsThePhone() {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val file = File(compose.activity.cacheDir, "panes-enrollment.json").apply { delete() }
        val onboarding = MockWebServer()
        try {
            onboarding.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory())
            onboarding.enqueue(MockResponse.Builder().code(201).addHeader("Content-Type", "application/json").body(Fixtures.REDEEMED).build())
            onboarding.start()
            val direct = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
            val enroller = Enroller(
                keys = Fixtures.KEYS,
                redeem = RedeemClient(ApkStore.directClient(direct), onboarding.url("/onboarding/redeem").newBuilder().host("localhost").build()),
                store = EnrollmentStore(file, FakeKeyWrapper()),
                scope = scope,
                onEnrolled = {},
            ).apply { restore() }
            compose.setContent {
                QitsTheme {
                    val enroll by enroller.state.collectAsState()
                    Home(SessionState.SignedOut(), enroll, onEnroll = enroller::enroll)
                }
            }

            compose.onNodeWithText("Enroll").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithText("Device token or link").performScrollTo().performTextInput(Fixtures.TOKEN)
            compose.onNodeWithText("Enroll").performScrollTo().assertIsEnabled().performClick()

            awaitText("Enrolled as pixel-8")
            // Enrolled, and nobody signed in: the sign-in is next.
            compose.onNode(hasText("Sign in") and hasClickAction()).performScrollTo().assertIsDisplayed()
            assertTrue(onboarding.takeRequest().body!!.utf8().contains(Fixtures.TOKEN))
        } finally {
            scope.cancel()
            onboarding.close()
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

    private object NoOwner : LifecycleOwner {
        override val lifecycle: Lifecycle get() = error("unused")
    }

    private companion object {
        /** The epic's bound: a pane shows its answer within 5 s of coming to the front. */
        const val WAIT = 5_000L
    }
}
