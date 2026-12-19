package eu.wohlben.qits.landing

import android.app.Application
import android.util.Log
import androidx.lifecycle.ProcessLifecycleOwner
import eu.wohlben.qits.landing.tunnel.GomobileTunnelCore
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.tunnel.TunnelCredentialsSource
import eu.wohlben.qits.landing.tunnel.TunnelHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/** The app's object graph, built once per process. */
class QitsApp : Application() {
    /** The process-wide scope: lives as long as the process, its work runs off the main thread. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The tunnel, bound to the app's focus. Until enrollment (qits-4200) supplies credentials,
     * [TunnelCredentialsSource.NONE] keeps it down.
     */
    lateinit var tunnel: TunnelController
        private set

    /** The one client for the estate: every call goes through the tunnel's proxy. */
    lateinit var http: OkHttpClient
        private set

    override fun onCreate() {
        super.onCreate()
        val log: (String) -> Unit = { Log.i(TAG, it) }
        tunnel = TunnelController(GomobileTunnelCore(log), TunnelCredentialsSource.NONE, scope, log)
        http = TunnelHttp.client(tunnel)
        // Connections to a stopped tunnel's proxy are dead: drop them, the next start has a new port.
        scope.launch {
            tunnel.state.collect { if (it is TunnelController.State.Stopped) http.connectionPool.evictAll() }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(tunnel)
    }

    private companion object {
        const val TAG = "qits"
    }
}
