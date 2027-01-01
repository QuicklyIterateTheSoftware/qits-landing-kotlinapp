package eu.wohlben.qits.landing.update

import eu.wohlben.qits.integrations.android.update.ApkInstaller
import eu.wohlben.qits.integrations.android.update.DownloadProgress
import eu.wohlben.qits.integrations.android.update.SegmentedApkDownloader
import eu.wohlben.qits.integrations.android.update.SelfUpdate
import eu.wohlben.qits.integrations.android.update.UpdateAuthenticationException
import eu.wohlben.qits.integrations.android.update.UpdateChecker
import eu.wohlben.qits.integrations.android.update.UpdateState
import eu.wohlben.qits.landing.auth.NotSignedInException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Interceptor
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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The whole flow against a fake store: check, offer, permission, download, verify, install. The store
 * is the one on the inside (qits-5197), so the client carries a sign-in as the app's does.
 */
class SelfUpdateTest {
    private val server = MockWebServer()
    private val apk = "not really an apk".toByteArray()
    private val apkSha256 = sha256(apk)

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

    /** Whether a person is signed in; the client adds their bearer, as the app's BearerInterceptor does. */
    @Volatile
    private var signedIn = true
    private val bearer = Interceptor { chain ->
        if (!signedIn) throw NotSignedInException()
        chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer access-1").build())
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @BeforeEach
    fun setUp() = server.start()

    @AfterEach
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun serveLatest(versionCode: Int, sha256: String = apkSha256) {
        val url = server.url("/artifacts/apk/$APK_NAME/latest")
        server.enqueue(
            MockResponse.Builder().code(200).body(
                """{"name":"$APK_NAME","version":"2026.1219.184746","versionCode":$versionCode,"sha256":"$sha256","sizeBytes":${apk.size},"url":"$url"}""",
            ).build(),
        )
    }

    private fun serveSegmentedLatest(versionCode: Int, version: String, bytes: ByteArray, chunkSize: Int) {
        val url = server.url("/artifacts/apk/$APK_NAME/latest")
        val segmentsJson = buildList {
            var offset = 0
            var index = 0
            while (offset < bytes.size) {
                val end = minOf(offset + chunkSize, bytes.size)
                val slice = bytes.copyOfRange(offset, end)
                add("""{"index":$index,"offset":$offset,"length":${slice.size},"sha256":"${sha256(slice)}"}""")
                offset = end
                index++
            }
        }.joinToString(",")
        server.enqueue(
            MockResponse.Builder().code(200).body(
                """{"name":"$APK_NAME","version":"$version","versionCode":$versionCode,"sha256":"${sha256(bytes)}","sizeBytes":${bytes.size},"url":"$url","segmentSize":$chunkSize,"segments":[$segmentsJson]}""",
            ).build(),
        )
    }

    /** The APK with the store's ETag, its sha256; [etag] null: an answer without one, so only the digest can tell. */
    private fun serveApk(etag: String? = apkSha256) = server.enqueue(
        MockResponse.Builder().code(200).apply { etag?.let { addHeader("ETag", "\"$it\"") } }.body(Buffer().write(apk)).build(),
    )

    private fun serveSegment(offset: Int, bytes: ByteArray, totalBytes: Int, etag: String) = server.enqueue(
        MockResponse.Builder()
            .code(206)
            .addHeader("ETag", "\"$etag\"")
            .addHeader("Content-Range", "bytes $offset-${offset + bytes.size - 1}/$totalBytes")
            .body(Buffer().write(bytes))
            .build(),
    )

    private fun serveRefusal() = server.enqueue(MockResponse.Builder().code(401).body("401 Unauthorized").build())

    private fun selfUpdate(installedVersionCode: Int = 508006, beforeInstall: () -> Unit = {}): SelfUpdate {
        val client = OkHttpClient.Builder().addInterceptor(bearer).build()
        val isAuthFailure: (Throwable) -> Boolean = {
            it is NotSignedInException || it is UpdateAuthenticationException
        }
        val checker = UpdateChecker(
            client = client,
            latestJson = server.url("/artifacts/apk/$APK_NAME/latest.json"),
            appName = APK_NAME,
            installedVersionCode = installedVersionCode,
            isAuthFailure = isAuthFailure,
        )
        val downloader = SegmentedApkDownloader(
            client = client,
            refreshManifest = checker::fetchLatest,
            delayMs = {},
            isAuthFailure = isAuthFailure,
        )
        return SelfUpdate(
            checker = checker,
            downloader = downloader,
            installer = installer,
            downloads = File(dir, "updates"),
            scope = scope,
            beforeInstall = beforeInstall,
            signedIn = { signedIn },
            isAuthFailure = isAuthFailure,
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
        val asked = listOf(server.takeRequest(), server.takeRequest())
        assertEquals(listOf("/artifacts/apk/$APK_NAME/latest.json", "/artifacts/apk/$APK_NAME/latest"), asked.map { it.url.encodedPath })
        assertEquals(listOf("Bearer access-1", "Bearer access-1"), asked.map { it.headers["Authorization"] }, "both need the sign-in")
    }

    @Test
    fun `segmented update downloads with retry, reports progress, and installs verified APK`() {
        val segmentedApk = ByteArray(180_000) { (it % 241).toByte() }
        val chunkSize = 90_000
        val seg0 = segmentedApk.copyOfRange(0, chunkSize)
        val seg1 = segmentedApk.copyOfRange(chunkSize, segmentedApk.size)
        val seg1Corrupt = seg1.copyOf().also { it[10] = (it[10].toInt() xor 0xFF).toByte() }
        val wholeSha = sha256(segmentedApk)

        serveSegmentedLatest(508008, "2027.101.194241", segmentedApk, chunkSize)
        serveSegment(0, seg0, segmentedApk.size, wholeSha)
        serveSegment(chunkSize, seg1Corrupt, segmentedApk.size, wholeSha)
        serveSegment(chunkSize, seg1, segmentedApk.size, wholeSha)

        val update = selfUpdate()
        val observedProgress = CopyOnWriteArrayList<DownloadProgress>()
        val collector = scope.launch {
            update.state.collect { state ->
                if (state is UpdateState.Downloading) observedProgress += state.progress
            }
        }
        try {
            update.check()
            update.settle()
            val available = assertInstanceOf(UpdateState.Available::class.java, update.state.value)
            assertTrue(available.release.hasValidSegments)
            assertEquals(2, available.release.segments.size)

            update.accept()
            update.settle()

            assertInstanceOf(UpdateState.Installing::class.java, update.state.value)
            assertEquals(listOf(segmentedApk.toList()), installer.installed.map { it.toList() })
            assertTrue(observedProgress.any { it.totalSegments == 2 }, "should emit segmented progress")
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun `segmented update restarts through checker fetchLatest when a new version lands mid-download`() {
        val v1Apk = ByteArray(100_000) { (it % 127).toByte() }
        val v2Apk = ByteArray(100_000) { ((it * 3) % 131).toByte() }
        val chunkSize = 50_000
        val v1Sha = sha256(v1Apk)
        val v2Sha = sha256(v2Apk)

        // Initial check sees v1.
        serveSegmentedLatest(508008, "2027.101.100000", v1Apk, chunkSize)
        // v1 seg 0 succeeds, v1 seg 1 gets HTTP 200 (version moved to v2).
        serveSegment(0, v1Apk.copyOfRange(0, chunkSize), v1Apk.size, v1Sha)
        server.enqueue(MockResponse.Builder().code(200).addHeader("ETag", "\"$v2Sha\"").body(Buffer().write(v2Apk)).build())
        // Refreshed latest.json returns v2, then v2 segments succeed.
        serveSegmentedLatest(508009, "2027.101.200000", v2Apk, chunkSize)
        serveSegment(0, v2Apk.copyOfRange(0, chunkSize), v2Apk.size, v2Sha)
        serveSegment(chunkSize, v2Apk.copyOfRange(chunkSize, v2Apk.size), v2Apk.size, v2Sha)

        val update = selfUpdate()
        update.check()
        update.settle()
        update.accept()
        update.settle()

        assertInstanceOf(UpdateState.Installing::class.java, update.state.value)
        assertEquals(listOf(v2Apk.toList()), installer.installed.map { it.toList() })
    }

    @Test
    fun `without a sign-in it says so and asks the store nothing, and a sign-in brings the offer`() {
        signedIn = false
        val update = selfUpdate()

        update.check()

        assertEquals(UpdateState.NeedsSignIn, update.state.value)
        assertEquals(0, server.requestCount)

        signedIn = true
        serveLatest(508007)
        update.check()
        update.settle()
        assertInstanceOf(UpdateState.Available::class.java, update.state.value)
    }

    @Test
    fun `a store that refuses the sign-in asks for a sign-in`() {
        serveRefusal()
        val update = selfUpdate()

        update.check()
        update.settle()

        assertEquals(UpdateState.NeedsSignIn, update.state.value)
    }

    @Test
    fun `the download needs the sign-in too`() {
        serveLatest(508007)
        serveRefusal()
        val update = selfUpdate()
        update.check(); update.settle()

        update.accept(); update.settle()

        assertEquals(UpdateState.NeedsSignIn, update.state.value)
        assertTrue(installer.installed.isEmpty())
        assertTrue(File(dir, "updates").listFiles().isNullOrEmpty())
    }

    @Test
    fun `a sign-out between the offer and the yes asks for a sign-in, not the store`() {
        serveLatest(508007)
        val update = selfUpdate()
        update.check(); update.settle()
        signedIn = false

        update.accept(); update.settle()

        assertEquals(UpdateState.NeedsSignIn, update.state.value)
        assertEquals(1, server.requestCount)
        assertTrue(installer.installed.isEmpty())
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
        serveApk(etag = null)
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
        serveApk(etag = null)
        var ran = false
        val update = selfUpdate(beforeInstall = { ran = true })
        update.check(); update.settle()

        update.accept(); update.settle()

        assertInstanceOf(UpdateState.Failed::class.java, update.state.value)
        assertTrue(!ran)
        assertTrue(installer.installed.isEmpty())
    }
}
