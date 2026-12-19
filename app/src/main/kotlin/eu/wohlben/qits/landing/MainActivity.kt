package eu.wohlben.qits.landing

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import eu.wohlben.qits.landing.ui.HomeScreen
import eu.wohlben.qits.landing.ui.QitsTheme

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
                HomeScreen(AppInfo.current, tunnel, foregrounds)
            }
        }
    }
}
