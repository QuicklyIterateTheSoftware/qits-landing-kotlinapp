package eu.wohlben.qits.landing.terminal

import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/**
 * OkHttp implementation of [TerminalStreamSocketFactory] targeting
 * `/workspaces/agent/{agentId}/terminal`.
 *
 * Uses [wsClient] (`voiceWebSocketClient(authenticated)`, keeping `BearerInterceptor` and
 * `readTimeout = 0`) and sends ZERO outbound frames — critically never `resize` or `data`.
 */
class OkHttpTerminalStreamSocketFactory(
    private val wsClient: OkHttpClient,
    private val baseUrl: HttpUrl,
) : TerminalStreamSocketFactory {
    override fun connect(agentId: String, listener: TerminalStreamSocketListener): TerminalStreamSocket {
        val url = baseUrl.newBuilder()
            .addPathSegments("workspaces/agent")
            .addPathSegment(agentId)
            .addPathSegment("terminal")
            .build()
        val request = Request.Builder().url(url).build()
        val ws = wsClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    listener.onOpen()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    listener.onText(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    listener.onBinary(bytes.toByteArray())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    listener.onClosing(code, reason)
                    webSocket.close(TerminalStreamController.WS_NORMAL_CLOSE, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    listener.onClosed(code, reason)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    listener.onFailure(response?.code, t.message ?: t.javaClass.simpleName)
                }
            },
        )
        return object : TerminalStreamSocket {
            override fun close(code: Int, reason: String?) {
                ws.close(code, reason)
            }
        }
    }
}
