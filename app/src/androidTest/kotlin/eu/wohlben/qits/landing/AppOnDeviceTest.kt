package eu.wohlben.qits.landing

import android.app.ActivityManager
import android.app.Instrumentation
import android.content.Context
import android.content.SharedPreferences
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.core.content.edit
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.platform.app.InstrumentationRegistry
import eu.wohlben.qits.landing.auth.SessionState
import eu.wohlben.qits.landing.enroll.EnrollState
import eu.wohlben.qits.landing.enroll.Fixtures
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.tunnel.TunnelCore
import eu.wohlben.qits.landing.ui.QitsTheme
import eu.wohlben.qits.integrations.android.update.StoredKnownVersion
import eu.wohlben.qits.integrations.android.update.UpdatedNotice
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.concurrent.thread

/**
 * The checks qits-4206 left to a person with a phone (qits-5026), over the app's own graph
 * ([QitsApp]) and whole UI ([QitsUi]), and the real process lifecycle: the Home key takes the app to
 * the background. README.md, "Checks on a device", says what each proves and what it does not.
 */
@OptIn(ExperimentalTestApi::class)
class AppOnDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val closing = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        // All of them, or what one leaves behind fails the tests after it.
        val failed = closing.asReversed().mapNotNull { runCatching(it).exceptionOrNull() }
        failed.firstOrNull()?.let { throw it }
    }

    /** The app over [estate]: its client, its proxy. Only the tunnel core and the names are not the real ones. */
    open class EstateApp : QitsApp() {
        override val info get() = AppInfo("dev", 1, FakeEstate.DOMAIN)
        override val privateFiles get() = directory
        override fun tunnelCore(log: (String) -> Unit): TunnelCore = estate.core
        override fun baseClient(): OkHttpClient = estate.trusting()
    }

    /** [EstateApp] as version 2.0, versionCode 2: what an update from versionCode 1 starts. */
    class UpdatedApp : EstateApp() {
        override val info get() = AppInfo("2.0", 2, FakeEstate.DOMAIN)
    }

    /** [EstateApp] as a CalVer release after a multi-version jump. */
    class CalVerUpdatedApp : EstateApp() {
        override val info get() = AppInfo("2027.101.1532", 2, FakeEstate.DOMAIN)
    }

    /** The app with the real tunnel core, and its real files. */
    class RealCoreApp : QitsApp() {
        override val info get() = AppInfo("dev", 1, FakeEstate.DOMAIN)
    }

    private inline fun <reified T : QitsApp> start(): T {
        val app = Instrumentation.newApplication(T::class.java, context) as T
        val process = ProcessLifecycleOwner.get()
        instrumentation.runOnMainSync { app.onCreate() }
        closing += {
            instrumentation.runOnMainSync {
                process.lifecycle.removeObserver(app.tunnel)
                app.tunnel.onStop(process)
            }
            try {
                await("the tunnel stops") { app.tunnel.state.value == TunnelController.State.Stopped }
            } finally {
                app.scope.cancel()
            }
        }
        compose.setContent { QitsTheme { QitsUi(app) } }
        return app
    }

    private fun startOverAnEstate(): EstateApp {
        prepareEstate()
        return start()
    }

    /** A fake estate, and this phone enrolled and signed in over it, for an [EstateApp] to start. */
    private fun prepareEstate() {
        directory = File(context.cacheDir, "app-on-device").apply { deleteRecursively(); mkdirs() }
        estate = FakeEstate(context.cacheDir)
        closing += {
            estate.close()
            directory.deleteRecursively()
            PreviousRelease.deleteKeys()
        }
        PreviousRelease.leave(directory, Fixtures.nodesTunnel(domain = FakeEstate.DOMAIN))
    }

    /**
     * The app's real "update" preferences, holding [versionCode] and [versionName] as what the
     * person last knew, or none. What they held before is put back when the test closes.
     */
    private fun knownVersion(versionCode: Int?, versionName: String? = null): SharedPreferences {
        val preferences = context.getSharedPreferences("update", Context.MODE_PRIVATE)
        fun store(code: Int?, name: String?) = preferences.edit(commit = true) {
            if (code == null) remove(KNOWN_VERSION) else putInt(KNOWN_VERSION, code)
            if (name == null) remove(KNOWN_VERSION_NAME) else putString(KNOWN_VERSION_NAME, name)
        }
        val beforeCode = if (preferences.contains(KNOWN_VERSION)) preferences.getInt(KNOWN_VERSION, 0) else null
        val beforeName = preferences.getString(KNOWN_VERSION_NAME, null)
        closing += { store(beforeCode, beforeName) }
        store(versionCode, versionName)
        return preferences
    }

    private fun openPhoneTab() {
        awaitText(TITLE)
        compose.onNode(hasText(context.getString(R.string.tab_phone)) and isSelectable()).performClick()
    }

    /** Enrolled and signed in, with an edge at 127.0.0.1:[port], as a phone holds it after an update. */
    private fun startAfterAnUpdate(port: Int): RealCoreApp {
        // On a phone somebody uses, these are the real ones.
        assumeFalse("this device holds an enrollment", File(context.noBackupFilesDir, "enrollment.json").exists())
        closing += {
            PreviousRelease.files.forEach { File(context.noBackupFilesDir, it).delete() }
            PreviousRelease.deleteKeys()
        }
        val tunnel = Fixtures.nodesTunnel(domain = FakeEstate.DOMAIN).replace("public.platform.nodes.${FakeEstate.DOMAIN}", "127.0.0.1").replace("27812", "$port")
        PreviousRelease.leave(context.noBackupFilesDir, tunnel)
        return start()
    }

    private fun await(what: String, millis: Long = WAIT, met: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + millis
        while (!met()) {
            assertTrue("$what within $millis ms", SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(20)
        }
    }

    private fun awaitText(text: String, millis: Long = WAIT) =
        compose.waitUntilAtLeastOneExists(hasText(text, substring = true), millis)

    private fun toBackground(app: QitsApp) {
        val command = instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME")
        ParcelFileDescriptor.AutoCloseInputStream(command).use { it.readBytes() }
        // The process's onStop comes 700 ms after the activity's.
        await("the app leaves the front", 10_000) { !app.tunnel.inFront.value }
        await("the tunnel stops") { app.tunnel.state.value == TunnelController.State.Stopped }
    }

    private fun toFront(app: QitsApp) {
        context.getSystemService(ActivityManager::class.java).appTasks.first().moveToFront()
        await("the app comes to the front", 10_000) { app.tunnel.inFront.value }
    }

    /** 1: the real core shakes hands in front, and sends nothing at all once the app is left. */
    @Test
    fun inTheBackgroundTheTunnelIsDownAndSilent() = Edge().use { edge ->
        val app = startAfterAnUpdate(edge.port)
        await("the tunnel shakes hands", 20_000) { edge.handshakes >= 2 }
        val port = app.tunnel.proxyPort!!

        toBackground(app)
        Thread.sleep(500)
        val before = edge.packets.size
        // WireGuard repeats an unanswered handshake every 5 s: three would fall in here.
        Thread.sleep(QUIET)

        assertEquals("packets sent in the background", before, edge.packets.size)
        assertFalse("the proxy still listens", listens(port))

        toFront(app)
        await("the tunnel shakes hands again", 20_000) { edge.packets.size > before }
    }

    /** 1 and 2: no call in the background; the visible pane shows what is new within 5 s of the return. */
    @Test
    fun comingBackRefreshesTheVisiblePaneAndNothingRunsBefore() {
        val app = startOverAnEstate()
        awaitText(TITLE)

        toBackground(app)
        val before = estate.calls.size
        estate.overrides["GET ${FakeEstate.PROJECTS}/demo/work"] = 200 to FakeEstate.WORK.replace(TITLE, "Changed meanwhile")
        Thread.sleep(QUIET)
        assertEquals("calls in the background", before, estate.calls.size)
        assertEquals("tunnels left running", estate.core.starts.get(), estate.core.stops.get())

        toFront(app)
        awaitText("Changed meanwhile")
        compose.onNodeWithText(TITLE).assertDoesNotExist()
    }

    /** 3, while the edge still lets the phone through: nodes-control says removed. */
    @Test
    fun aRevokedPhoneIsSignedOutAndShowsNothingFromBefore() {
        val app = startOverAnEstate()
        awaitText(TITLE)

        toBackground(app)
        estate.deviceRemoved = true
        toFront(app)

        awaitText(context.getString(R.string.enroll_failed_peer_revoked))
        assertNothingFromBefore(app)
    }

    /** 3, as a phone meets it: the edge dropped the peer, and nobody can tell the phone. */
    @Test
    fun aPhoneTheEdgeDroppedShowsNothingFromBefore() {
        val app = startOverAnEstate()
        awaitText(TITLE)

        toBackground(app)
        estate.dropPeer()
        toFront(app)

        awaitText(context.getString(R.string.edge_silent_title))
        compose.onNodeWithText(TITLE).assertDoesNotExist()
        await("what was read is forgotten") { app.panes.board.value.value == null }

        compose.onNodeWithText(context.getString(R.string.edge_silent_enroll)).performClick()
        compose.onNodeWithText(context.getString(R.string.edge_silent_confirm)).performClick()
        awaitText(context.getString(R.string.enroll_title))
        assertNothingFromBefore(app)
    }

    private fun assertNothingFromBefore(app: QitsApp) {
        compose.onNodeWithText(TITLE).assertDoesNotExist()
        compose.onNodeWithText("Work").assertDoesNotExist()
        await("the session ends") { app.session.state.value is SessionState.SignedOut }
        await("what was read is forgotten") { app.panes.board.value.value == null && app.panes.projects.value.value == null }
        PreviousRelease.files.forEach { assertFalse(it, File(directory, it).exists()) }
    }

    /** 4: what 2026.1220.204535 left on the phone, sealed by the real Keystore, still counts. */
    @Test
    fun anUpdateKeepsTheEnrollmentAndTheSignIn() = Edge().use { edge ->
        val app = startAfterAnUpdate(edge.port)

        await("the enrollment is read") { app.enroller.state.value == EnrollState.Enrolled(Fixtures.PEER_ID, "pixel-8") }
        await("the session is read") { app.session.state.value == SessionState.SignedIn }
        awaitText("Release requests")
        compose.onNodeWithText("Work").assertIsDisplayed()
        // The private key opens too: the core takes it.
        await("the tunnel is up") { app.tunnel.state.value is TunnelController.State.Up }

        // This edge never answers, as for a phone that was removed: the real core says so.
        awaitText(context.getString(R.string.edge_silent_title), 40_000)
        assertEquals("silence ends no session", SessionState.SignedIn, app.session.state.value)
    }

    /** qits-5070: after an update the Phone tab says which version runs, until the person says OK. */
    @Test
    fun afterAnUpdateTheNewVersionIsSaidUntilDismissed() {
        val preferences = knownVersion(1, "1.0")
        prepareEstate()
        start<UpdatedApp>()

        openPhoneTab()
        val notice = context.getString(R.string.updated_to, "2.0")
        awaitText(notice)
        compose.onNodeWithText(notice).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.updated_dismiss)).performScrollTo().performClick()

        compose.waitUntilDoesNotExist(hasText(notice), WAIT)
        assertEquals(2, preferences.getInt(KNOWN_VERSION, 0))
        assertEquals("2.0", preferences.getString(KNOWN_VERSION_NAME, null))
    }

    /** qits-6110: tapping Release notes on UpdatedCard loads multi-version delta notes without dismissing. */
    @Test
    fun afterAnUpdateReleaseNotesShowMultiVersionDeltaWithoutDismissing() {
        knownVersion(1, "2026.1231.212113")
        prepareEstate()
        start<CalVerUpdatedApp>()

        openPhoneTab()
        val notice = context.getString(R.string.updated_to, "2027.101.1532")
        awaitText(notice)
        val okButton = compose.onNodeWithTag("updated_dismiss").performScrollTo().assertIsDisplayed()
        val notesButton = compose.onNodeWithTag("updated_release_notes").performScrollTo().assertIsDisplayed()
        assertTrue(
            "Release notes should sit to the right of OK",
            notesButton.getUnclippedBoundsInRoot().left >= okButton.getUnclippedBoundsInRoot().right,
        )

        notesButton.performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_dialog"), WAIT)
        awaitText("2026.1231.212113 → 2027.101.1532")
        awaitText("Added multi-version release notes")
        awaitText("Improved tunnel retry handling")
        compose.onNodeWithText("Previous baseline fix", substring = true).assertDoesNotExist()
        compose.onNodeWithText("associated tickets:", substring = true).assertDoesNotExist()

        compose.onNodeWithTag("release_notes_close").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("release_notes_dialog"), WAIT)
        compose.onNodeWithText(notice).assertIsDisplayed()
    }

    /** qits-6138: tapping Older releases reveals published versions outside the initial delta. */
    @Test
    fun olderReleasesRevealsVersionsOutsideTheInitialDeltaWithoutRefetching() {
        knownVersion(1, "2026.1231.212113")
        prepareEstate()
        start<CalVerUpdatedApp>()

        openPhoneTab()
        awaitText(context.getString(R.string.updated_to, "2027.101.1532"))
        compose.onNodeWithTag("updated_release_notes").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_content"), WAIT)
        awaitText("Added multi-version release notes")
        compose.onNodeWithText("Previous baseline fix", substring = true).assertDoesNotExist()

        compose.onNodeWithTag("release_notes_older").assertIsDisplayed().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_older_list"), WAIT)
        awaitText(context.getString(R.string.release_notes_all_releases))

        compose.onNodeWithTag("release_notes_older_list").performScrollToKey("2026.1231.212113")
        awaitText("Previous baseline fix")
        compose.onNodeWithTag("release_notes_older_list").performScrollToKey("2.0")
        awaitText("Updated to 2.0")

        // Versions already loaded in Delta mode were reused rather than fetched a second time.
        assertEquals(
            1,
            estate.count("GET ${FakeEstate.CHANGELOG_VERSIONS}/-/2027.101.1532/CHANGELOG.md"),
        )
        assertEquals(
            1,
            estate.count("GET ${FakeEstate.CHANGELOG_VERSIONS}/-/2027.101.905/CHANGELOG.md"),
        )
    }

    /** qits-6171: up-to-date install exposes Past releases directly and links each release to its release request in Web. */
    @Test
    fun pastReleasesButtonOpensAllReleasesOnUpToDateInstallAndNavigatesReleaseRequestToWebTab() {
        knownVersion(1, "dev")
        val app = startOverAnEstate()

        openPhoneTab()
        compose.onNodeWithTag("updated_release_notes").assertDoesNotExist()
        compose.onNodeWithTag("update_offer_release_notes").assertDoesNotExist()
        compose.onNodeWithTag("home_past_releases").performScrollTo().assertIsDisplayed().performClick()

        compose.waitUntilAtLeastOneExists(hasTestTag("release_notes_older_list"), WAIT)
        awaitText(context.getString(R.string.release_notes_all_releases))
        compose.onNodeWithTag("release_notes_older").assertDoesNotExist()
        awaitText("Added multi-version release notes")
        compose.onNodeWithTag("release_notes_request_link_2027.101.1532").assertIsDisplayed()
        awaitText(context.getString(R.string.release_notes_release_request, "qits-rr-42"))

        // Version without release.request.qualified-id metadata omits the release request link.
        compose.onNodeWithTag("release_notes_older_list").performScrollToKey("2.0")
        awaitText("Updated to 2.0")
        compose.onNodeWithTag("release_notes_request_link_2.0").assertDoesNotExist()

        if (app.webProxy.supported) {
            compose.onNodeWithTag("release_notes_older_list").performScrollToKey("2027.101.1532")
            compose.onNodeWithTag("release_notes_request_link_2027.101.1532").assertIsDisplayed().performClick()

            compose.waitUntilDoesNotExist(hasTestTag("release_notes_dialog"), WAIT)
            compose.onNode(hasText(context.getString(R.string.tab_web)) and isSelectable()).assertIsSelected()
            compose.onNodeWithTag("home_past_releases").assertDoesNotExist()
        }
    }

    /** qits-5070: a start in the background, which only delivers the install's result, keeps the notice. */
    @Test
    fun aStartBeforeTheDismissalKeepsTheNotice() {
        val preferences = knownVersion(1)
        // That first process, as far as the notice goes: nobody sees it, nobody dismisses it.
        UpdatedNotice(StoredKnownVersion(preferences), versionCode = 2, versionName = "2.0")
        prepareEstate()
        start<UpdatedApp>()

        openPhoneTab()
        val notice = context.getString(R.string.updated_to, "2.0")
        awaitText(notice)
        compose.onNodeWithText(notice).performScrollTo().assertIsDisplayed()
    }

    /** qits-5070: a first install was not updated, so there is nothing to say. */
    @Test
    fun aFirstInstallSaysNothingOfAnUpdate() {
        val preferences = knownVersion(null)
        prepareEstate()
        start<UpdatedApp>()

        openPhoneTab()
        // The home pane shows the build's version, not the one UpdatedApp claims.
        awaitText(context.getString(R.string.home_version, AppInfo.current.versionName, AppInfo.current.versionCode))
        compose.onNodeWithText("Updated to", substring = true).assertDoesNotExist()
        assertEquals(2, preferences.getInt(KNOWN_VERSION, 0))
        assertEquals("2.0", preferences.getString(KNOWN_VERSION_NAME, null))
    }

    private fun listens(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(LOOPBACK, port), 1_000) }
        true
    } catch (e: java.io.IOException) {
        false
    }

    /** The edge's UDP port, which hears the phone and never answers. */
    private class Edge : AutoCloseable {
        private val socket = DatagramSocket(0, LOOPBACK)
        val port: Int = socket.localPort

        /** The first byte of each packet: WireGuard's message type. */
        val packets = CopyOnWriteArrayList<Int>()
        val handshakes: Int get() = packets.count { it == HANDSHAKE_INITIATION }

        init {
            thread(isDaemon = true, name = "edge") {
                val packet = DatagramPacket(ByteArray(2048), 2048)
                while (!socket.isClosed) {
                    try {
                        socket.receive(packet)
                        packets += packet.data[0].toInt()
                    } catch (e: SocketTimeoutException) {
                        continue
                    } catch (e: java.io.IOException) {
                        break
                    }
                }
            }
        }

        override fun close() = socket.close()
    }

    /**
     * What release 2026.1220.204535 leaves on a phone, written down once more here: its file names,
     * its JSON and its two Keystore keys. Frozen like the fixtures of UpdateFromPreviousReleaseTest:
     * never use the app's own stores for it, or an update that moves something would still pass.
     */
    private object PreviousRelease {
        val files = listOf("enrollment.json", "session.json")
        private val aliases = listOf("qits-enrollment-wrap", "qits-session-wrap")

        fun leave(directory: File, tunnelJson: String) {
            val tunnel = tunnelJson.replace("\n", "").replace("\\", "\\\\").replace("\"", "\\\"")
            File(directory, files[0]).writeText(
                """{"version":1,"peerId":"${Fixtures.PEER_ID}","name":"pixel-8","tunnelJson":"$tunnel",${sealed(aliases[0], Fixtures.PRIVATE_KEY)}}""",
            )
            File(directory, files[1]).writeText("""{"version":1,${sealed(aliases[1], "refresh-1")}}""")
        }

        fun deleteKeys() = keyStore().let { store -> aliases.forEach(store::deleteEntry) }

        private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        private fun sealed(alias: String, plain: String): String {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(alias)) }
            val sealed = cipher.doFinal(plain.toByteArray())
            val base64 = Base64.getEncoder()
            return """"iv":"${base64.encodeToString(cipher.iv)}","ciphertext":"${base64.encodeToString(sealed)}""""
        }

        private fun key(alias: String): SecretKey = KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        /** The epic's bound: a pane shows its answer within 5 s of coming to the front. */
        const val WAIT = 5_000L
        const val QUIET = 16_000L
        const val HANDSHAKE_INITIATION = 1
        const val TITLE = "An empty range answers 500"
        const val KNOWN_VERSION = "known-version-code"
        const val KNOWN_VERSION_NAME = "known-version-name"
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        /** For [EstateApp], which Android's own constructor call builds. */
        lateinit var estate: FakeEstate
        lateinit var directory: File
    }
}
