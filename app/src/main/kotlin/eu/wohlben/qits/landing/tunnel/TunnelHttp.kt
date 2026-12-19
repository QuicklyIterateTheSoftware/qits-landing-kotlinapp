package eu.wohlben.qits.landing.tunnel

import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException

/**
 * The one OkHttp client for everything that goes to the estate: every call, websockets included,
 * goes through the tunnel core's HTTP proxy on 127.0.0.1, and waits for the tunnel up to
 * [TunnelController.CALL_WAIT] first. Nothing resolves or connects outside the tunnel: when it is
 * down the proxy is an address that cannot resolve, and the client's [Dns] refuses every name.
 */
object TunnelHttp {
    fun client(controller: TunnelController, base: OkHttpClient = OkHttpClient()): OkHttpClient =
        client(base, port = { controller.proxyPort }, awaitPort = { controller.awaitProxyPortBlocking() })

    internal fun client(base: OkHttpClient, port: () -> Int?, awaitPort: () -> Int?): OkHttpClient =
        base.newBuilder()
            .proxySelector(TunnelProxySelector(port))
            .dns(NoLocalDns)
            .addInterceptor(AwaitTunnelInterceptor(awaitPort))
            .build()
}

/** The tunnel did not come up in time; the call fails without leaving the phone. */
class TunnelUnavailableException(message: String) : IOException(message)

/** Makes each call wait for the tunnel before OkHttp picks a route. */
internal class AwaitTunnelInterceptor(private val awaitPort: () -> Int?) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        awaitPort() ?: throw TunnelUnavailableException(
            "the tunnel did not come up within ${TunnelController.CALL_WAIT.inWholeSeconds} s",
        )
        return chain.proceed(chain.request())
    }
}

/** Answers the tunnel's proxy at its current port, read on every route OkHttp plans. */
internal class TunnelProxySelector(private val port: () -> Int?) : ProxySelector() {
    override fun select(uri: URI?): List<Proxy> {
        val address = port()?.let { InetSocketAddress(LOOPBACK, it) } ?: InetSocketAddress.createUnresolved(DOWN, 1)
        return listOf(Proxy(Proxy.Type.HTTP, address))
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit

    companion object {
        private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        /** The proxy host while the tunnel is down; [NoLocalDns] refuses it. */
        const val DOWN = "tunnel-down.invalid"
    }
}

/**
 * Through an HTTP proxy OkHttp resolves only the proxy's host, and the tunnel's is a literal
 * 127.0.0.1 that needs no lookup. Any lookup at all therefore means the tunnel is down.
 */
internal object NoLocalDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        throw UnknownHostException("$hostname: the tunnel is down, and nothing resolves outside it")
}
