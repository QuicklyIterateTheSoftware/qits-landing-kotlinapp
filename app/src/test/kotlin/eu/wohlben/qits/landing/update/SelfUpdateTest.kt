package eu.wohlben.qits.landing.update

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest

/** The whole flow against a fake store: check, offer, permission, download, verify, install. */
class SelfUpdateTest {
    private val server = MockWebServer()
    private val apk = "not really an apk".toByteArray()
    private val apkSha256 = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }

    @TempDir
    lateinit var dir: File

    private class FakeInstaller : ApkInstaller {
        var allowed = true
        val installed = mutableListOf<ByteArray>()
        var events: MutableList<String>? = null
        override fun canInstall() = allowed
        override fun install(apk: File) {
            events?.add("install")
            installed += apk.readBytes()
        }
    }

    private val installer = FakeInstaller()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @BeforeEach
    fun setUp() = server.start()

    @AfterEach
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun serveLatest(versionCode: Int, sha256: String = apkSha256) {
        val url = server.url("/artifacts/public/apk/$APK_NAME/latest")
        server.enqueue(
            MockResponse.Builder().code(200).body(
                """{"name":"$APK_NAME","version":"2026.1219.184746","versionCode":$versionCode,"sha256":"$sha256","sizeBytes":${apk.size},"url":"$url"}""",
            ).build(),
        )
    }

    private fun serveApk() = server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(apk)).build())

    private fun selfUpdate(installedVersionCode: Int = 508006, beforeInstall: () -> Unit = {}): SelfUpdate {
        val client = ApkStore.directClient(OkHttpClient())
        return SelfUpdate(
            checker = UpdateChecker(client, server.url("/artifacts/public/apk/$APK_NAME/latest.json"), installedVersionCode),
            downloader = ApkDownloader(client),
            installer = installer,
            downloads = File(dir, "updates"),
            scope = scope,
            beforeInstall = beforeInstall,
        )
    }

    /** Waits (up to 5 s) until the check or the download, on real threads, has landed. */
    private fun SelfUpdate.settle() {
        repeat(500) {
            when (state.value) {
                is UpdateState.Checking, is UpdateState.Downloading -> Thread.sleep(10)
                else -> return
            }
        }
    }

    @Test
    fun `a newer release is offered, and accepting it installs the verified APK`() {
        serveLatest(508007)
        serveApk()
        val update = selfUpdate()

        update.check()
        update.settle()
        assertInstanceOf(UpdateState.Available::class.java, update.state.value)

        update.accept()
        update.settle()

        assertInstanceOf(UpdateState.Installing::class.java, update.state.value)
        assertEquals(listOf(apk.toList()), installer.installed.map { it.toList() })
    }

    @Test
    fun `the same version offers nothing`() {
        serveLatest(508007)
        val update = selfUpdate(installedVersionCode = 508007)

        update.check()
        update.settle()

        assertEquals(UpdateState.UpToDate("2026.1219.184746"), update.state.value)
    }

    @Test
    fun `a sha256 mismatch is never installed`() {
        serveLatest(508007, sha256 = "ab".repeat(32))
        serveApk()
        val update = selfUpdate()
        update.check()
        update.settle()

        update.accept()
        update.settle()

        val failed = assertInstanceOf(UpdateState.Failed::class.java, update.state.value)
        assertTrue(failed.reason.contains("sha256"))
        assertTrue(installer.installed.isEmpty())
        assertTrue(File(dir, "updates").listFiles().isNullOrEmpty())
    }

    @Test
    fun `without the install permission it asks first, then continues`() {
        serveLatest(508007)
        serveApk()
        installer.allowed = false
        val update = selfUpdate()
        update.check()
        update.settle()

        update.accept()
        assertInstanceOf(UpdateState.NeedsPermission::class.java, update.state.value)
        update.check()
        assertInstanceOf(UpdateState.NeedsPermission::class.java, update.state.value, "a new start keeps the pending yes")

        installer.allowed = true
        update.accept()
        update.settle()

        assertEquals(1, installer.installed.size)
    }

    @Test
    fun `the installer's answer ends the install`() {
        serveLatest(508007)
        serveApk()
        val update = selfUpdate()
        update.check(); update.settle()
        update.accept(); update.settle()

        update.installFinished(success = false, message = "INSTALL_FAILED_UPDATE_INCOMPATIBLE")

        assertEquals(UpdateState.Failed("INSTALL_FAILED_UPDATE_INCOMPATIBLE"), update.state.value)
    }

    @Test
    fun `beforeInstall runs before the installer gets the APK`() {
        serveLatest(508007)
        serveApk()
        val events = mutableListOf<String>()
        installer.events = events
        val update = selfUpdate(beforeInstall = { events += "beforeInstall" })
        update.check(); update.settle()

        update.accept(); update.settle()

        assertEquals(listOf("beforeInstall", "install"), events)
    }

    @Test
    fun `beforeInstall does not run when the download fails`() {
        serveLatest(508007, sha256 = "ab".repeat(32))
        serveApk()
        var ran = false
        val update = selfUpdate(beforeInstall = { ran = true })
        update.check(); update.settle()

        update.accept(); update.settle()

        assertInstanceOf(UpdateState.Failed::class.java, update.state.value)
        assertTrue(!ran)
        assertTrue(installer.installed.isEmpty())
    }
}
