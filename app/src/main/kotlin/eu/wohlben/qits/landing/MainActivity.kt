package eu.wohlben.qits.landing

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import eu.wohlben.qits.landing.enroll.DeviceName
import eu.wohlben.qits.landing.ui.HomeScreen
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
                HomeScreen(
                    info = AppInfo.current,
                    tunnel = tunnel,
                    foregrounds = foregrounds,
                    update = update,
                    enroll = enroll,
                    defaultDeviceName = DeviceName.defaultFor(Build.MODEL),
                    onEnroll = app.enroller::enroll,
                    onAcceptUpdate = app.selfUpdate::accept,
                    onDismissUpdate = app.selfUpdate::dismiss,
                    onAllowInstalls = { allowInstalls.launch(app.installer.permissionIntent()) },
                )
            }
        }
    }
}
