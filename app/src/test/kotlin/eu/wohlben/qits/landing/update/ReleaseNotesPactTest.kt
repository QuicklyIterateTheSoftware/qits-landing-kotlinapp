package eu.wohlben.qits.landing.update

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.PactDslJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.V4Pact
import au.com.dius.pact.core.model.annotations.Pact
import eu.wohlben.qits.landing.enroll.CONSUMER
import eu.wohlben.qits.landing.enroll.referencing
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * The Release notes dialog's calls on qits-artifacts (`listDocsVersions` and `getDocsFile` under
 * `@changelog/<repo>`), written to `pacts/qits-landing-kotlinapp_qits-artifacts-goservice.json`.
 * States and answers are the provider's golden masters:
 * `a-repository-with-published-changelogs/listDocsVersions.json`,
 * `a-repository-with-published-changelogs/getDocsFile.md`, and
 * `a-repository-with-no-changelog` (`listDocsVersions` 404).
 */
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = ReleaseNotesPactTest.PROVIDER, pactVersion = PactSpecVersion.V4)
class ReleaseNotesPactTest {
    companion object {
        const val PROVIDER = "qits-artifacts-goservice"
        const val PUBLISHED_STATE = "a repository with published changelogs"
        const val EMPTY_STATE = "a repository with no changelog"
        const val REPO = "contract-repository"
        const val VERSION = "2100.1.0"
        private val PARAMS = mapOf("repository" to REPO, "version" to VERSION)
        private val TRIGGER = mapOf("kind" to "ui", "interaction" to "release-notes", "route" to "home")
        private const val CHANGELOG_BODY = "# Changelog\n\n## $VERSION\n\n- A contract entry.\n"
    }

    private fun client(server: MockServer) =
        ReleaseNotesClient(OkHttpClient(), "${server.getUrl()}/".toHttpUrl(), repo = REPO)

    @Pact(consumer = CONSUMER)
    fun listPublishedChangelogs(builder: PactDslWithProvider): V4Pact = builder
        .given(PUBLISHED_STATE, PARAMS)
        .uponReceiving("the published changelog versions: listDocsVersions")
        .method("GET")
        .pathFromProviderState(
            "/artifacts/docs/docs/@changelog/\${repository}",
            "/artifacts/docs/docs/@changelog/$REPO",
        )
        .willRespondWith()
        .status(200)
        .matchHeader("Content-Type", "application/json.*", "application/json")
        .body(
            PactDslJsonBody()
                .minArrayLike("versions", 1)
                .stringType("version", VERSION)
                .stringType("publishedAt", "2026-01-01T00:00:00Z")
                .closeObject()!!
                .closeArray()!!,
        )
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "listDocsVersions", TRIGGER)

    @Test
    @PactTestFor(pactMethod = "listPublishedChangelogs")
    fun `lists published changelog versions`(server: MockServer) = runBlocking {
        val outcome = assertInstanceOf(
            ReleaseNotesClient.ListOutcome.Ok::class.java,
            client(server).listVersions(),
        )

        assertEquals(listOf(VERSION), outcome.versions.map { it.version })
    }

    @Pact(consumer = CONSUMER)
    fun listNoChangelog(builder: PactDslWithProvider): V4Pact = builder
        .given(EMPTY_STATE, PARAMS)
        .uponReceiving("a repository with no published changelogs: listDocsVersions")
        .method("GET")
        .pathFromProviderState(
            "/artifacts/docs/docs/@changelog/\${repository}",
            "/artifacts/docs/docs/@changelog/$REPO",
        )
        .willRespondWith()
        .status(404)
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "listDocsVersions", TRIGGER)

    @Test
    @PactTestFor(pactMethod = "listNoChangelog")
    fun `treats 404 changelog listing as empty`(server: MockServer) = runBlocking {
        assertEquals(ReleaseNotesResult.Empty, client(server).fetch(null, VERSION))
    }

    @Pact(consumer = CONSUMER)
    fun getChangelogMarkdown(builder: PactDslWithProvider): V4Pact = builder
        .given(PUBLISHED_STATE, PARAMS)
        .uponReceiving("one version's release notes: getDocsFile")
        .method("GET")
        .pathFromProviderState(
            "/artifacts/docs/docs/@changelog/\${repository}/-/\${version}/CHANGELOG.md",
            "/artifacts/docs/docs/@changelog/$REPO/-/$VERSION/CHANGELOG.md",
        )
        .willRespondWith()
        .status(200)
        .body(CHANGELOG_BODY, "text/markdown; charset=utf-8")
        .matchHeader("Content-Type", "text/markdown.*", "text/markdown; charset=utf-8")
        .toPact(V4Pact::class.java)
        .referencing(PROVIDER, "getDocsFile", TRIGGER)

    @Test
    @PactTestFor(pactMethod = "getChangelogMarkdown")
    fun `reads a version's CHANGELOG markdown`(server: MockServer) = runBlocking {
        val outcome = assertInstanceOf(
            ReleaseNotesClient.FileOutcome.Ok::class.java,
            client(server).fetchVersion(VERSION),
        )

        assertTrue(outcome.markdown.contains("A contract entry."))
    }
}
