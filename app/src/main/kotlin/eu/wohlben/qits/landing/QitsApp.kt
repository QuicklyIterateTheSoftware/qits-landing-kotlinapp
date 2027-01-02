package eu.wohlben.qits.landing

import android.app.Application
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.lifecycle.ProcessLifecycleOwner
import eu.wohlben.qits.integrations.android.agents.AgentsClient
import eu.wohlben.qits.integrations.android.pitch.AgentImageClient
import eu.wohlben.qits.integrations.android.pitch.PitchOverlayController
import eu.wohlben.qits.integrations.android.update.ApkStore
import eu.wohlben.qits.integrations.android.update.SegmentedApkDownloader
import eu.wohlben.qits.integrations.android.update.SelfUpdate
import eu.wohlben.qits.integrations.android.update.SelfUpdateHost
import eu.wohlben.qits.integrations.android.update.StoredKnownVersion
import eu.wohlben.qits.integrations.android.update.SystemApkInstaller
import eu.wohlben.qits.integrations.android.update.UpdateAuthenticationException
import eu.wohlben.qits.integrations.android.update.UpdateChecker
import eu.wohlben.qits.integrations.android.update.UpdatedNotice
import eu.wohlben.qits.integrations.android.voice.VoiceLiveController
import eu.wohlben.qits.integrations.android.voice.VoiceLiveHandle
import eu.wohlben.qits.integrations.android.voice.VoiceLiveHost
import eu.wohlben.qits.integrations.android.voice.voiceWebSocketClient
import eu.wohlben.qits.integrations.android.work.RefinerWorkClient
import eu.wohlben.qits.integrations.android.work.RefinerWorkController
import eu.wohlben.qits.landing.api.EstateApi
import eu.wohlben.qits.landing.auth.AndroidClient
import eu.wohlben.qits.landing.auth.AuthSession
import eu.wohlben.qits.landing.auth.BearerInterceptor
import eu.wohlben.qits.landing.auth.NotSignedInException
import eu.wohlben.qits.landing.auth.SessionState
import eu.wohlben.qits.landing.auth.SessionStore
import eu.wohlben.qits.landing.auth.SignIn
import eu.wohlben.qits.landing.auth.TokenClient
import eu.wohlben.qits.landing.enroll.AndroidKeystoreWrapper
import eu.wohlben.qits.landing.enroll.Enroller
import eu.wohlben.qits.landing.enroll.EnrollmentStore
import eu.wohlben.qits.landing.enroll.GomobileKeyPairGenerator
import eu.wohlben.qits.landing.enroll.NodesClient
import eu.wohlben.qits.landing.enroll.RedeemClient
import eu.wohlben.qits.landing.enroll.TunnelRefresher
import eu.wohlben.qits.landing.panes.Panes
import eu.wohlben.qits.landing.panes.StoredPaneChoices
import eu.wohlben.qits.landing.releases.ReleaseClient
import eu.wohlben.qits.landing.terminal.OkHttpTerminalStreamSocketFactory
import eu.wohlben.qits.landing.terminal.TerminalStreamController
import eu.wohlben.qits.landing.terminal.TerminalStreamHandle
import eu.wohlben.qits.landing.tunnel.CallsUnderWay
import eu.wohlben.qits.landing.tunnel.EdgeWatch
import eu.wohlben.qits.landing.tunnel.GomobileTunnelCore
import eu.wohlben.qits.landing.tunnel.HttpsWayTrial
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.tunnel.TunnelCore
import eu.wohlben.qits.landing.tunnel.TunnelHttp
import eu.wohlben.qits.landing.tunnel.TunnelWays
import eu.wohlben.qits.landing.tunnel.whenNetworkIsBack
import eu.wohlben.qits.landing.tunnel.wifiNetworks
import eu.wohlben.qits.landing.update.APK_NAME
import eu.wohlben.qits.landing.update.ReleaseNotesClient
import eu.wohlben.qits.landing.web.StoredPendingClear
import eu.wohlben.qits.landing.web.WebAddress
import eu.wohlben.qits.landing.web.WebProxy
import eu.wohlben.qits.landing.web.WebSession
import eu.wohlben.qits.landing.work.WorkClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * The app's object graph, built once per process. The emulator tests build it once more over a fake
 * estate or a silent edge: the `open` members are what they replace.
 */
open class QitsApp : Application(), SelfUpdateHost, VoiceLiveHost {
    protected open val info: AppInfo get() = AppInfo.current

