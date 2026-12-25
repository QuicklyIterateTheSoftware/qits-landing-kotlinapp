package eu.wohlben.qits.landing.update

import eu.wohlben.qits.landing.auth.NotSignedInException
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class ApkDownloaderTest {
    private val server = MockWebServer()
    private val apk = ByteArray(200_000) { (it % 251).toByte() }
    private val apkSha256 = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }

    @TempDir
    lateinit var dir: File

    @BeforeEach
    fun setUp() = server.start()

    @AfterEach
    fun tearDown() = server.close()

    private fun release(sha256: String = apkSha256, size: Long = apk.size.toLong()) = ApkRelease(
        name = APK_NAME,
        version = "2026.1219.184746",
        versionCode = 508007,
        sha256 = sha256,
        sizeBytes = size,
        url = server.url("/artifacts/apk/$APK_NAME/latest").toString(),
    )

    private fun serveApk(etag: String? = null) = server.enqueue(
        MockResponse.Builder().code(200).apply { etag?.let { addHeader("ETag", "\"$it\"") } }.body(Buffer().write(apk)).build(),
    )

    private val downloader = ApkDownloader(ApkStore.directClient(OkHttpClient()))

    @Test
    fun `an APK whose sha256 and size match is kept`() {
        serveApk()
        var lastProgress = 0L

        val file = runBlocking { downloader.download(release(sha256 = apkSha256.uppercase()), File(dir, "u/app.apk")) { lastProgress = it } }

        assertArrayEquals(apk, file.readBytes())
        assertEquals(apk.size.toLong(), lastProgress)
    }

    @Test
    fun `the store's ETag, the APK's sha256, passes`() {
        serveApk(etag = apkSha256)

        val file = runBlocking { downloader.download(release(), File(dir, "app.apk")) }

        assertArrayEquals(apk, file.readBytes())
    }

    @Test
    fun `an ETag of another version stops the download, the newest moved since latest json`() {
        serveApk(etag = "cd".repeat(32))
        val target = File(dir, "app.apk")

        val e = assertThrows(ApkVerificationException::class.java) {
            runBlocking { downloader.download(release(), target) }
        }

        assertTrue(e.message!!.contains("check again"))
        assertFalse(target.exists())
    }

    @Test
    fun `a refused bearer is a missing sign-in`() {
        server.enqueue(MockResponse.Builder().code(401).body("401 Unauthorized").build())
        val target = File(dir, "app.apk")

        assertThrows(NotSignedInException::class.java) {
            runBlocking { downloader.download(release(), target) }
        }
        assertFalse(target.exists())
    }

    @Test
    fun `a sha256 mismatch is rejected and the file deleted`() {
        serveApk()
        val target = File(dir, "app.apk")

        val e = assertThrows(ApkVerificationException::class.java) {
            runBlocking { downloader.download(release(sha256 = "00".repeat(32)), target) }
        }

        assertTrue(e.message!!.contains("sha256"))
        assertFalse(target.exists())
    }

    @Test
    fun `a size mismatch is rejected and the file deleted`() {
        serveApk()
        val target = File(dir, "app.apk")

        assertThrows(ApkVerificationException::class.java) {
            runBlocking { downloader.download(release(size = apk.size + 1L), target) }
        }
        assertFalse(target.exists())
    }

    @Test
    fun `an HTTP error is no APK`() {
        server.enqueue(MockResponse.Builder().code(404).build())
        val target = File(dir, "app.apk")

        assertThrows(IOException::class.java) {
            runBlocking { downloader.download(release(), target) }
        }
        assertFalse(target.exists())
    }
}
