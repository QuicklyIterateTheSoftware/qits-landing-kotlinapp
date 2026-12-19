package eu.wohlben.qits.landing

import android.app.Application
import android.util.Log
import androidx.lifecycle.ProcessLifecycleOwner
import eu.wohlben.qits.landing.tunnel.GomobileTunnelCore
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.tunnel.TunnelCredentialsSource
import eu.wohlben.qits.landing.tunnel.TunnelHttp
import eu.wohlben.qits.landing.update.ApkDownloader
import eu.wohlben.qits.landing.update.ApkStore
import eu.wohlben.qits.landing.update.SelfUpdate
import eu.wohlben.qits.landing.update.SystemApkInstaller
import eu.wohlben.qits.landing.update.UpdateChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File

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

    /** The "install unknown apps" setting and the PackageInstaller session. */
    lateinit var installer: SystemApkInstaller
        private set

    /** The self-update from the public apk store, read directly, never through the tunnel. */
    lateinit var selfUpdate: SelfUpdate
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

        val info = AppInfo.current
        val direct = ApkStore.directClient()
        installer = SystemApkInstaller(this)
        selfUpdate = SelfUpdate(
            checker = UpdateChecker(direct, ApkStore.latestJsonUrl(info.domain), info.versionCode),
            downloader = ApkDownloader(direct),
            installer = installer,
            downloads = File(cacheDir, "updates"),
            scope = scope,
            log = log,
        )
    }

    private companion object {
        const val TAG = "qits"
    }
}
