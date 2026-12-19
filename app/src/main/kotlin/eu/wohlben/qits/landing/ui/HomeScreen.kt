package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import eu.wohlben.qits.landing.AppInfo
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.tunnel.TunnelController
import java.time.LocalTime
import java.time.temporal.ChronoUnit

/**
 * The home pane: the app's name, its version, the estate it was built for and the tunnel's state.
 * [foregrounds] changes every time the app comes to the front; what the pane loads is keyed on
 * it, so the pane refreshes on every onStart.
 */
@Composable
fun HomeScreen(
    info: AppInfo,
    tunnel: TunnelController.State,
    foregrounds: Long,
    modifier: Modifier = Modifier,
) {
    // The pane's load, keyed on foregrounds: for now it only stamps the time; the panes of the
    // first slice load their lists here, through the tunnel.
    var refreshedAt by remember { mutableStateOf<LocalTime?>(null) }
    LaunchedEffect(foregrounds) {
        refreshedAt = LocalTime.now().truncatedTo(ChronoUnit.SECONDS)
    }
    Scaffold(modifier = modifier.fillMaxSize()) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.displayMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = stringResource(R.string.home_version, info.versionName, info.versionCode),
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = stringResource(R.string.home_domain, info.domain),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = tunnelText(tunnel),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            refreshedAt?.let {
                Text(
                    text = stringResource(R.string.home_refreshed, it.toString()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun tunnelText(state: TunnelController.State): String = when (state) {
    TunnelController.State.Stopped -> stringResource(R.string.tunnel_stopped)
    TunnelController.State.NotEnrolled -> stringResource(R.string.tunnel_not_enrolled)
    TunnelController.State.Starting -> stringResource(R.string.tunnel_starting)
    is TunnelController.State.Up -> stringResource(R.string.tunnel_up, state.proxyPort)
    is TunnelController.State.Failed -> stringResource(R.string.tunnel_failed, state.message)
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenPreview() {
    QitsTheme {
        HomeScreen(
            AppInfo(versionName = "dev", versionCode = 1, domain = "localhost"),
            TunnelController.State.NotEnrolled,
            foregrounds = 1,
        )
    }
}
