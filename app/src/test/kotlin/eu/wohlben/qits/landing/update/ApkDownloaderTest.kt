package eu.wohlben.qits.landing.update

import eu.wohlben.qits.integrations.android.update.ApkRelease
import eu.wohlben.qits.integrations.android.update.ApkSegment
import eu.wohlben.qits.integrations.android.update.ApkStore
import eu.wohlben.qits.integrations.android.update.ApkVerificationException
import eu.wohlben.qits.integrations.android.update.DownloadProgress
import eu.wohlben.qits.integrations.android.update.SegmentState
import eu.wohlben.qits.integrations.android.update.SegmentedApkDownloader
import eu.wohlben.qits.integrations.android.update.UpdateAuthenticationException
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
    private val apkSha256 = sha256(apk)

    @TempDir
    lateinit var dir: File

    @BeforeEach
    fun setUp() = server.start()

    @AfterEach
    fun tearDown() = server.close()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun release(
        sha256: String = apkSha256,
        size: Long = apk.size.toLong(),
        segmentSize: Long = 0L,
        segments: List<ApkSegment> = emptyList(),
        version: String = "2026.1219.184746",
        versionCode: Int = 508007,
    ) = ApkRelease(
        name = APK_NAME,
        version = version,
        versionCode = versionCode,
        sha256 = sha256,
        sizeBytes = size,
        url = server.url("/artifacts/apk/$APK_NAME/latest").toString(),
        segmentSize = segmentSize,
        segments = segments,
    )

    private fun segmentedRelease(
        bytes: ByteArray = apk,
        chunkSize: Int = 64 * 1024,
        wholeSha256: String = sha256(bytes),
        version: String = "2027.101.194241",
        versionCode: Int = 508008,
    ): Pair<ApkRelease, List<ByteArray>> {
        val chunks = mutableListOf<ByteArray>()
        val segments = mutableListOf<ApkSegment>()
        var offset = 0
        var idx = 0
        while (offset < bytes.size) {
            val end = minOf(offset + chunkSize, bytes.size)
            val slice = bytes.copyOfRange(offset, end)
            chunks += slice
            segments += ApkSegment(
                index = idx,
                offset = offset.toLong(),
                length = slice.size.toLong(),
                sha256 = sha256(slice),
            )
            offset = end
            idx++
        }
        return release(
            sha256 = wholeSha256,
            size = bytes.size.toLong(),
            segmentSize = chunkSize.toLong(),
            segments = segments,
            version = version,
            versionCode = versionCode,
        ) to chunks
    }

    private fun serveApk(etag: String? = null) = server.enqueue(
        MockResponse.Builder().code(200).apply { etag?.let { addHeader("ETag", "\"$it\"") } }.body(Buffer().write(apk)).build(),
    )

    private fun serveSegment(
        segment: ApkSegment,
        bytes: ByteArray,
        totalBytes: Long,
        etag: String,
    ) {
        val end = segment.offset + segment.length - 1L
        server.enqueue(
            MockResponse.Builder()
                .code(206)
                .addHeader("ETag", "\"$etag\"")
                .addHeader("Content-Range", "bytes ${segment.offset}-$end/$totalBytes")
                .body(Buffer().write(bytes))
                .build(),
        )
    }

    private fun downloader(
        refreshManifest: (suspend () -> ApkRelease)? = null,
    ) = SegmentedApkDownloader(
        client = ApkStore.directClient(OkHttpClient()),
        refreshManifest = refreshManifest,
        delayMs = {},
        isAuthFailure = { it is NotSignedInException || it is UpdateAuthenticationException },
    )

    @Test
    fun `an APK whose sha256 and size match is kept`() {
        serveApk()
        var lastProgress: DownloadProgress? = null

        val file = runBlocking {
            downloader().download(release(sha256 = apkSha256.uppercase()), File(dir, "u/app.apk")) { lastProgress = it }
        }

        assertArrayEquals(apk, file.readBytes())
        assertEquals(apk.size.toLong(), lastProgress?.bytesDownloaded)
        assertEquals(100, lastProgress?.percent)
    }

    @Test
    fun `the store's ETag, the APK's sha256, passes`() {
        serveApk(etag = apkSha256)

        val file = runBlocking { downloader().download(release(), File(dir, "app.apk")) }

        assertArrayEquals(apk, file.readBytes())
    }

    @Test
    fun `an ETag of another version stops the download, the newest moved since latest json`() {
        serveApk(etag = "cd".repeat(32))
        val target = File(dir, "app.apk")

        val e = assertThrows(ApkVerificationException::class.java) {
            runBlocking { downloader().download(release(), target) }
        }

        assertTrue(e.message!!.contains("check again"))
        assertFalse(target.exists())
    }

    @Test
    fun `a refused bearer is a missing sign-in`() {
        server.enqueue(MockResponse.Builder().code(401).body("401 Unauthorized").build())
        val target = File(dir, "app.apk")

        assertThrows(UpdateAuthenticationException::class.java) {
            runBlocking { downloader().download(release(), target) }
        }
        assertFalse(target.exists())
    }

    @Test
    fun `a sha256 mismatch is rejected and the file deleted`() {
        serveApk()
        val target = File(dir, "app.apk")

        val e = assertThrows(ApkVerificationException::class.java) {
            runBlocking { downloader().download(release(sha256 = "00".repeat(32)), target) }
        }

        assertTrue(e.message!!.contains("sha256"))
        assertFalse(target.exists())
    }

    @Test
    fun `a size mismatch is rejected and the file deleted`() {
        serveApk()
        val target = File(dir, "app.apk")

        assertThrows(ApkVerificationException::class.java) {
            runBlocking { downloader().download(release(size = apk.size + 1L), target) }
        }
        assertFalse(target.exists())
    }

    @Test
    fun `an HTTP error is no APK`() {
        server.enqueue(MockResponse.Builder().code(404).build())
        val target = File(dir, "app.apk")

        assertThrows(IOException::class.java) {
            runBlocking { downloader().download(release(), target) }
        }
        assertFalse(target.exists())
    }

    @Test
    fun `segmented download retries a corrupted segment without re-fetching verified segments`() {
        val (rel, chunks) = segmentedRelease(chunkSize = 70_000)
        assertEquals(3, chunks.size)

        // Segment 0 succeeds.
        serveSegment(rel.segments[0], chunks[0], rel.sizeBytes, rel.sha256)
        // Segment 1 is corrupted on first attempt, clean on retry.
        val corrupted = chunks[1].copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        serveSegment(rel.segments[1], corrupted, rel.sizeBytes, rel.sha256)
        serveSegment(rel.segments[1], chunks[1], rel.sizeBytes, rel.sha256)
        // Segment 2 succeeds.
        serveSegment(rel.segments[2], chunks[2], rel.sizeBytes, rel.sha256)

        val updates = mutableListOf<DownloadProgress>()
        val file = runBlocking {
            downloader().download(rel, File(dir, "segmented.apk")) { updates += it }
        }

        assertArrayEquals(apk, file.readBytes())
        assertEquals(4, server.requestCount, "segment 0 + corrupted seg 1 + retried seg 1 + seg 2")
        val retrying = updates.filter { it.retryingSegmentIndex == 1 }
        assertTrue(retrying.isNotEmpty(), "expected retrying progress update for segment 1")
        assertEquals(1, retrying.first().retryAttempt)
        assertEquals(SegmentState.RETRYING, retrying.first().segmentStates[1])
        assertEquals(3, updates.last().verifiedSegments)
        assertEquals(3, updates.last().totalSegments)
        assertEquals(100, updates.last().percent)
    }

    @Test
    fun `segmented download rejects assembled file when whole-file sha256 disagrees with manifest`() {
        val (rel, chunks) = segmentedRelease(chunkSize = 100_000, wholeSha256 = "ef".repeat(32))
        for (i in chunks.indices) {
            serveSegment(rel.segments[i], chunks[i], rel.sizeBytes, rel.sha256)
        }
        val target = File(dir, "bad-whole.apk")

        val e = assertThrows(ApkVerificationException::class.java) {
            runBlocking { downloader().download(rel, target) }
        }

        assertTrue(e.message!!.contains("sha256"))
        assertFalse(target.exists())
    }

    @Test
    fun `segmented download restarts cleanly when a new release lands mid-download`() {
        val oldBytes = ByteArray(150_000) { (it % 199).toByte() }
        val newBytes = ByteArray(160_000) { ((it * 7) % 233).toByte() }
        val (oldRelease, oldChunks) = segmentedRelease(bytes = oldBytes, chunkSize = 80_000, version = "2027.101.100000", versionCode = 10)
        val (newRelease, newChunks) = segmentedRelease(bytes = newBytes, chunkSize = 80_000, version = "2027.101.200000", versionCode = 11)

        // Old segment 0 succeeds, then old segment 1 receives HTTP 200 (If-Range mismatch -> new version).
        serveSegment(oldRelease.segments[0], oldChunks[0], oldRelease.sizeBytes, oldRelease.sha256)
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("ETag", "\"${newRelease.sha256}\"")
                .body(Buffer().write(newBytes))
                .build(),
        )
        // Refreshed new release segments succeed.
        for (i in newChunks.indices) {
            serveSegment(newRelease.segments[i], newChunks[i], newRelease.sizeBytes, newRelease.sha256)
        }

        var refreshed = 0
        val file = runBlocking {
            downloader(refreshManifest = {
                refreshed++
                newRelease
            }).download(oldRelease, File(dir, "restarted.apk"))
        }

        assertEquals(1, refreshed)
        assertArrayEquals(newBytes, file.readBytes())
    }
}
