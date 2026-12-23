package eu.wohlben.qits.landing

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * The tunnel core's HTTP proxy as the app meets it: on 127.0.0.1, answering `CONNECT host:443` with
 * a 200 and then passing bytes. Every host is [target], the port the fake services listen on.
 */
class ConnectProxy(private val target: Int) : AutoCloseable {
    private val server = ServerSocket(0, 50, LOOPBACK)
    private val sockets = CopyOnWriteArrayList<Socket>()
    val port: Int get() = server.localPort

    /** The edge does not answer: a CONNECT ends as in the core whose dial ran out of time. */
    @Volatile
    var silent = false

    init {
        thread(isDaemon = true, name = "connect-proxy") {
            quietly { while (true) server.accept().let { client -> thread(isDaemon = true) { serve(client) } } }
        }
    }

    private fun serve(client: Socket) = quietly {
        sockets += client
        client.use {
            val head = readHead(client.getInputStream())
            if (!head.startsWith("CONNECT ")) {
                client.getOutputStream().write("HTTP/1.1 405 Only CONNECT\r\nContent-Length: 0\r\n\r\n".toByteArray())
                return@use
            }
            if (silent) {
                client.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray())
                return@use
            }
            Socket(LOOPBACK, target).use { service ->
                sockets += service
                client.getOutputStream().write("HTTP/1.1 200 Connected\r\n\r\n".toByteArray())
                val back = thread(isDaemon = true) {
                    quietly { service.getInputStream().copyTo(client.getOutputStream(), 1024) }
                    quietly { client.shutdownOutput() }
                }
                quietly { client.getInputStream().copyTo(service.getOutputStream(), 1024) }
                quietly { service.shutdownOutput() }
                back.join()
            }
        }
    }

    private fun readHead(input: InputStream): String {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val next = input.read()
            if (next < 0) break
            head.append(next.toChar())
        }
        return head.toString()
    }

    /** Ends the open connections, as a tunnel that goes down does. */
    fun hangUp() = sockets.forEach { quietly { it.close() } }

    override fun close() {
        server.close()
        hangUp()
    }

    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            // A side hung up.
        }
    }

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
