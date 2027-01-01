package eu.wohlben.qits.landing.update

import eu.wohlben.qits.integrations.android.update.ApkStore
import eu.wohlben.qits.integrations.android.update.UpdateAuthenticationException
import eu.wohlben.qits.integrations.android.update.UpdateCheck
import eu.wohlben.qits.integrations.android.update.UpdateChecker
import eu.wohlben.qits.landing.auth.NotSignedInException
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Interceptor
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

    private val latestUrl get() = server.url("/artifacts/apk/$APK_NAME/latest").toString()

    /**
     * latest.json as qits-artifacts answers it on the inside (its golden master getApkLatestJson),
     * with [versionCode] swapped in and `url` on this server.
     */
    private fun latestJson(versionCode: Int, name: String = APK_NAME, url: String = latestUrl) = """
        {"name":"$name","version":"2026.1219.184746","versionCode":$versionCode,
         "sha256":"225a3c00","sizeBytes":95647784,"certificateSha256":"095ab994",
         "url":"$url","extra":true}
    """.trimIndent()

    private suspend fun check(
        installed: Int,
        body: String,
        code: Int = 200,
        client: OkHttpClient = OkHttpClient(),
    ): UpdateCheck {
        server.enqueue(MockResponse.Builder().code(code).body(body).build())
        val url = server.url("/artifacts/apk/$APK_NAME/latest.json")
        return UpdateChecker(
            client = client,
            latestJson = url,
            appName = APK_NAME,
            installedVersionCode = installed,
            isAuthFailure = { it is NotSignedInException || it is UpdateAuthenticationException },
        ).check()
    }

    @Test
    fun `a newer versionCode is offered`() = runTest {
        val found = check(installed = 508006, body = latestJson(508007))

        val release = assertInstanceOf(UpdateCheck.Available::class.java, found).release
        assertEquals(508007, release.versionCode)
        assertEquals("2026.1219.184746", release.version)
        assertEquals(95647784L, release.sizeBytes)
        assertEquals(latestUrl, release.url)
        assertEquals("/artifacts/apk/$APK_NAME/latest.json", server.takeRequest().url.encodedPath)
    }

    @Test
    fun `segmented latest json parses segment metadata cleanly`() = runTest {
        val sha0 = "a".repeat(64)
        val sha1 = "b".repeat(64)
        val body = """
            {"name":"$APK_NAME","version":"2027.101.194241","versionCode":508008,
             "sha256":"${"c".repeat(64)}","sizeBytes":15000000,"certificateSha256":"095ab994",
             "url":"$latestUrl","segmentSize":10485760,
             "segments":[
               {"index":0,"offset":0,"length":10485760,"sha256":"$sha0"},
               {"index":1,"offset":10485760,"length":4514240,"sha256":"$sha1"}
             ]}
        """.trimIndent()

        val found = check(installed = 508007, body = body)

        val release = assertInstanceOf(UpdateCheck.Available::class.java, found).release
        assertTrue(release.hasValidSegments)
        assertEquals(10_485_760L, release.segmentSize)
        assertEquals(2, release.segments.size)
        assertEquals(sha0, release.segments[0].sha256)
        assertEquals(sha1, release.segments[1].sha256)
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
    fun `a refused bearer asks for a sign-in`() = runTest {
        assertEquals(UpdateCheck.NeedsSignIn, check(installed = 1, body = "401 Unauthorized", code = 401))
    }

    @Test
    fun `no sign-in at all asks for one, and nothing reaches the store`() = runTest {
        val noSession = OkHttpClient.Builder().addInterceptor(Interceptor { throw NotSignedInException() }).build()

        assertEquals(UpdateCheck.NeedsSignIn, check(installed = 1, body = latestJson(9), client = noSession))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a bearer without the role is a failure, not a sign-in`() = runTest {
        val found = check(installed = 1, body = "", code = 403)

        assertTrue(assertInstanceOf(UpdateCheck.Failed::class.java, found).reason.contains("403"))
    }

    @Test
    fun `an APK on another host is never asked with the bearer`() = runTest {
        val found = check(installed = 1, body = latestJson(9, url = "https://elsewhere.example.org/artifacts/apk/$APK_NAME/latest"))

        assertTrue(assertInstanceOf(UpdateCheck.Failed::class.java, found).reason.contains("another host"))
    }

    @Test
    fun `the store's address is qits-artifacts on the inside`() {
        assertEquals(
            "https://registry.qits.wohlben.eu/artifacts/apk/qits-landing-kotlinapp/latest.json",
            ApkStore.latestJsonUrl("wohlben.eu", APK_NAME).toString(),
        )
        assertEquals(java.net.Proxy.NO_PROXY, ApkStore.directClient().proxy)
    }
}