    /** The estate domain this app targets. */
    val domain: String get() = info.domain

    /** Where the enrollment and the session are kept: private to the app, in no backup. */
    protected open val privateFiles: File get() = noBackupFilesDir

    protected open fun tunnelCore(log: (String) -> Unit): TunnelCore = GomobileTunnelCore(log)

    /** What the estate's client is built from. */
    protected open fun baseClient(): OkHttpClient = OkHttpClient()

    /** The process-wide scope: lives as long as the process, its work runs off the main thread. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The enrollment in app-private storage (`noBackupFilesDir`), its private key sealed by a
     * Keystore key: the tunnel's credentials. Until the phone is enrolled it has none, and the tunnel
     * stays down.
     */
    lateinit var enrollment: EnrollmentStore
        private set

    /** Connects the phone with the idp's link: redeemed directly, never through the tunnel. */
    lateinit var enroller: Enroller
        private set

    /**
     * The signed-in session (qits-4201): the access token in memory, the refresh token sealed by a
     * Keystore key of its own (`qits-session-wrap`) in `noBackupFilesDir/session.json`.
     */
    lateinit var session: AuthSession
        private set

    /**
     * Opens the idp's page: to register with the invitation the phone joined with, or to sign in.
     * Off the main thread: waits for any pending web-session wipe before opening the WebView, then
     * opens the sealed token.
     */
    fun beginSignIn(register: Boolean) {
        scope.launch {
            webSession.awaitClear()
            enrollment.load()?.let { signIn.begin(it.peerId, if (register) it.invitation else null) }
        }
    }

    /** Single process-wide owner of WebView's proxy override, tracking [tunnel]'s active port. */
    lateinit var webProxy: WebProxy
        private set

    /** Tears down the WebView's browser session on every sign-out or unenrollment (online or offline). */
    lateinit var webSession: WebSession
        private set

    /** The proxied WebView sign-in with client `qits-android`, bound to the enrolled peer. */
    lateinit var signIn: SignIn
        private set

    /** [http] with the session's bearer, renewed once on a 401: for the estate's APIs. */
    lateinit var authenticated: OkHttpClient
        private set

    /**
     * Keeps the stored tunnel JSON current (the device is managed): on every start and every
     * 15 minutes while the app is in front and signed in, it asks `nodes-control` for the device
     * and its connection, tries a changed config before taking it over, and unenrolls on a removed
     * device.
     */
    lateinit var tunnelRefresher: TunnelRefresher
        private set

    /** The tunnel, bound to the app's focus, with the [enrollment]'s credentials. */
    lateinit var tunnel: TunnelController
        private set

    /** The one client for the estate: every call goes through the tunnel's proxy. */
    lateinit var http: OkHttpClient
        private set

    /** Whether the edge still answers this phone. */
    lateinit var edge: EdgeWatch
        private set

    /** What the Work, Release requests and Agents panes show, read through the tunnel with the session's bearer. */
    lateinit var panes: Panes
        private set

    /** Uploads cropped native Compose element screenshots and metadata prompts to active agents (qits-6183). */
    lateinit var agentImages: AgentImageClient
        private set

    /** Fetches and coordinates in-place agent-pitched PNG overlays over Compose targets (qits-6184). */
    lateinit var pitchOverlay: PitchOverlayController
        private set

    /** Coordinates the shared Refiner Work menu and read-only item dialog (qits-6190). */
    lateinit var refinerWork: RefinerWorkController
        private set

    /** Native Voice Live session coordinator (qits-6084). */
    internal lateinit var voiceController: VoiceLiveController
        private set

    /** UI- and service-facing Voice Live handle. */
    open val voice: VoiceLiveHandle get() = voiceController

    override val voiceLive: VoiceLiveHandle get() = voice

    override fun voiceNotificationContentIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

    override fun onVoiceServiceStartFailed(message: String) {
        voiceController.onServiceStartFailed(message)
    }

    /** Native read-only streaming terminal coordinator (qits-6085). */
    internal lateinit var terminalController: TerminalStreamController
        private set

    /** UI-facing native streaming terminal handle. */
    open val terminal: TerminalStreamHandle get() = terminalController

    /** The "install unknown apps" setting and the PackageInstaller session. */
    lateinit var installer: SystemApkInstaller
        private set

    /**
     * The self-update from the apk store on the inside (qits-artifacts, `registry.qits.<domain>`),
     * read through the tunnel with the session's bearer ([authenticated]); nothing without a sign-in.
     */
    final override lateinit var selfUpdate: SelfUpdate
        private set

