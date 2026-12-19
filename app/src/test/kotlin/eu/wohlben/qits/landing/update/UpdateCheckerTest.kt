package eu.wohlben.qits.landing.update

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class UpdateCheckerTest {
    private val server = MockWebServer()

    @BeforeEach
    fun setUp() = server.start()

    @AfterEach
    fun tearDown() = server.close()

    /** latest.json as the store answers it today, with [versionCode] swapped in. */
    private fun latestJson(versionCode: Int, name: String = APK_NAME) = """
        {"name":"$name","version":"2026.1219.184746","versionCode":$versionCode,
         "sha256":"225a3c00","sizeBytes":95647784,"certificateSha256":"095ab994",
         "url":"https://public.qits.example.org/artifacts/public/apk/$APK_NAME/latest","extra":true}
    """.trimIndent()

    private suspend fun check(installed: Int, body: String, code: Int = 200): UpdateCheck {
        server.enqueue(MockResponse.Builder().code(code).body(body).build())
        val url = server.url("/artifacts/public/apk/$APK_NAME/latest.json")
        return UpdateChecker(ApkStore.directClient(OkHttpClient()), url, installed).check()
    }

    @Test
    fun `a newer versionCode is offered`() = runTest {
        val found = check(installed = 508006, body = latestJson(508007))

        val release = assertInstanceOf(UpdateCheck.Available::class.java, found).release
        assertEquals(508007, release.versionCode)
        assertEquals("2026.1219.184746", release.version)
        assertEquals(95647784L, release.sizeBytes)
        assertEquals("https://public.qits.example.org/artifacts/public/apk/$APK_NAME/latest", release.url)
        assertEquals("/artifacts/public/apk/$APK_NAME/latest.json", server.takeRequest().url.encodedPath)
    }

    @Test
    fun `the same versionCode is up to date`() = runTest {
        assertInstanceOf(UpdateCheck.UpToDate::class.java, check(installed = 508007, body = latestJson(508007)))
    }

    @Test
    fun `an older versionCode is up to date`() = runTest {
        assertInstanceOf(UpdateCheck.UpToDate::class.java, check(installed = 600000, body = latestJson(508007)))
    }

    @Test
    fun `bad JSON fails the check`() = runTest {
        assertInstanceOf(UpdateCheck.Failed::class.java, check(installed = 1, body = "<html>not json</html>"))
    }

    @Test
    fun `JSON without a versionCode fails the check`() = runTest {
        assertInstanceOf(UpdateCheck.Failed::class.java, check(installed = 1, body = """{"name":"$APK_NAME","version":"x"}"""))
    }

    @Test
    fun `another app's release fails the check`() = runTest {
        assertInstanceOf(UpdateCheck.Failed::class.java, check(installed = 1, body = latestJson(9, name = "qits-other")))
    }

    @Test
    fun `an HTTP error fails the check`() = runTest {
        val found = check(installed = 1, body = "", code = 404)

        assertTrue(assertInstanceOf(UpdateCheck.Failed::class.java, found).reason.contains("404"))
    }

    @Test
    fun `the store's address is the estate's public host`() {
        assertEquals(
            "https://public.qits.wohlben.eu/artifacts/public/apk/qits-landing-kotlinapp/latest.json",
            ApkStore.latestJsonUrl("wohlben.eu").toString(),
        )
        assertEquals(java.net.Proxy.NO_PROXY, ApkStore.directClient().proxy)
    }
}
