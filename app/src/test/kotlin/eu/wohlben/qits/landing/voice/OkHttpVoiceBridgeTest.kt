package eu.wohlben.qits.landing.voice

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OkHttpVoiceBridgeTest {

    @Test
    fun `terminal control sends data command without resize and closes with 1000`() = runBlocking {
        val receivedTexts = CopyOnWriteArrayList<String>()
        var closedCode = -1
        val closedLatch = CountDownLatch(1)

        val server = MockWebServer().apply {
            enqueue(
                MockResponse.Builder()
                    .webSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                // Emit scrollback text frame like qits-workspace-godaemon does on attach.
                                webSocket.send("""{"type":"output","data":"scrollback\r\n"}""")
                            }

                            override fun onMessage(webSocket: WebSocket, text: String) {
                                receivedTexts += text
                            }

                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                                closedCode = code
                                webSocket.close(1000, "ack")
                                closedLatch.countDown()
                            }

                            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                                closedCode = code
                                closedLatch.countDown()
                            }
                        },
                    )
                    .build(),
            )
            start()
        }

        try {
            val wsClient = voiceWebSocketClient(OkHttpClient())
            assertEquals(0, wsClient.readTimeoutMillis)

            val control = OkHttpVoiceTerminalControl(wsClient, "${server.url("/")}".toHttpUrl())
            val ok = control.sendCommand("agent-42", "/voice live\r")
            assertTrue(ok)
            assertTrue(closedLatch.await(5, TimeUnit.SECONDS))

            val req = server.takeRequest()
            assertEquals("/workspaces/agent/agent-42/terminal", req.url.encodedPath)
            assertEquals(1, receivedTexts.size)
            assertEquals("""{"type":"data","data":"/voice live\r"}""", receivedTexts.single())
            assertFalse(receivedTexts.any { it.contains("resize") })
            assertEquals(1000, closedCode)
        } finally {
            server.close()
        }
    }
}
