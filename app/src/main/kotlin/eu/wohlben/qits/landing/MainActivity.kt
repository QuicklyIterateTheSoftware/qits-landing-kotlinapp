package eu.wohlben.qits.landing

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import eu.wohlben.qits.landing.ui.HomeScreen
import eu.wohlben.qits.landing.ui.QitsTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            QitsTheme {
                HomeScreen(AppInfo.current)
            }
        }
    }
}
