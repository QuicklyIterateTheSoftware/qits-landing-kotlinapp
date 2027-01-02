package eu.wohlben.qits.landing

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import eu.wohlben.qits.landing.auth.SessionState
import eu.wohlben.qits.landing.auth.SignInState
import eu.wohlben.qits.landing.enroll.DeviceName
import eu.wohlben.qits.landing.enroll.EnrollState
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.ui.HomeScreen
import eu.wohlben.qits.landing.ui.PanesScreen
import eu.wohlben.qits.landing.ui.SignInScreen
import eu.wohlben.qits.landing.ui.QitsTheme
import eu.wohlben.qits.integrations.android.update.UpdateState

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { QitsTheme { QitsUi(application as QitsApp) } }
    }
}

/** The whole app, drawn from [app]'s graph. */
@Composable
fun QitsUi(app: QitsApp) {
    val tunnel by app.tunnel.state.collectAsState()
    // Bumps every time the app comes to the front: the visible pane refreshes on it.
    val foregrounds by app.tunnel.foregrounds.collectAsState()
    val silent by app.edge.silent.collectAsState()
    val update by app.selfUpdate.state.collectAsState()
    val updated by app.updatedNotice.notice.collectAsState()
    val enroll by app.enroller.state.collectAsState()
    val session by app.session.state.collectAsState()
    val signIn by app.signIn.state.collectAsState()
    val voiceState by app.voice.state.collectAsState()
    val activity = LocalContext.current.findActivity()
    // Keep hardware Vol+/Vol- routed to Voice Live playback and keep the screen awake strictly
    // while Voice Live is active across all tabs, restoring defaults on stop or disposal.
    DisposableEffect(activity, voiceState.isActive) {
        if (activity != null) {
            VoiceActivityWindowPolicy.apply(
                active = voiceState.isActive,
                setVolumeControlStream = { activity.volumeControlStream = it },
                addWindowFlags = { activity.window?.addFlags(it) },
                clearWindowFlags = { activity.window?.clearFlags(it) },
            )
        }
        onDispose {
            if (activity != null) {
                VoiceActivityWindowPolicy.clear(
                    setVolumeControlStream = { activity.volumeControlStream = it },
                    clearWindowFlags = { activity.window?.clearFlags(it) },
                )
            }
        }
    }
    // Back from the "install unknown apps" setting: try the accepted update again.
    val allowInstalls = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        app.selfUpdate.accept()
    }
    // On every return to the front, and again once the session is known or changes: the store
    // answers a signed-in person only, so a sign-in brings the check that said to sign in.
    LaunchedEffect(foregrounds, session) {
        if (foregrounds > 0 && session != SessionState.Loading) app.selfUpdate.check()
    }
    // The first time an accepted update needs the permission, open the setting at once.
    LaunchedEffect(update) {
        if (update is UpdateState.NeedsPermission) allowInstalls.launch(app.installer.permissionIntent())
    }
    // The sign-in's WebView takes the whole screen while an attempt is in flight.
    val request = when (val signing = signIn) {
        is SignInState.InProgress -> signing.request
        is SignInState.Exchanging -> signing.request
        else -> null
    }
    if (request != null) {
        SignInScreen(
            url = request.url.toString(),
            proxyPort = (tunnel as? TunnelController.State.Up)?.proxyPort,
            webProxy = app.webProxy,
            exchanging = signIn is SignInState.Exchanging,
            onNavigation = app.signIn::onNavigation,
            // Without the tunnel the page fails too, and is loaded again once it is up.
            onPageFailed = { if (app.tunnel.state.value is TunnelController.State.Up) app.signIn.onPageFailed(it) },
            onCancel = app.signIn::cancel,
        )
        return
    }
    val enrollAgain: () -> Unit = { app.scope.launch(Dispatchers.IO) { app.enroller.forget() } }
    val home: @Composable (onOpenInWeb: ((String) -> Unit)?) -> Unit = { openInWeb ->
        HomeScreen(
            info = AppInfo.current,
            tunnel = tunnel,
            foregrounds = foregrounds,
            update = update,
            enroll = enroll,
            defaultDeviceName = DeviceName.defaultFor(Build.MODEL),
            onEnroll = app.enroller::enroll,
            session = session,
            signIn = signIn,
            onSignIn = { app.beginSignIn(register = false) },
            onRegister = { app.beginSignIn(register = true) },
            onEnrollAgain = enrollAgain,
            onSignOut = { app.scope.launch(Dispatchers.IO) { app.session.signOut() } },
            onAcceptUpdate = app.selfUpdate::accept,
            onDismissUpdate = app.selfUpdate::dismiss,
            onAllowInstalls = { allowInstalls.launch(app.installer.permissionIntent()) },
            updated = updated,
            onDismissUpdated = app.updatedNotice::dismiss,
            onLoadReleaseNotes = app.releaseNotes::fetch,
            onListReleaseVersions = app.releaseNotes::listAllVersions,
            onLoadVersionReleaseNotes = app.releaseNotes::fetchSingleVersion,
            webDomain = app.domain,
            onOpenInWeb = openInWeb,
        )
    }
    if (enroll is EnrollState.Enrolled && session == SessionState.SignedIn) {
        PanesScreen(
            panes = app.panes,
            foregrounds = foregrounds,
            updateWaiting = updated != null ||
                (update !is UpdateState.Idle && update !is UpdateState.Checking && update !is UpdateState.UpToDate),
            silent = silent,
            onEnrollAgain = enrollAgain,
            webDomain = app.domain,
            tunnelState = app.tunnel.state,
            webProxy = app.webProxy,
            webSession = app.webSession,
            voice = app.voice,
            terminal = app.terminal,
            agentImages = app.agentImages,
            pitchOverlay = app.pitchOverlay,
            phone = home,
        )
    } else {
        home(null)
    }
}

private fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

/**
 * Pure-Kotlin policy applying and clearing per-Activity Voice Live window/audio flags so hardware
 * volume keys follow the call stream and the screen stays awake strictly while a call is active
 * (qits-6182).
 */
internal object VoiceActivityWindowPolicy {
    fun apply(
        active: Boolean,
        setVolumeControlStream: (Int) -> Unit,
        addWindowFlags: (Int) -> Unit,
        clearWindowFlags: (Int) -> Unit,
    ) {
        if (active) {
            setVolumeControlStream(AudioManager.STREAM_VOICE_CALL)
            addWindowFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            setVolumeControlStream(AudioManager.USE_DEFAULT_STREAM_TYPE)
            clearWindowFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    fun clear(
        setVolumeControlStream: (Int) -> Unit,
        clearWindowFlags: (Int) -> Unit,
    ) {
        setVolumeControlStream(AudioManager.USE_DEFAULT_STREAM_TYPE)
        clearWindowFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
