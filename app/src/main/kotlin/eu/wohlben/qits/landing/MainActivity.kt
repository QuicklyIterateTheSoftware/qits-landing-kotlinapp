package eu.wohlben.qits.landing

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import eu.wohlben.qits.landing.update.UpdateState

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as QitsApp
        setContent {
            QitsTheme {
                val tunnel by app.tunnel.state.collectAsState()
                // Bumps every time the app comes to the front: the visible pane refreshes on it.
                val foregrounds by app.tunnel.foregrounds.collectAsState()
                val update by app.selfUpdate.state.collectAsState()
                val enroll by app.enroller.state.collectAsState()
                val session by app.session.state.collectAsState()
                val signIn by app.signIn.state.collectAsState()
                // Back from the "install unknown apps" setting: try the accepted update again.
                val allowInstalls = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                    app.selfUpdate.accept()
                }
                LaunchedEffect(foregrounds) {
                    if (foregrounds > 0) app.selfUpdate.check()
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
                        authorizeUrl = request.url.toString(),
                        proxyPort = (tunnel as? TunnelController.State.Up)?.proxyPort,
                        exchanging = signIn is SignInState.Exchanging,
                        onNavigation = app.signIn::onNavigation,
                        onCancel = app.signIn::cancel,
                    )
                    return@QitsTheme
                }
                val home = @Composable {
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
                        onSignIn = { (enroll as? EnrollState.Enrolled)?.let { app.signIn.begin(it.peerId) } },
                        onSignOut = { app.scope.launch(Dispatchers.IO) { app.session.signOut() } },
                        onAcceptUpdate = app.selfUpdate::accept,
                        onDismissUpdate = app.selfUpdate::dismiss,
                        onAllowInstalls = { allowInstalls.launch(app.installer.permissionIntent()) },
                    )
                }
                if (enroll is EnrollState.Enrolled && session == SessionState.SignedIn) {
                    PanesScreen(
                        panes = app.panes,
                        foregrounds = foregrounds,
                        updateWaiting = update !is UpdateState.Idle && update !is UpdateState.Checking && update !is UpdateState.UpToDate,
                        phone = home,
                    )
                } else {
                    home()
                }
            }
        }
    }
}
