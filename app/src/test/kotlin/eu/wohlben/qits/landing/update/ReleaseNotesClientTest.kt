package eu.wohlben.qits.landing.update

import androidx.compose.ui.graphics.Color
import eu.wohlben.qits.landing.auth.NotSignedInException
import eu.wohlben.qits.landing.ui.MarkdownBlock
import eu.wohlben.qits.landing.ui.parseMarkdownBlocks
import eu.wohlben.qits.landing.ui.renderInlineMarkdown
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException

class ReleaseNotesClientTest {
    private val server = MockWebServer()

    @BeforeEach
    fun setUp() = server.start()

    @AfterEach
    fun tearDown() = server.close()

    private fun client(
        http: OkHttpClient = OkHttpClient(),
        repo: String = APK_NAME,
        maxVersions: Int = ReleaseNotesClient.MAX_VERSIONS,
        maxMarkdownBytes: Int = ReleaseNotesClient.MAX_MARKDOWN_BYTES,
    ) = ReleaseNotesClient(http, server.url("/"), repo, maxVersions, maxMarkdownBytes)

    private fun versionsJson(vararg versions: Pair<String, String?>): String {
        val items = versions.joinToString(",") { (version, publishedAt) ->
            val published = publishedAt?.let { ""","publishedAt":"$it"""" } ?: ""
            """{"name":"@changelog/$APK_NAME","version":"$version","fileCount":1,"totalBytes":120$published}"""
        }
        return """{"name":"@changelog/$APK_NAME","versions":[$items]}"""
    }

    @Test
    fun `url builders target registry qits artifacts changelog paths`() {
        assertEquals(
            "https://registry.qits.wohlben.eu/artifacts/docs/docs/@changelog/qits-landing-kotlinapp",
            ReleaseNotesClient.versionsUrl("wohlben.eu").toString(),
        )
        assertEquals(
            "https://registry.qits.wohlben.eu/artifacts/docs/docs/@changelog/qits-landing-kotlinapp/-/2027.101.1532/CHANGELOG.md",
            ReleaseNotesClient.changelogUrl("wohlben.eu", "2027.101.1532").toString(),
        )
    }

    @Test
    fun `CalVer compares numeric dot-segments rather than lexicographically`() {
        assertTrue(CalVer.parse("2026.919.80759")!! < CalVer.parse("2026.1102.235059")!!)
        assertTrue(CalVer.parse("2027.101.905")!! < CalVer.parse("2027.101.1532")!!)
        assertTrue(CalVer.parse("2026.1231.231739")!! < CalVer.parse("2027.101.1532")!!)
        assertEquals(0, CalVer.parse("2027.101.1532")!!.compareTo(CalVer.parse("2027.101.1532")!!))
        assertNull(CalVer.parse("dev"))
        assertNull(CalVer.parse("qa"))
        assertNull(CalVer.parse("2026"))
        assertNull(CalVer.parse("2026..1"))
        assertNull(CalVer.parse("2026.-1.0"))
        assertNull(CalVer.parse(""))
    }

    @Test
    fun `selectDeltaVersions filters exclusive-from to inclusive-to numerically newest-first and bounds count`() {
        val listed = listOf(
            "2026.919.80759",
            "2026.1102.235059",
            "2026.1231.231739",
            "2027.101.905",
            "2027.101.1532",
            "2027.102.100",
            "non-calver",
        )

        assertEquals(
            listOf("2027.101.1532", "2027.101.905", "2026.1231.231739", "2026.1102.235059"),
            selectDeltaVersions(listed, "2026.919.80759", "2027.101.1532"),
        )
        assertEquals(
            listOf("2027.101.1532", "2027.101.905"),
            selectDeltaVersions(listed, "2026.919.80759", "2027.101.1532", maxVersions = 2),
        )
    }

    @Test
    fun `selectDeltaVersions falls back to newVersion when previousVersion is null, non-CalVer, or not older`() {
        val listed = listOf("2027.101.905", "2027.101.1532", "qa")

        assertEquals(listOf("2027.101.1532"), selectDeltaVersions(listed, null, "2027.101.1532"))
        assertEquals(listOf("2027.101.1532"), selectDeltaVersions(listed, "dev", "2027.101.1532"))
        assertEquals(listOf("qa"), selectDeltaVersions(listed, "2027.101.905", "qa"))
        assertEquals(listOf("2027.101.905"), selectDeltaVersions(listed, "2027.101.1532", "2027.101.905"))
        assertEquals(emptyList<String>(), selectDeltaVersions(listed, null, "2027.102.1"))
    }

    @Test
    fun `fetches multi-version delta newest-first and strips associated tickets footer`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/artifacts/docs/docs/@changelog/$APK_NAME" -> MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json; charset=utf-8")
                    .body(
                        versionsJson(
                            "2026.919.80759" to "2026-09-19T08:07:59Z",
                            "2026.1102.235059" to "2026-11-02T23:50:59Z",
                            "2027.101.905" to "2027-01-01T00:09:05Z",
                            "2027.101.1532" to "2027-01-01T00:15:32Z",
                            "2027.102.100" to "2027-01-02T00:01:00Z",
                        ),
                    )
                    .build()
                "/artifacts/docs/docs/@changelog/$APK_NAME/-/2027.101.1532/CHANGELOG.md" -> MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "text/markdown; charset=utf-8")
                    .body("## Features\n\n- Added release notes dialog\n\nassociated tickets: `qits-6110`\n")
                    .build()
                "/artifacts/docs/docs/@changelog/$APK_NAME/-/2027.101.905/CHANGELOG.md" -> MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "text/markdown; charset=utf-8")
                    .body("## Fixes\n\n- Fixed reconnect\n\nassociated tickets:\n")
                    .build()
                "/artifacts/docs/docs/@changelog/$APK_NAME/-/2026.1102.235059/CHANGELOG.md" -> MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "text/markdown; charset=utf-8")
                    .body("## Maintenance\n\n- Bumped tunnel core\n")
                    .build()
                else -> MockResponse.Builder().code(404).body("not found").build()
            }
        }

        val result = client().fetch("2026.919.80759", "2027.101.1532")

        val loaded = assertInstanceOf(ReleaseNotesResult.Loaded::class.java, result)
        assertEquals(
            listOf("2027.101.1532", "2027.101.905", "2026.1102.235059"),
            loaded.entries.map { it.version },
        )
        assertEquals("## Features\n\n- Added release notes dialog", loaded.entries[0].markdown)
        assertEquals("## Fixes\n\n- Fixed reconnect", loaded.entries[1].markdown)
        assertEquals("## Maintenance\n\n- Bumped tunnel core", loaded.entries[2].markdown)
    }

    @Test
    fun `missing previousVersion fetches only newVersion`() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body(versionsJson("2027.101.905" to null, "2027.101.1532" to null))
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("## Features\n\n- Latest only\n\nassociated tickets: `qits-6110`\n")
                .build(),
        )

        val result = client().fetch(previousVersion = null, newVersion = "2027.101.1532")

        val loaded = assertInstanceOf(ReleaseNotesResult.Loaded::class.java, result)
        assertEquals(listOf("2027.101.1532"), loaded.entries.map { it.version })
        assertEquals("## Features\n\n- Latest only", loaded.entries.single().markdown)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `HTTP 404 on listing yields Empty rather than Failed`() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(404)
                .body("no such docs site: @changelog/$APK_NAME")
                .build(),
        )

        assertEquals(ReleaseNotesResult.Empty, client().fetch("2026.1231.212113", "2027.101.1532"))
    }

    @Test
    fun `partial HTTP 404 on one version CHANGELOG is skipped gracefully`() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body(versionsJson("2027.101.905" to null, "2027.101.1532" to null))
                .build(),
        )
        // Newest (2027.101.1532) returns 404; older (2027.101.905) succeeds.
        server.enqueue(MockResponse.Builder().code(404).body("missing").build())
        server.enqueue(MockResponse.Builder().code(200).body("## Fixes\n\n- Kept entry\n").build())

        val result = client().fetch("2026.1231.212113", "2027.101.1532")

        val loaded = assertInstanceOf(ReleaseNotesResult.Loaded::class.java, result)
        assertEquals(listOf("2027.101.905"), loaded.entries.map { it.version })
    }

    @Test
    fun `all selected versions returning 404 yields Empty`() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body(versionsJson("2027.101.1532" to null))
                .build(),
        )
        server.enqueue(MockResponse.Builder().code(404).body("missing").build())

        assertEquals(ReleaseNotesResult.Empty, client().fetch("2026.1231.212113", "2027.101.1532"))
    }

    @Test
    fun `HTTP 401 or NotSignedInException yields NeedsSignIn`() = runTest {
        server.enqueue(MockResponse.Builder().code(401).body("Unauthorized").build())
        assertEquals(ReleaseNotesResult.NeedsSignIn, client().fetch("2026.1231.212113", "2027.101.1532"))

        val noSession = OkHttpClient.Builder().addInterceptor(Interceptor { throw NotSignedInException() }).build()
        val beforeCount = server.requestCount
        assertEquals(ReleaseNotesResult.NeedsSignIn, client(noSession).fetch("2026.1231.212113", "2027.101.1532"))
        assertEquals(beforeCount, server.requestCount)
    }

    @Test
    fun `HTTP 500, malformed JSON, and IO errors yield Failed`() = runTest {
        server.enqueue(MockResponse.Builder().code(500).body("boom").build())
        val http500 = assertInstanceOf(ReleaseNotesResult.Failed::class.java, client().fetch(null, "2027.101.1532"))
        assertTrue(http500.reason.contains("500"))

        server.enqueue(MockResponse.Builder().code(200).body("<html>not json</html>").build())
        assertInstanceOf(ReleaseNotesResult.Failed::class.java, client().fetch(null, "2027.101.1532"))

        val broken = OkHttpClient.Builder().addInterceptor(Interceptor { throw IOException("tunnel down") }).build()
        val ioFailed = assertInstanceOf(ReleaseNotesResult.Failed::class.java, client(broken).fetch(null, "2027.101.1532"))
        assertTrue(ioFailed.reason.contains("tunnel down"))
    }

    @Test
    fun `caps single-file markdown reads to maxMarkdownBytes`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body(versionsJson("2027.101.1532" to null)).build())
        server.enqueue(MockResponse.Builder().code(200).body("a".repeat(200)).build())

        val result = client(maxMarkdownBytes = 64).fetch(null, "2027.101.1532")

        val loaded = assertInstanceOf(ReleaseNotesResult.Loaded::class.java, result)
        assertTrue(loaded.entries.single().markdown.length <= 66)
        assertTrue(loaded.entries.single().markdown.endsWith("…"))
    }

    @Test
    fun `stripMachineFooter only removes trailing associated tickets line`() {
        assertEquals(
            "## Features\n\n- Something",
            stripMachineFooter("## Features\n\n- Something\r\n\r\nassociated tickets: `qits-1` `qits-2`\r\n"),
        )
        assertEquals(
            "Prose mentioning associated tickets: inside\n\n- Bullet",
            stripMachineFooter("Prose mentioning associated tickets: inside\n\n- Bullet\n"),
        )
    }

    @Test
    fun `sortVersionsNewestFirst deduplicates, sorts numeric CalVer descending, and places non-CalVer last`() {
        val sorted = sortVersionsNewestFirst(
            listOf(
                ReleaseVersionSummary("2026.919.80759", "2026-09-19T08:07:59Z"),
                ReleaseVersionSummary("dev", null),
                ReleaseVersionSummary("2027.101.905", "2027-01-01T00:09:05Z"),
                ReleaseVersionSummary("2027.101.1532", "2027-01-01T00:15:32Z"),
                ReleaseVersionSummary("2027.101.1532", "2027-01-01T00:15:32Z"),
                ReleaseVersionSummary("2026.1102.235059", "2026-11-02T23:50:59Z"),
                ReleaseVersionSummary("qa", null),
            ),
        )

        assertEquals(
            listOf("2027.101.1532", "2027.101.905", "2026.1102.235059", "2026.919.80759", "dev", "qa"),
            sorted.map { it.version },
        )
    }

    @Test
    fun `listAllVersions returns all sorted versions without delta cap and maps 404, 401, and errors`() = runTest {
        val many = (1..60).map { i -> "2027.101.$i" to "2027-01-01T00:00:00Z" }.toTypedArray()
        server.enqueue(MockResponse.Builder().code(200).body(versionsJson(*many)).build())

        val loaded = assertInstanceOf(ReleaseVersionsResult.Loaded::class.java, client().listAllVersions())
        assertEquals(60, loaded.versions.size)
        assertEquals("2027.101.60", loaded.versions.first().version)
        assertEquals("2027.101.1", loaded.versions.last().version)

        server.enqueue(MockResponse.Builder().code(404).body("missing").build())
        assertEquals(ReleaseVersionsResult.Empty, client().listAllVersions())

        server.enqueue(MockResponse.Builder().code(401).body("unauthorized").build())
        assertEquals(ReleaseVersionsResult.NeedsSignIn, client().listAllVersions())

        server.enqueue(MockResponse.Builder().code(500).body("boom").build())
        assertInstanceOf(ReleaseVersionsResult.Failed::class.java, client().listAllVersions())

        server.enqueue(MockResponse.Builder().code(200).body("not-json").build())
        assertInstanceOf(ReleaseVersionsResult.Failed::class.java, client().listAllVersions())

        val broken = OkHttpClient.Builder().addInterceptor(Interceptor { throw IOException("offline") }).build()
        assertInstanceOf(ReleaseVersionsResult.Failed::class.java, client(broken).listAllVersions())
    }

    @Test
    fun `fetchSingleVersion strips machine footer, forwards optional releaseRequestQualifiedId, and maps errors`() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("## Features\n\n- Single entry\n\nassociated tickets: `qits-6138`\n")
                .build(),
        )
        val loaded = assertInstanceOf(
            SingleVersionNotesResult.Loaded::class.java,
            client().fetchSingleVersion("2027.101.1532", "2027-01-01T00:15:32Z", "qits-rr-42"),
        )
        assertEquals("2027.101.1532", loaded.entry.version)
        assertEquals("2027-01-01T00:15:32Z", loaded.entry.publishedAt)
        assertEquals("## Features\n\n- Single entry", loaded.entry.markdown)
        assertEquals("qits-rr-42", loaded.entry.releaseRequestQualifiedId)

        server.enqueue(MockResponse.Builder().code(200).body("- Without rr").build())
        val withoutRr = assertInstanceOf(
            SingleVersionNotesResult.Loaded::class.java,
            client().fetchSingleVersion("2027.101.1532", "2027-01-01T00:15:32Z"),
        )
        assertNull(withoutRr.entry.releaseRequestQualifiedId)

        server.enqueue(MockResponse.Builder().code(404).body("missing").build())
        assertEquals(SingleVersionNotesResult.Empty, client().fetchSingleVersion("2027.101.1532"))

        server.enqueue(MockResponse.Builder().code(401).body("unauthorized").build())
        assertEquals(SingleVersionNotesResult.NeedsSignIn, client().fetchSingleVersion("2027.101.1532"))

        server.enqueue(MockResponse.Builder().code(502).body("bad gateway").build())
        assertInstanceOf(SingleVersionNotesResult.Failed::class.java, client().fetchSingleVersion("2027.101.1532"))

        val broken = OkHttpClient.Builder().addInterceptor(Interceptor { throw IOException("reset") }).build()
        assertInstanceOf(SingleVersionNotesResult.Failed::class.java, client(broken).fetchSingleVersion("2027.101.1532"))
    }

    @Test
    fun `parses optional release request qualified id from metadata in delta and all-releases queries`() = runTest {
        val listBody = """
            {
              "name": "@changelog/$APK_NAME",
              "versions": [
                {
                  "name": "@changelog/$APK_NAME",
                  "version": "2027.101.1532",
                  "publishedAt": "2027-01-01T00:15:32Z",
                  "metadata": {
                    "git.repository.name": "$APK_NAME",
                    "release.request.qualified-id": "  qlaka-rr-35  "
                  }
                },
                {
                  "name": "@changelog/$APK_NAME",
                  "version": "2027.101.905",
                  "publishedAt": "2027-01-01T00:09:05Z",
                  "metadata": {
                    "git.branch.name": "main",
                    "release.request.qualified-id": "   "
                  }
                },
                {
                  "name": "@changelog/$APK_NAME",
                  "version": "2026.1231.212113",
                  "publishedAt": "2026-12-31T21:21:13Z",
                  "metadata": null
                },
                {
                  "name": "@changelog/$APK_NAME",
                  "version": "2026.1102.235059",
                  "publishedAt": "2026-11-02T23:50:59Z"
                }
              ]
            }
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/artifacts/docs/docs/@changelog/$APK_NAME" -> MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json; charset=utf-8")
                    .body(listBody)
                    .build()
                else -> MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "text/markdown; charset=utf-8")
                    .body("- Entry for ${request.url.encodedPath}")
                    .build()
            }
        }

        val all = assertInstanceOf(ReleaseVersionsResult.Loaded::class.java, client().listAllVersions())
        assertEquals(
            listOf(
                "2027.101.1532" to "qlaka-rr-35",
                "2027.101.905" to null,
                "2026.1231.212113" to null,
                "2026.1102.235059" to null,
            ),
            all.versions.map { it.version to it.releaseRequestQualifiedId },
        )

        val delta = assertInstanceOf(
            ReleaseNotesResult.Loaded::class.java,
            client().fetch("2026.1102.235059", "2027.101.1532"),
        )
        assertEquals(
            listOf(
                "2027.101.1532" to "qlaka-rr-35",
                "2027.101.905" to null,
                "2026.1231.212113" to null,
            ),
            delta.entries.map { it.version to it.releaseRequestQualifiedId },
        )
    }

    @Test
    fun `parseMarkdownBlocks and renderInlineMarkdown handle headings, bullets, rules, and spans`() {
        val blocks = parseMarkdownBlocks(
            """
            ## Features

            - Added `Release notes` for **updates**
            * _No other changes._

            ---

            Plain paragraph line.
            """.trimIndent(),
        )

        assertEquals(
            listOf(
                MarkdownBlock.Heading(2, "Features"),
                MarkdownBlock.BulletItem("Added `Release notes` for **updates**", indentLevel = 0),
                MarkdownBlock.BulletItem("_No other changes._", indentLevel = 0),
                MarkdownBlock.Rule,
                MarkdownBlock.Paragraph("Plain paragraph line."),
            ),
            blocks,
        )

        val inline = renderInlineMarkdown("Added `Release notes` for **updates** and _fixes_", Color.Gray)
        assertEquals("Added Release notes for updates and fixes", inline.text)
        assertEquals(3, inline.spanStyles.size)
    }
}
