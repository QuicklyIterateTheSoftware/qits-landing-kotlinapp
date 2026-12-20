package eu.wohlben.qits.landing.tunnel

import eu.wohlben.qits.tunnel.Tunnel
import eu.wohlben.qits.tunnel.Tunnel_

/**
 * The tunnel core (qits-network-access-tunnel-golib's gomobile `.aar`), behind an interface: the
 * native library cannot load in a JVM unit test, so the tests hand [TunnelController] a fake.
 */
interface TunnelCore {
    /** Brings the tunnel up: blocking, so never on the main thread. Throws when it cannot. */
    fun start(tunnelJson: String, privateKey: String): RunningTunnel
}

/** A tunnel [TunnelCore.start] brought up: a local HTTP proxy on 127.0.0.1:[proxyPort]. */
interface RunningTunnel {
    val proxyPort: Int
    val isRunning: Boolean
    val lastHandshakeUnix: Long
    fun stop()
}

/** The real core: `eu.wohlben.qits.tunnel.Tunnel`. */
class GomobileTunnelCore(log: (String) -> Unit = {}) : TunnelCore {
    init {
        Tunnel.setLogger { message -> log(message) }
    }

    override fun start(tunnelJson: String, privateKey: String): RunningTunnel =
        GomobileTunnel(Tunnel.start(tunnelJson, privateKey))

    private class GomobileTunnel(private val tunnel: Tunnel_) : RunningTunnel {
        override val proxyPort: Int = tunnel.proxyPort().toInt()
        override val isRunning: Boolean get() = tunnel.running()
        override val lastHandshakeUnix: Long get() = tunnel.lastHandshakeUnix()
        override fun stop() = tunnel.stop()
    }
}

/** What the tunnel needs to come up: the peer's tunnel JSON and its WireGuard private key. */
data class TunnelCredentials(val tunnelJson: String, val privateKey: String)

/**
 * Where [TunnelController] reads the credentials on every start. The app's is the enrollment
 * (`EnrollmentStore`); until a phone is enrolled it answers null and the tunnel does not start.
 * Called off the main thread, so it may read storage.
 */
fun interface TunnelCredentialsSource {
    fun current(): TunnelCredentials?

    companion object {
        /** No enrollment yet: the tunnel never starts. */
        val NONE = TunnelCredentialsSource { null }
    }
}
