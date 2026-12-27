package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import eu.wohlben.qits.landing.R

/**
 * In place of the panes while the edge does not answer (`EdgeWatch`): the phone is offline, or it was
 * removed on the network-access page, and the app cannot tell which.
 */
@Composable
fun EdgeSilentScreen(reading: Boolean, onRetry: () -> Unit, onEnrollAgain: () -> Unit) {
    Column(modifier = Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(text = stringResource(R.string.edge_silent_title), style = MaterialTheme.typography.titleLarge)
        Text(text = stringResource(R.string.edge_silent_explain), style = MaterialTheme.typography.bodyMedium)
        Button(onClick = onRetry, enabled = !reading) {
            Text(stringResource(if (reading) R.string.edge_silent_trying else R.string.retry))
        }
        ConnectAgain(onEnrollAgain)
    }
}

/** Gives the enrollment up, to connect with a new link: asks once more first. */
@Composable
fun ConnectAgain(onEnrollAgain: () -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    TextButton(onClick = { confirming = true }) { Text(stringResource(R.string.edge_silent_enroll)) }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.edge_silent_confirm_title)) },
            text = { Text(stringResource(R.string.edge_silent_confirm_text)) },
            confirmButton = {
                Button(
                    onClick = {
                        confirming = false
                        onEnrollAgain()
                    },
                ) { Text(stringResource(R.string.edge_silent_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
