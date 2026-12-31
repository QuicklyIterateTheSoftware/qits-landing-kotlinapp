package eu.wohlben.qits.landing.voice

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Builds an OkHttp client derived from [authenticated] (keeping `TunnelHttp`, `NoLocalDns`, and
 * `BearerInterceptor`) with `readTimeout = 0` so long-lived audio sockets never time out during
 * silence.
 */
fun voiceWebSocketClient(authenticated: OkHttpClient): OkHttpClient =
    authenticated.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

/** OkHttp implementation of [VoiceAudioSocketFactory] targeting `/workspaces/agent/{agentId}/audio`. */
class OkHttpVoiceAudioSocketFactory(
    private val wsClient: OkHttpClient,
    private val baseUrl: HttpUrl,
) : VoiceAudioSocketFactory {
    override fun connect(agentId: String, listener: VoiceAudioSocketListener): VoiceAudioSocket {
        val url = baseUrl.newBuilder()
            .addPathSegments("workspaces/agent")
            .addPathSegment(agentId)
            .addPathSegment("audio")
            .build()
        val request = Request.Builder().url(url).build()
        val ws = wsClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    listener.onOpen()
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    listener.onBinary(bytes.toByteArray())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    listener.onClosing(code, reason)
                    webSocket.close(VoiceLiveSession.WS_NORMAL_CLOSE, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    listener.onClosed(code, reason)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    listener.onFailure(response?.code, t.message ?: t.javaClass.simpleName)
                }
            },
        )
        return object : VoiceAudioSocket {
            override fun sendBinary(bytes: ByteArray): Boolean = ws.send(bytes.toByteString())
            override fun close(code: Int, reason: String?) {
                ws.close(code, reason)
            }
        }
    }
}

/**
 * Short-lived terminal control socket targeting `/workspaces/agent/{agentId}/terminal`.
 *
 * Intentionally NEVER sends a `resize` frame so `CommandSockets.leaderLocked` sees `sink.used == 0`
 * and never resizes any attached human viewer's PTY. Drains incoming scrollback text frames, sends
 * `{"type":"data","data":"<command>"}`, and closes with `1000`.
 */
class OkHttpVoiceTerminalControl(
    private val wsClient: OkHttpClient,
    private val baseUrl: HttpUrl,
    private val timeoutMs: Long = 10_000L,
) : VoiceTerminalControl {
    override suspend fun sendCommand(agentId: String, command: String): Boolean {
        val url = baseUrl.newBuilder()
            .addPathSegments("workspaces/agent")
            .addPathSegment(agentId)
            .addPathSegment("terminal")
            .build()
        val payload = buildJsonObject {
            put("type", "data")
            put("data", command)
        }.toString()

        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val sent = AtomicBoolean(false)
                val finished = AtomicBoolean(false)
                fun finish(result: Boolean) {
                    if (finished.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(result)
                    }
                }
                val ws = wsClient.newWebSocket(
                    Request.Builder().url(url).build(),
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            val ok = webSocket.send(payload)
                            sent.set(ok)
                            webSocket.close(VoiceLiveSession.WS_NORMAL_CLOSE, "done")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            // Drain scrollback frames without sending resize.
                        }

                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            // Drain binary prompt-watch frames if any.
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(VoiceLiveSession.WS_NORMAL_CLOSE, null)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            finish(sent.get())
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            finish(sent.get())
                        }
                    },
                )
                cont.invokeOnCancellation { ws.cancel() }
            }
        } ?: false
    }
}
