package eu.wohlben.qits.landing.web

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

class WebSessionTest {
    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope

    private class MemoryPendingStore(initial: Boolean = false) : PendingClearStore {
        private val flag = AtomicBoolean(initial)
        override var pending: Boolean
            get() = flag.get()
            set(value) = flag.set(value)
    }

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    @Test
    fun `online clear posts logout with Cookie and Origin, destroys WebView before local wipe, and clears pending flag`() = runBlocking {
        server.enqueue(MockResponse(code = 204))
        val events = CopyOnWriteArrayList<String>()
        val store = MemoryPendingStore()
        val logoutUrl = server.url("/idp/api/auth/logout")
        val webSession = WebSession(
            logoutUrl = logoutUrl,
            http = OkHttpClient(),
            isTunnelUp = { true },
            pendingStore = store,
            scope = scope,
            readCookies = { "qits_session=abc; qits_device=def" },
            wipeLocal = { events += "wipe" },
            runOnMain = { block ->
                events += "main"
                block()
            },
        )
        webSession.registerWebView { events += "destroy" }

        webSession.clear()
        withTimeout(10.seconds) { webSession.awaitClear() }

        val recorded = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", recorded.method)
        assertEquals("/idp/api/auth/logout", recorded.target)
        assertEquals("", recorded.body?.utf8().orEmpty())
        assertEquals("qits_session=abc; qits_device=def", recorded.headers["Cookie"])
        assertEquals("http://${logoutUrl.host}:${logoutUrl.port}", recorded.headers["Origin"])
        assertEquals(listOf("main", "destroy", "wipe"), events)
        assertFalse(store.pending)
    }

    @Test
    fun `server error on logout still completes local wipe and clears pending flag`() = runBlocking {
        server.enqueue(MockResponse(code = 500, body = "boom"))
        val wiped = AtomicInteger(0)
        val store = MemoryPendingStore()
        val webSession = WebSession(
            logoutUrl = server.url("/idp/api/auth/logout"),
            http = OkHttpClient(),
            isTunnelUp = { true },
            pendingStore = store,
            scope = scope,
            readCookies = { "qits_session=abc" },
            wipeLocal = { wiped.incrementAndGet() },
            runOnMain = { it() },
        )

        webSession.clear()
        withTimeout(10.seconds) { webSession.awaitClear() }

        assertEquals(1, server.requestCount)
        assertEquals(1, wiped.get())
        assertFalse(store.pending)
    }

    @Test
    fun `slow logout server hits 3s timeout and still completes local wipe`() = runBlocking {
        server.enqueue(MockResponse.Builder().code(204).headersDelay(10, TimeUnit.SECONDS).build())
        val wiped = AtomicInteger(0)
        val store = MemoryPendingStore()
        val webSession = WebSession(
            logoutUrl = server.url("/idp/api/auth/logout"),
            http = OkHttpClient(),
            isTunnelUp = { true },
            pendingStore = store,
            scope = scope,
            readCookies = { "qits_session=abc" },
            wipeLocal = { wiped.incrementAndGet() },
            runOnMain = { it() },
        )

        val started = System.nanoTime()
        webSession.clear()
        withTimeout(8.seconds) { webSession.awaitClear() }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertEquals(1, wiped.get())
        assertFalse(store.pending)
        assertTrue(elapsedMs < 7_000, "Expected 3s timeout to bound logout, took ${elapsedMs}ms")
    }

    @Test
    fun `offline clear skips HTTP logout immediately and still completes local wipe`() = runBlocking {
        val wiped = AtomicInteger(0)
        val destroyed = AtomicInteger(0)
        val store = MemoryPendingStore()
        val webSession = WebSession(
            logoutUrl = server.url("/idp/api/auth/logout"),
            http = OkHttpClient(),
            isTunnelUp = { false },
            pendingStore = store,
            scope = scope,
            readCookies = { "qits_session=abc" },
            wipeLocal = { wiped.incrementAndGet() },
            runOnMain = { it() },
        )
        webSession.registerWebView { destroyed.incrementAndGet() }

        webSession.clear()
        withTimeout(5.seconds) { webSession.awaitClear() }

        assertEquals(0, server.requestCount)
        assertEquals(1, destroyed.get())
        assertEquals(1, wiped.get())
        assertFalse(store.pending)
    }

    @Test
    fun `pendingClear persists on interrupted wipe and retries automatically on restart`() = runBlocking {
        val store = MemoryPendingStore()
        val failScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val interrupted = CompletableDeferred<Unit>()
        val first = WebSession(
            logoutUrl = server.url("/idp/api/auth/logout"),
            http = OkHttpClient(),
            isTunnelUp = { false },
            pendingStore = store,
            scope = failScope,
            readCookies = { null },
            wipeLocal = {
                interrupted.complete(Unit)
                throw IllegalStateException("simulated process crash")
            },
            runOnMain = { it() },
        )

        val job = first.clear()
        withTimeout(5.seconds) { interrupted.await() }
        job.join()
        failScope.cancel()

        // Wipe did not finish, so pendingClear MUST still be persisted.
        assertTrue(store.pending)

        // Restarting WebSession with the same store automatically retries the wipe.
        val wiped = AtomicInteger(0)
        val restarted = WebSession(
            logoutUrl = server.url("/idp/api/auth/logout"),
            http = OkHttpClient(),
            isTunnelUp = { false },
            pendingStore = store,
            scope = scope,
            readCookies = { null },
            wipeLocal = { wiped.incrementAndGet() },
            runOnMain = { it() },
        )

        withTimeout(5.seconds) { restarted.awaitClear() }
        assertEquals(1, wiped.get())
        assertFalse(store.pending)
    }

    @Test
    fun `awaitClear suspends until an in-flight wipe completes`() = runBlocking {
        val wipeStarted = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        val store = MemoryPendingStore()
        val webSession = WebSession(
            logoutUrl = server.url("/idp/api/auth/logout"),
            http = OkHttpClient(),
            isTunnelUp = { false },
            pendingStore = store,
            scope = scope,
            readCookies = { null },
            wipeLocal = {
                wipeStarted.complete(Unit)
                allowFinish.await()
            },
            runOnMain = { it() },
        )

        webSession.clear()
        withTimeout(5.seconds) { wipeStarted.await() }

        val waiter = async { webSession.awaitClear() }
        // Still waiting while wipe has not completed.
        assertFalse(waiter.isCompleted)
        assertTrue(store.pending)

        allowFinish.complete(Unit)
        withTimeout(5.seconds) { waiter.await() }
        assertFalse(store.pending)
    }
}
