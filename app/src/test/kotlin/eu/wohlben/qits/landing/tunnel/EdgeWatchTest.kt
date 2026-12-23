package eu.wohlben.qits.landing.tunnel

import eu.wohlben.qits.landing.FakeEstate
import eu.wohlben.qits.landing.panes.PaneError
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException

/** When the app may say that the edge no longer answers this phone. */
class EdgeWatchTest {
    @TempDir
    lateinit var dir: File

    private lateinit var estate: FakeEstate

    @BeforeEach
    fun setUp() {
        estate = FakeEstate(dir)
        estate.tunnel.onStart(NoOwner)
    }

    @AfterEach
    fun tearDown() = estate.close()

    /** Reads the projects and waits for the answer: the error, or null when it was answered. */
    private fun read(): PaneError? {
        estate.panes.loadProjects()
        val deadline = System.currentTimeMillis() + 5_000
        while (estate.panes.projects.value.loading) {
            check(System.currentTimeMillis() < deadline) { "no answer within 5 s" }
            Thread.sleep(10)
        }
        return estate.panes.projects.value.error
    }

    @Test
    fun `a call that fails without a handshake means silence, until one is answered`() {
        assertEquals(null, read())
        assertFalse(estate.edge.silent.value)

        estate.dropPeer()
        assertTrue(read() is PaneError.Failed)
        assertTrue(estate.edge.silent.value)

        estate.comeBack()
        assertEquals(null, read())
        assertFalse(estate.edge.silent.value)
    }

    @Test
    fun `a handshake older than three minutes counts as none`() {
        estate.dropPeer()
        estate.core.handshakeUnix = { System.currentTimeMillis() / 1000 - 170 }
        assertTrue(read() is PaneError.Failed)
        assertFalse(estate.edge.silent.value, "the session with the edge may still be good")

        estate.core.handshakeUnix = { System.currentTimeMillis() / 1000 - 181 }
        read()
        assertTrue(estate.edge.silent.value)
    }

    @Test
    fun `a refusal is an answer`() {
        estate.core.handshakeUnix = { 0 }
        estate.overrides["GET ${FakeEstate.PROJECTS}"] = 503 to "{}"

        assertEquals(PaneError.Refused(503, null), read())
        assertFalse(estate.edge.silent.value)
    }

    /** A call that fails after [before] happened to it, without any handshake. */
    private fun failing(before: (Interceptor.Chain) -> Unit) {
        estate.core.handshakeUnix = { 0 }
        val runs = System.currentTimeMillis() + 5_000
        while (estate.tunnel.proxyPort == null) check(System.currentTimeMillis() < runs) { "no tunnel within 5 s" }
        val client = OkHttpClient.Builder().addInterceptor(estate.edge).addInterceptor { chain ->
            before(chain)
            throw IOException("the connection failed")
        }.build()
        assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url("https://projects.qits.example.test/").build()).execute()
        }
    }

    @Test
    fun `a call that the background cut off, or that was cancelled, is not silence`() {
        failing { it.call().cancel() }
        assertFalse(estate.edge.silent.value)
        failing { estate.tunnel.onStop(NoOwner) }
        assertFalse(estate.edge.silent.value)

        estate.tunnel.onStart(NoOwner)
        failing {}
        assertTrue(estate.edge.silent.value)
    }

    @Test
    fun `another enrollment starts anew`() {
        estate.dropPeer()
        read()
        estate.edge.reset()

        assertFalse(estate.edge.silent.value)
    }

    private object NoOwner : androidx.lifecycle.LifecycleOwner {
        override val lifecycle: androidx.lifecycle.Lifecycle get() = error("unused")
    }
}
