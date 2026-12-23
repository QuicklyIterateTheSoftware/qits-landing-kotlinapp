package eu.wohlben.qits.landing.tunnel

import java.util.concurrent.atomic.AtomicInteger

/** A [TunnelCore] that brings nothing up: it counts starts and stops, and can be made to fail. */
class FakeTunnelCore(var port: Int = 41000) : TunnelCore {
    val starts = AtomicInteger()
    val stops = AtomicInteger()
    var failWith: Exception? = null
    var lastCredentials: TunnelCredentials? = null
    var startedOn: Thread? = null
    val tunnels = mutableListOf<FakeRunningTunnel>()

    override fun start(tunnelJson: String, privateKey: String): RunningTunnel {
        startedOn = Thread.currentThread()
        failWith?.let { throw it }
        starts.incrementAndGet()
        lastCredentials = TunnelCredentials(tunnelJson, privateKey)
        return FakeRunningTunnel(port).also { tunnels += it }
    }

    inner class FakeRunningTunnel(override val proxyPort: Int) : RunningTunnel {
        @Volatile
        override var isRunning: Boolean = true
        override val lastHandshakeUnix: Long = 0

        override fun stop() {
            isRunning = false
            stops.incrementAndGet()
        }
    }
}
