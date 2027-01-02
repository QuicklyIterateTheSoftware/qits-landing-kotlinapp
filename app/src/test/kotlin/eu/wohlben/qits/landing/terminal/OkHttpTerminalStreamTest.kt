package eu.wohlben.qits.landing.terminal

import eu.wohlben.qits.integrations.android.voice.OkHttpVoiceTerminalControl
import eu.wohlben.qits.integrations.android.voice.voiceWebSocketClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OkHttpTerminalStreamTest {

    @Test
    fun `streams raw UTF-8 terminal output with bearer auth, zero read timeout, zero outbound frames, and coexists with Voice Live`() =
        runBlocking {
            val streamReceivedTexts = CopyOnWriteArrayList<String>()
            val streamReceivedBinaries = CopyOnWriteArrayList<ByteString>()
            val controlReceivedTexts = CopyOnWriteArrayList<String>()
            val streamClosedLatch = CountDownLatch(1)
            val controlClosedLatch = CountDownLatch(1)
            var streamClosedCode = -1

            val server = MockWebServer().apply {
                // 1st WS: native read-only streaming terminal
                enqueue(
                    MockResponse.Builder()
                        .webSocketUpgrade(
                            object : WebSocketListener() {
                                override fun onOpen(webSocket: WebSocket, response: Response) {
                                    // Raw UTF-8 frames (not JSON-wrapped), plus an ignored binary frame.
                                    webSocket.send("\u001b[32mbuild ok\u001b[0m\r\n")
                                    webSocket.send("prompt-watch".encodeUtf8())
                                    webSocket.send("waiting for input…")
                                }

                                override fun onMessage(webSocket: WebSocket, text: String) {
                                    streamReceivedTexts += text
                                }

                                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                                    streamReceivedBinaries += bytes
                                }

                                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                                    streamClosedCode = code
                                    webSocket.close(1000, "bye")
                                    streamClosedLatch.countDown()
                                }

                                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                                    streamClosedCode = code
                                    streamClosedLatch.countDown()
                                }
                            },
                        )
                        .build(),
                )
                // 2nd WS: concurrent Voice Live short-lived terminal control (/voice live\r)
                enqueue(
                    MockResponse.Builder()
                        .webSocketUpgrade(
                            object : WebSocketListener() {
                                override fun onMessage(webSocket: WebSocket, text: String) {
                                    controlReceivedTexts += text
                                }

                                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                                    webSocket.close(1000, "ack")
                                    controlClosedLatch.countDown()
                                }

                                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                                    controlClosedLatch.countDown()
                                }
                            },
                        )
                        .build(),
                )
                start()
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val bearerValue = listOf("Bearer", "test-jwt-123").joinToString(" ")
                val authenticated = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        chain.proceed(
                            chain.request().newBuilder()
                                .header("Authorization", bearerValue)
                                .build(),
                        )
                    }
                    .build()
                val wsClient = voiceWebSocketClient(authenticated)
                assertEquals(0, wsClient.readTimeoutMillis)

                val baseUrl = "${server.url("/")}".toHttpUrl()
                val controller = TerminalStreamController(
                    socketFactory = OkHttpTerminalStreamSocketFactory(wsClient, baseUrl),
                    scope = scope,
                    coalesceMs = 10L,
                )

                controller.attach(TerminalAgentRef("agent-99", "demo-9"))

                // Wait for streamed raw UTF-8 frames to render.
                val deadline = System.currentTimeMillis() + 5_000L
                while (controller.state.value.lines.size < 2 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20)
                }
                assertEquals(TerminalConnectionStatus.Live, controller.state.value.status)
                assertEquals(listOf("build ok", "waiting for input…"), controller.state.value.lines.map { it.plainText })

                // Concurrent Voice Live terminal control works simultaneously without interrupting the stream.
                val voiceControl = OkHttpVoiceTerminalControl(wsClient, baseUrl)
                assertTrue(voiceControl.sendCommand("agent-99", "/voice live\r"))
                assertTrue(controlClosedLatch.await(5, TimeUnit.SECONDS))
                assertEquals(TerminalConnectionStatus.Live, controller.state.value.status)

                // Detach closes stream cleanly with 1000.
                controller.detach()
                assertTrue(streamClosedLatch.await(5, TimeUnit.SECONDS))
                assertEquals(1000, streamClosedCode)

                val req1 = server.takeRequest()
                val req2 = server.takeRequest()
                assertEquals("/workspaces/agent/agent-99/terminal", req1.url.encodedPath)
                assertEquals(bearerValue, req1.headers["Authorization"])
                assertEquals("/workspaces/agent/agent-99/terminal", req2.url.encodedPath)
                assertEquals(bearerValue, req2.headers["Authorization"])

                // CRITICAL PTY sizing safeguard: zero outbound frames (never resize, never data).
                assertTrue(streamReceivedTexts.isEmpty(), "read-only terminal must send ZERO text frames")
                assertTrue(streamReceivedBinaries.isEmpty(), "read-only terminal must send ZERO binary frames")
                assertEquals(listOf("""{"type":"data","data":"/voice live\r"}"""), controlReceivedTexts)
                assertFalse(controlReceivedTexts.any { it.contains("resize") })
            } finally {
                scope.cancel()
                server.close()
            }
        }
}
