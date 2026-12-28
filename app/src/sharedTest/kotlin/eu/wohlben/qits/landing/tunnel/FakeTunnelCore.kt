package eu.wohlben.qits.landing.tunnel

import java.util.concurrent.atomic.AtomicInteger

/** A [TunnelCore] that brings nothing up: it counts starts and stops, and can be made to fail. */
class FakeTunnelCore(var port: Int = 41000) : TunnelCore {
    val starts = AtomicInteger()
    val stops = AtomicInteger()
    var failWith: Exception? = null
    /** The proxy of the tunnel that JSON describes: [port], unless a test has two ways into the network. */
    var portOf: (String) -> Int = { port }
    var lastCredentials: TunnelCredentials? = null
    var startedOn: Thread? = null
    /** What the running tunnel says of its last handshake; now, unless a test wants a silent edge. */
    @Volatile
    var handshakeUnix: () -> Long = { System.currentTimeMillis() / 1000 }
    val tunnels = mutableListOf<FakeRunningTunnel>()

    override fun start(tunnelJson: String, privateKey: String): RunningTunnel {
        startedOn = Thread.currentThread()
        failWith?.let { throw it }
        starts.incrementAndGet()
        lastCredentials = TunnelCredentials(tunnelJson, privateKey)
        return FakeRunningTunnel(portOf(tunnelJson)).also { tunnels += it }
    }

    inner class FakeRunningTunnel(override val proxyPort: Int) : RunningTunnel {
        @Volatile
        override var isRunning: Boolean = true
        override val lastHandshakeUnix: Long get() = handshakeUnix()

        override fun stop() {
            isRunning = false
            stops.incrementAndGet()
        }
    }
}
