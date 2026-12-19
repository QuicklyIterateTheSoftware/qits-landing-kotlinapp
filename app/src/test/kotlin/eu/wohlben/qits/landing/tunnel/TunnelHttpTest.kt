package eu.wohlben.qits.landing.tunnel

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The proxied client against a MockWebServer standing in for the tunnel core's HTTP proxy: a
 * request through an HTTP proxy carries the absolute URL, so the server sees where it was going.
 */
class TunnelHttpTest {
    private val proxy = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var core: FakeTunnelCore
    private lateinit var controller: TunnelController
    private lateinit var client: OkHttpClient

    @BeforeEach
    fun setUp() {
        proxy.start()
        core = FakeTunnelCore(port = proxy.port)
        controller = TunnelController(core, { TunnelCredentials("{}", "k") }, scope)
        client = TunnelHttp.client(controller)
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        proxy.close()
    }

    private fun foreground() = controller.onStart(NoOwner)

    @Test
    fun `a call made before the tunnel is up waits for it and goes through its proxy`() {
        proxy.enqueue(MockResponse.Builder().code(200).body("pong").build())
        val response = CompletableFuture.supplyAsync {
            client.newCall(Request.Builder().url("http://projects.qits.example.invalid/ping").build()).execute()
                .use { it.body.string() }
        }

        Thread.sleep(300)
        assertTrue(!response.isDone, "the call waits while the tunnel is down")
        assertEquals(0, proxy.requestCount)

        foreground()

        assertEquals("pong", response.get(5, TimeUnit.SECONDS))
        val recorded = proxy.takeRequest(1, TimeUnit.SECONDS)
        assertNotNull(recorded)
        assertEquals("http://projects.qits.example.invalid/ping", recorded!!.target)
    }

    @Test
    fun `a websocket goes through the tunnel's proxy too`() {
        foreground()
        proxy.enqueue(MockResponse.Builder().code(404).build())
        val failed = CountDownLatch(1)

        client.newWebSocket(
            Request.Builder().url("ws://events.qits.example.invalid/events").build(),
            object : WebSocketListener() {
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = failed.countDown()
            },
        )

        assertTrue(failed.await(5, TimeUnit.SECONDS))
        val recorded = proxy.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("http://events.qits.example.invalid/events", recorded.target)
        assertEquals("websocket", recorded.headers["Upgrade"])
    }

    @Test
    fun `a call fails with TunnelUnavailableException when the wait gives up`() {
        val gaveUp = TunnelHttp.client(OkHttpClient(), port = { null }, awaitPort = { null })

        assertThrows(TunnelUnavailableException::class.java) {
            gaveUp.newCall(Request.Builder().url("http://projects.qits.example.invalid/ping").build()).execute()
        }
        assertEquals(0, proxy.requestCount)
    }

    @Test
    fun `a tunnel that went down after the wait leaves nothing to connect to`() {
        val raced = TunnelHttp.client(OkHttpClient(), port = { null }, awaitPort = { 1 })

        assertThrows(UnknownHostException::class.java) {
            raced.newCall(Request.Builder().url("http://projects.qits.example.invalid/ping").build()).execute()
        }
    }

    @Test
    fun `the proxy selector reads the current port on every route`() {
        var port: Int? = 41000
        val selector = TunnelProxySelector { port }
        val uri = URI("https://qits.example.invalid/")

        val up = selector.select(uri).single()
        assertEquals(Proxy.Type.HTTP, up.type())
        assertEquals(InetSocketAddress("127.0.0.1", 41000), up.address())

        port = 42000
        assertEquals(42000, (selector.select(uri).single().address() as InetSocketAddress).port)

        port = null
        val down = selector.select(uri).single().address() as InetSocketAddress
        assertTrue(down.isUnresolved)
        assertEquals(TunnelProxySelector.DOWN, down.hostString)
    }

    private object NoOwner : androidx.lifecycle.LifecycleOwner {
        override val lifecycle: androidx.lifecycle.Lifecycle get() = error("unused")
    }
}
