package eu.wohlben.qits.landing

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * TRIAL of qits-5870, never to be released. The web app, the idp and a stream behind one or more doors. A
 * door is a port, and every request is noted with the door it came through. The door "direct" is the port the
 * pages' own addresses name; the others stand for the tunnel's proxy and take CONNECT and absolute addresses.
 * So a request that goes around the proxy is not lost in a failed lookup: it is answered, and seen.
 */
class TrialSite : AutoCloseable {
    data class Hit(val door: String, val host: String, val path: String, val cookies: Set<String>)

    val hits = CopyOnWriteArrayList<Hit>()

    /** What sw.js says it is; another one is a new version of the web app. */
    @Volatile
    var version = "1"

    inner class Door(private val name: String, on: Int = 0) : AutoCloseable {
        private val server = ServerSocket(on, 50, LOOPBACK)
        private val sockets = CopyOnWriteArrayList<Socket>()
        val port: Int = server.localPort

        init {
            thread(isDaemon = true, name = "trial-$name") {
                quietly {
                    while (true) {
                        val socket = server.accept()
                        sockets += socket
                        thread(isDaemon = true) { quietly { socket.use { serve(it, name) } } }
                    }
                }
            }
        }

        /** As the tunnel's stop: the port and every connection. */
        override fun close() {
            server.close()
            sockets.forEach { quietly { it.close() } }
        }
    }

    private val direct = Door(DIRECT)
    val port: Int = direct.port
    val idp = "http://idp.qits.localhost:$port"
    val web = "http://qits.localhost:$port"

    fun direct(): Int = hits.count { it.door == DIRECT }

    override fun close() = direct.close()

    private fun serve(socket: Socket, door: String) {
        val input = BufferedInputStream(socket.getInputStream())
        while (true) {
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val (method, target) = lines[0].split(" ")
            if (method == "CONNECT") {
                socket.write("HTTP/1.1 200 Connected\r\n\r\n")
                continue
            }
            val headers = lines.drop(1).filter { ':' in it }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            repeat(headers["content-length"]?.toInt() ?: 0) { input.read() }
            val path = if (target.startsWith("http://")) "/" + target.removePrefix("http://").substringAfter('/', "") else target
            val cookies = headers["cookie"].orEmpty().split(';').map { it.trim().substringBefore('=') }.filter { it.isNotEmpty() }.toSet()
            hits += Hit(door, headers["host"].orEmpty().substringBefore(':'), path, cookies)
            when (path.substringBefore('?')) {
                "/ws" -> return webSocket(socket, input, headers["sec-websocket-key"].orEmpty())
                "/stream" -> return stream(socket)
                "/idp/authorize" -> socket.answer(
                    "303 See Other",
                    "",
                    // As the idp's cookies.go: the session for the whole of qits.<domain>, the remembered device for the idp alone.
                    "Set-Cookie: session=x; Path=/; Domain=qits.localhost; Max-Age=43200; HttpOnly; SameSite=Lax",
                    "Set-Cookie: session-secure=x; Path=/; Domain=qits.localhost; Max-Age=43200; HttpOnly; SameSite=Lax; Secure",
                    "Set-Cookie: device=x; Path=/; Max-Age=86400; HttpOnly; SameSite=Lax",
                    "Location: http://127.0.0.1/qits-android/callback?code=c&state=s",
                )
                "/idp/api/auth/resume" -> socket.answer(
                    "200 OK", cookies.sorted().joinToString("+"),
                    "Access-Control-Allow-Origin: $web", "Access-Control-Allow-Credentials: true",
                )
                "/sw.js" -> socket.answer("200 OK", worker(version), "Content-Type: text/javascript")
                "/" -> socket.answer("200 OK", PAGE.replace("PORT", "$port"), "Content-Type: text/html")
                "/empty" -> socket.answer("200 OK", "<!doctype html><script>window.T={a:{}}</script>", "Content-Type: text/html")
                "/from-sw" -> socket.answer("200 OK", "no-worker")
                else -> socket.answer("200 OK", "net")
            }
        }
    }

    private fun Socket.write(text: String) = getOutputStream().run {
        write(text.toByteArray())
        flush()
    }

    private fun Socket.answer(status: String, body: String, vararg headers: String) = write(
        "HTTP/1.1 $status\r\nCache-Control: no-store\r\nContent-Length: ${body.toByteArray().size}\r\n" +
            headers.joinToString("") { "$it\r\n" } + "\r\n" + body,
    )

    private fun stream(socket: Socket) {
        socket.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
        while (true) {
            socket.write("data: tick\n\n")
            Thread.sleep(300)
        }
    }

    private fun webSocket(socket: Socket, input: InputStream, key: String) {
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest("${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".toByteArray()),
        )
        socket.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n")
        while (input.read() >= 0) Unit
    }

    private fun readHead(input: InputStream): String? {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val next = input.read()
            if (next < 0) return null
            head.append(next.toChar())
        }
        return head.removeSuffix("\r\n\r\n").toString()
    }

    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            // A side hung up.
        }
    }

    companion object {
        const val DIRECT = "direct"
        private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        /** /sw-install and /sw-net are asked by the worker alone. It leaves the stream alone, as the web app's does. */
        private fun worker(version: String) = """
            const V = '$version';
            self.addEventListener('install', (e) => {
              self.skipWaiting();
              e.waitUntil(fetch('/sw-install?v=' + V, {cache: 'no-store'})
                .then(() => caches.open('trial')).then((c) => c.put('/kept', new Response(V))));
            });
            self.addEventListener('activate', (e) => e.waitUntil(self.clients.claim()));
            self.addEventListener('fetch', (e) => {
              if (new URL(e.request.url).pathname === '/from-sw')
                e.respondWith(fetch('/sw-net?v=' + V, {cache: 'no-store'}).then((r) => r.text()).then((t) => new Response('worker-' + V + '-' + t)));
            });
        """.trimIndent()

        /** Reconnects by itself, as the web app does; T is what the test reads. */
        private val PAGE = """
            <!doctype html><title>trial</title><script>
            window.T = {a: {}, born: String(Math.random()), seen: [document.visibilityState], streams: 0, ticks: 0, sockets: 0, failed: 0};
            document.addEventListener('visibilitychange', () => T.seen.push(document.visibilityState));
            localStorage.setItem('kept', 'x');
            const wait = (ms) => new Promise((r) => setTimeout(r, ms));
            async function stream() {
              for (;;) {
                try {
                  const reader = (await fetch('/stream', {cache: 'no-store'})).body.getReader();
                  T.streams++;
                  while (!(await reader.read()).done) T.ticks++;
                } catch (e) { T.failed++; }
                await wait(500);
              }
            }
            function socket() {
              const s = new WebSocket('ws://workspaces.qits.localhost:PORT/ws');
              s.onopen = () => T.sockets++;
              s.onclose = () => setTimeout(socket, 500);
            }
            stream(); socket();
            navigator.serviceWorker.register('/sw.js', {updateViaCache: 'none'});
            </script>
        """.trimIndent()
    }
}
