package eu.wohlben.qits.landing

import android.app.Application
import android.util.Log
import androidx.lifecycle.ProcessLifecycleOwner
import eu.wohlben.qits.landing.enroll.AndroidKeystoreWrapper
import eu.wohlben.qits.landing.enroll.BearerSource
import eu.wohlben.qits.landing.enroll.Enroller
import eu.wohlben.qits.landing.enroll.EnrollmentStore
import eu.wohlben.qits.landing.enroll.GomobileKeyPairGenerator
import eu.wohlben.qits.landing.enroll.PeerTunnelClient
import eu.wohlben.qits.landing.enroll.RedeemClient
import eu.wohlben.qits.landing.enroll.TunnelRefresher
import eu.wohlben.qits.landing.tunnel.GomobileTunnelCore
import eu.wohlben.qits.landing.tunnel.TunnelController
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
     * The enrollment in app-private storage (`noBackupFilesDir`), its private key sealed by a
     * Keystore key: the tunnel's credentials. Until the phone is enrolled it has none, and the tunnel
     * stays down.
     */
    lateinit var enrollment: EnrollmentStore
        private set

    /** Enrolls the phone with a device token: redeemed directly, never through the tunnel. */
    lateinit var enroller: Enroller
        private set

    /**
     * Refreshes the stored tunnel JSON with network-access's `getPeerTunnel` on every start, once a
     * signed-in bearer exists. Sign-in is qits-4201: until then [BearerSource.NONE] keeps it from
     * calling anything.
     */
    lateinit var tunnelRefresher: TunnelRefresher
        private set

    /** The tunnel, bound to the app's focus, with the [enrollment]'s credentials. */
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
        val info = AppInfo.current
        val direct = ApkStore.directClient()
        enrollment = EnrollmentStore(File(noBackupFilesDir, "enrollment.json"), AndroidKeystoreWrapper(), log)
        tunnel = TunnelController(GomobileTunnelCore(log), enrollment, scope, log)
        http = TunnelHttp.client(tunnel)
        enroller = Enroller(
            keys = GomobileKeyPairGenerator,
            redeem = RedeemClient(direct, RedeemClient.url(info.domain)),
            store = enrollment,
            scope = scope,
            onEnrolled = tunnel::credentialsChanged,
            log = log,
        )
        scope.launch { enroller.restore() }
        tunnelRefresher = TunnelRefresher(
            client = PeerTunnelClient(http, PeerTunnelClient.base(info.domain)),
            store = enrollment,
            bearer = BearerSource.NONE,
            onChanged = tunnel::credentialsChanged,
            log = log,
        )
        scope.launch {
            tunnel.foregrounds.collect { if (it > 0) tunnelRefresher.refresh() }
        }
        // Connections to a stopped tunnel's proxy are dead: drop them, the next start has a new port.
        scope.launch {
            tunnel.state.collect { if (it is TunnelController.State.Stopped) http.connectionPool.evictAll() }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(tunnel)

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