    /** Multi-version delta release notes from qits-artifacts (`@changelog/qits-landing-kotlinapp`). */
    lateinit var releaseNotes: ReleaseNotesClient
        private set

    /** "Updated to version X.", from the first start after an update until the person dismisses it. */
    lateinit var updatedNotice: UpdatedNotice
        private set

    override fun onCreate() {
        super.onCreate()
        val log: (String) -> Unit = { Log.i(TAG, it) }
        val direct = ApkStore.directClient()
        enrollment = EnrollmentStore(File(privateFiles, "enrollment.json"), AndroidKeystoreWrapper(), log = log)
        val core = tunnelCore(log)
        // The answer to a token refresh is awaited before the tunnel goes: losing it ends the sign-in.
        tunnel = TunnelController(core, enrollment, scope, log, beforeStop = { session.awaitAnswer() })
        edge = EdgeWatch(tunnel)
        val calls = CallsUnderWay()
        http = TunnelHttp.client(tunnel, baseClient()).newBuilder().addInterceptor(edge).eventListener(calls).build()
        webProxy = WebProxy(tunnel.state, scope, log = log)
        webSession = WebSession(
            logoutUrl = WebAddress.logoutUrl(info.domain),
            http = http,
            isTunnelUp = { tunnel.state.value is TunnelController.State.Up },
            pendingStore = StoredPendingClear(getSharedPreferences("web_session", MODE_PRIVATE)),
            scope = scope,
            log = log,
        )
        session = AuthSession(
            tokens = TokenClient(http, AndroidClient.tokenUrl(info.domain)),
            store = SessionStore(File(privateFiles, "session.json"), AndroidKeystoreWrapper(SESSION_KEY_ALIAS), log = log),
            log = log,
        )
        authenticated = http.newBuilder().addInterceptor(BearerInterceptor(session)).build()
        val isSignedOutError: (Throwable) -> Boolean = { it is NotSignedInException }
        val voiceWsClient = voiceWebSocketClient(authenticated)
        val workspacesBase = AgentsClient.base(info.domain)
        agentImages = AgentImageClient(authenticated, workspacesBase, isSignedOutError)
        pitchOverlay = PitchOverlayController(fetcher = agentImages, scope = scope)
        refinerWork = RefinerWorkController(
            api = RefinerWorkClient(authenticated, RefinerWorkClient.base(info.domain), isSignedOutError),
            scope = scope,
        )
        voiceController = VoiceLiveController.forAndroid(
            context = this,
            authenticatedClient = authenticated,
            workspacesBaseUrl = workspacesBase,
            scope = scope,
            acquireKeepAlive = tunnel::holdKeepAlive,
            log = log,
        )
        terminalController = TerminalStreamController(
            socketFactory = OkHttpTerminalStreamSocketFactory(voiceWsClient, workspacesBase),
            scope = scope,
            log = log,
        )
        signIn = SignIn(session, AndroidClient.authorizeUrl(info.domain), scope, log)
        enroller = Enroller(
            domain = info.domain,
            keys = GomobileKeyPairGenerator,
            redeem = RedeemClient(direct),
            store = enrollment,
            scope = scope,
            onEnrolled = {
                edge.reset()
                tunnel.credentialsChanged()
            },
            onOtherPeer = {
                voiceController.stopForLifecycle()
                terminalController.detach()
                pitchOverlay.clear()
                refinerWork.clear()
                signIn.cancel()
                webSession.clear()
                session.signOut()
            },
            wifi = { wifiNetworks(this) },
            onUnenrolled = {
                voiceController.stopForLifecycle()
                terminalController.detach()
                pitchOverlay.clear()
                refinerWork.clear()
                signIn.cancel()
                webSession.clear()
                session.signOut()
                edge.reset()
                tunnel.credentialsChanged()
            },
            log = log,
        )
        scope.launch {
            enroller.restore()
            session.restore()
            // A session without its peer is bound to a peer that is gone: drop it.
            if (!enrollment.isEnrolled && session.isSignedIn) {
                webSession.clear()
                session.signOut()
            }
        }
        val ways = TunnelWays(tunnel, session, edge, calls) { if (session.isSignedIn) panes.loadProjects() }
        tunnelRefresher = TunnelRefresher(
            nodes = NodesClient(authenticated, NodesClient.base(info.domain), info.domain, log) { wifiNetworks(this) },
            store = enrollment,
            trial = HttpsWayTrial(core, baseClient(), tunnel, HttpsWayTrial.urls(info.domain), log = log),
            ways = ways,
            signedIn = { session.isSignedIn },
            onRevoked = enroller::revoked,
            log = log,
        )
        // Lives as the tunnel does: while in front or held by Voice Live, and only with a session.
        scope.launch {
            tunnelRefresher.keepCurrent(
                combine(tunnel.inFront, tunnel.keepAlive, session.state) { front, keep, signed ->
                    (front || keep) && signed == SessionState.SignedIn
                },
            )
        }
        panes = Panes(
            work = WorkClient(EstateApi(authenticated, WorkClient.base(info.domain))),
            releases = ReleaseClient(EstateApi(authenticated, ReleaseClient.base(info.domain))),
            agentsClient = AgentsClient(authenticated, workspacesBase, isSignedOutError),
            scope = scope,
            choice = StoredPaneChoices(getSharedPreferences("panes", MODE_PRIVATE)),
        )
        // Poll tracked captures for incoming pitches only while in front and signed in.
        scope.launch {
            combine(tunnel.inFront, session.state) { front, signed ->
                front && signed == SessionState.SignedIn
            }.collect { active ->
                pitchOverlay.setPollingActive(active)
            }
        }
        // The next session may be another person's: nothing read in this one stays.
        scope.launch {
            var wasSignedIn = false
            session.state.collect { state ->
                if (state is SessionState.SignedOut) {
                    voiceController.stopForLifecycle()
                    terminalController.detach()
                    pitchOverlay.clear()
                    refinerWork.clear()
                    panes.clear()
                    if (wasSignedIn) webSession.clear()
                }
                wasSignedIn = state == SessionState.SignedIn
                if (state == SessionState.SignedIn) enroller.registered()
            }
        }
        // Nor while the edge is silent: the phone may have been removed.
        scope.launch {
            edge.silent.collect {
                if (it) {
                    voiceController.stopForLifecycle()
                    terminalController.detach()
                    pitchOverlay.clear()
                    refinerWork.clear()
                    panes.clear()
                }
            }
        }
        // Connections to a stopped tunnel's proxy are dead: drop them, the next start has a new port.
        scope.launch {
            tunnel.state.collect { if (it is TunnelController.State.Stopped) http.connectionPool.evictAll() }
        }
        // The edge of the nodes is a DNS name, so a start without a network fails; retry while active or when a network returns.
        scope.launch {
            combine(tunnel.inFront, tunnel.keepAlive) { front, keep -> front || keep }.collectLatest { active ->
                while (active) {
                    delay(10.seconds)
                    if (tunnel.state.value is TunnelController.State.Failed) tunnel.retry()
                }
            }
        }
        whenNetworkIsBack(this, log) { if (tunnel.state.value is TunnelController.State.Failed) tunnel.retry() }
        ProcessLifecycleOwner.get().lifecycle.addObserver(tunnel)

        installer = SystemApkInstaller(this)
        val isAuthFailure: (Throwable) -> Boolean = {
            it is NotSignedInException || it is UpdateAuthenticationException
        }
        val updateChecker = UpdateChecker(
            client = authenticated,
            latestJson = ApkStore.latestJsonUrl(info.domain, APK_NAME),
            appName = APK_NAME,
            installedVersionCode = info.versionCode,
            isAuthFailure = isAuthFailure,
        )
        selfUpdate = SelfUpdate(
            checker = updateChecker,
            downloader = SegmentedApkDownloader(
                client = authenticated,
                refreshManifest = updateChecker::fetchLatest,
                isAuthFailure = isAuthFailure,
            ),
            installer = installer,
            downloads = File(cacheDir, "updates"),
            scope = scope,
            beforeInstall = session::awaitIdle,
            signedIn = { session.isSignedIn },
            isAuthFailure = isAuthFailure,
            log = log,
        )
        releaseNotes = ReleaseNotesClient(authenticated, ReleaseNotesClient.baseUrl(info.domain))
        updatedNotice = UpdatedNotice(
            known = StoredKnownVersion(getSharedPreferences("update", MODE_PRIVATE)),
            versionCode = info.versionCode,
            versionName = info.versionName,
        )
    }

    private companion object {
        const val TAG = "qits"

        /** The Keystore alias of the session's wrapping key, apart from the enrollment's. */
        const val SESSION_KEY_ALIAS = "qits-session-wrap"
    }
}
