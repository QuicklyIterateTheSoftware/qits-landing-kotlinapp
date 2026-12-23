package eu.wohlben.qits.landing.panes

import eu.wohlben.qits.landing.FakeEstate
import eu.wohlben.qits.landing.work.WorkFilter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import eu.wohlben.qits.landing.api.ApiResult
import eu.wohlben.qits.landing.auth.SessionState
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.time.Duration.Companion.seconds

/** The panes over the app's own client: through the (fake) tunnel's proxy, TLS and the bearer. */
class PanesTest {
    @TempDir
    lateinit var dir: File

    private lateinit var estate: FakeEstate
    private val panes get() = estate.panes
    private val key = RequestKey("p-1", "demo-rr-2")

    @BeforeEach
    fun setUp() {
        estate = FakeEstate(dir)
        estate.tunnel.onStart(NoOwner)
    }

    @AfterEach
    fun tearDown() = estate.close()

    private fun <T> StateFlow<T>.await(wanted: (T) -> Boolean): T = runBlocking { withTimeout(5.seconds) { first(wanted) } }

    private fun <T> StateFlow<Loaded<T>>.settled(): Loaded<T> = await { !it.loading && (it.value != null || it.error != null) }

    private fun <T> StateFlow<Loaded<T>>.value(): T = settled().value!!

    @Test
    fun `the board is the project's active work, asked with the person's bearer`() {
        panes.loadBoard("p-1")

        assertEquals(listOf("demo-1", "demo-2", "demo-4", "demo-5"), panes.board.value().map { it.qualifiedId })
        val call = estate.calls.single { it.host == "projects.qits.example.test" }
        assertEquals("active=true", call.query)
        assertEquals("Bearer access-1", call.bearer)
    }

    @Test
    fun `a project is chosen by slug, else the first one`() {
        panes.loadProjects()
        val listed = panes.projects.value()

        assertEquals("demo", panes.selected(listed, null)?.slug)
        assertEquals("demo", panes.selected(listed, "gone")?.slug)
        panes.choose(listed[1])
        assertEquals("other", panes.selected(listed, panes.slug.value)?.slug)
        assertEquals("other", estate.choice.slug)
    }

    @Test
    fun `the filter is remembered, and choosing one reads nothing`() {
        assertEquals(WorkFilter.IN_PROGRESS, panes.workFilter.value)

        panes.filterWork(WorkFilter.READY)

        assertEquals(WorkFilter.READY, panes.workFilter.value)
        assertEquals(WorkFilter.READY, estate.choice.workFilter)
        assertEquals(0, estate.calls.size)
    }

    @Test
    fun `a comment joins the thread`() {
        panes.openItem("demo-4")
        assertEquals(listOf(null, "demo-1"), panes.item.value().comments.map { it.authorAgentOf })

        panes.comment("demo-4", "  Seen here too. ")

        panes.commenting.await { it == WriteState.Done }
        assertEquals("Seen here too.", panes.item.value().comments.last().body)
        assertEquals("""{"body":"Seen here too."}""", estate.calls.last().body)
    }

    @Test
    fun `a refused comment says why and changes nothing`() {
        panes.openItem("demo-4")
        panes.item.settled()
        estate.overrides["POST ${FakeEstate.ITEM}/comments"] = 403 to """{"message":"Not yours."}"""

        panes.comment("demo-4", "Hello")

        assertEquals(
            WriteState.Failed(PaneError.Refused(403, "Not yours.")),
            panes.commenting.await { it is WriteState.Failed },
        )
        assertEquals(2, panes.item.value().comments.size)
    }

    @Test
    fun `every open request is listed, the ones that wait for an approval first`() {
        panes.loadRequests("p-1")

        val listed = panes.requests.value()
        assertEquals(listOf("demo-rr-2", "demo-rr-1", "demo-rr-3"), listed.map { it.qualifiedId })
        assertEquals(listOf("demo-rr-3"), listed.filter { it.hasFailed }.map { it.qualifiedId })
        assertEquals("build/build and test", listed[1].now)
    }

    @Test
    fun `a request without an approval gate offers no Approve`() {
        panes.openRequest(RequestKey("p-1", "demo-rr-1"))

        val detail = panes.request.value()
        assertEquals(FakeEstate.FOLD, detail.request.mergedSha)
        assertNull(detail.approvable)
    }

    @Test
    fun `an approval names the fold the person read`() {
        panes.openRequest(key)
        val detail = panes.request.value()
        assertEquals(FakeEstate.FOLD, detail.approvable)
        assertEquals(listOf("docs/ranges.md", "src/export.go"), detail.changes.files.map { it.path })

        panes.approve(key, detail.request, detail.approvable!!)

        panes.approving.await { it == WriteState.Done }
        val after = panes.request.value()
        assertEquals("APPROVED", after.request.approvalState)
        assertNull(after.approvable)
        assertEquals("""{"mergedSha":"${FakeEstate.FOLD}"}""", estate.calls.single { it.path.endsWith("/approve") }.body)
    }

    @Test
    fun `a request that moved on is refused, read again and not approved`() {
        panes.openRequest(key)
        val read = panes.request.value()
        estate.fold = FakeEstate.MOVED_FOLD

        panes.approve(key, read.request, read.approvable!!)

        assertTrue(panes.approving.await { it is WriteState.Failed }.toString().contains("moved to another fold"))
        assertEquals(FakeEstate.MOVED_FOLD, panes.request.await { it.value?.request?.mergedSha == FakeEstate.MOVED_FOLD }.value?.approvable)
        assertEquals(1, estate.count("POST ${FakeEstate.REQUEST}/approve"))
    }

    @Test
    fun `Approve is offered only to who may, on the fold whose files are shown`() {
        val eligibility = "GET ${FakeEstate.REQUEST}/approval-eligibility"
        estate.overrides[eligibility] = 200 to """{"eligibility":{"eligibleRequirementIds":[]}}"""
        panes.openRequest(key)
        assertNull(panes.request.value().approvable)

        // Not known: offered, and qits-release decides.
        estate.overrides[eligibility] = 500 to "{}"
        panes.openRequest(RequestKey("p-1", "demo-rr-2"))
        assertEquals(FakeEstate.FOLD, panes.request.value().approvable)

        estate.overrides["GET ${FakeEstate.REQUEST}/changes"] = 200 to """{"mergedSha":"${FakeEstate.MOVED_FOLD}","files":[]}"""
        panes.openRequest(RequestKey("p-1", "demo-rr-2"))
        assertNull(panes.request.value().approvable)
    }

    @Test
    fun `a failed refresh keeps what is shown and says so`() {
        panes.loadBoard("p-1")
        panes.board.settled()
        estate.overrides["GET ${FakeEstate.PROJECTS}/p-1/work"] = 503 to "<html>"

        panes.loadBoard("p-1")

        val after = panes.board.settled()
        assertEquals(PaneError.Refused(503, null), after.error)
        assertEquals(4, after.value?.size)
    }

    @Test
    fun `a session that ended is not an error on the pane`() {
        estate.session.signOut()
        panes.loadBoard("p-1")

        assertEquals(Loaded<Nothing>(), panes.board.await { !it.loading })
        assertEquals(SessionState.SignedOut(), estate.session.state.value)
        assertEquals(0, estate.calls.size)
    }

    @Test
    fun `an answer for what was open before never shows`() {
        val answers = mapOf("old" to CompletableDeferred<ApiResult<String>>(), "new" to CompletableDeferred())
        val loader = Loader<String, String>(CoroutineScope(Dispatchers.Default)) { answers.getValue(it).await() }
        loader.load("old")
        loader.load("new")
        answers.getValue("new").complete(ApiResult.Ok("new"))
        answers.getValue("old").complete(ApiResult.Ok("old"))

        assertEquals("new", loader.state.settled().value)
        loader.clear()
        assertEquals(Loaded<String>(), loader.state.value)
    }

    private object NoOwner : androidx.lifecycle.LifecycleOwner {
        override val lifecycle: androidx.lifecycle.Lifecycle get() = error("unused")
    }
}
