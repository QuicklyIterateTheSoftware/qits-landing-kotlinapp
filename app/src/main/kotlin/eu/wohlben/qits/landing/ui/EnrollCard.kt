package eu.wohlben.qits.landing.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.enroll.DeviceName
import eu.wohlben.qits.landing.enroll.EnrollFailure
import eu.wohlben.qits.landing.enroll.EnrollState

/**
 * Enrollment on the home pane while the phone is not enrolled: the idp's link, pasted or scanned from
 * its QR code (zxing's embedded scanner, no Google Play Services), the peer name (the phone's model by
 * default), and Connect. Nothing but the person fills the field and presses it.
 */
@Composable
fun EnrollCard(
    state: EnrollState,
    defaultName: String,
    onEnroll: (link: String, name: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Not saveable: Android would keep the link, which is worth an account, outside the app.
    var link by remember { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf(defaultName) }
    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { link = it.trim() }
    }
    val busy = state == EnrollState.Enrolling
    Card(modifier = modifier.fillMaxWidth().padding(vertical = 16.dp)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text = stringResource(R.string.enroll_title), style = MaterialTheme.typography.titleMedium)
            Text(text = stringResource(R.string.enroll_explain), style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = link,
                onValueChange = { link = it },
                label = { Text(stringResource(R.string.enroll_link)) },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = {
                    scan.launch(
                        ScanOptions()
                            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                            .setPrompt("")
                            .setBeepEnabled(false)
                            .setOrientationLocked(false),
                    )
                },
                enabled = !busy,
            ) { Text(stringResource(R.string.enroll_scan)) }
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.lowercase().take(DeviceName.MAX_LENGTH) },
                label = { Text(stringResource(R.string.enroll_name)) },
                supportingText = { Text(stringResource(R.string.enroll_name_rule)) },
                isError = name.isNotEmpty() && !DeviceName.isValid(name),
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
            )
            (state as? EnrollState.Failed)?.let {
                Text(
                    text = failureText(it.reason),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onEnroll(link, name) }, enabled = !busy && link.isNotBlank()) {
                    Text(stringResource(if (busy) R.string.enroll_busy else R.string.enroll_accept))
                }
            }
        }
    }
}

@Composable
private fun failureText(reason: EnrollFailure): String = when (reason) {
    EnrollFailure.NoLink -> stringResource(R.string.enroll_failed_no_link)
    EnrollFailure.NotALink -> stringResource(R.string.enroll_failed_not_a_link)
    is EnrollFailure.OtherPlatform -> stringResource(R.string.enroll_failed_other_platform, reason.host)
    EnrollFailure.BadName -> stringResource(R.string.enroll_failed_bad_name)
    EnrollFailure.TokenRefused -> stringResource(R.string.enroll_failed_refused)
    EnrollFailure.UsedByAnother -> stringResource(R.string.enroll_failed_used_by_another)
    EnrollFailure.Removed -> stringResource(R.string.enroll_failed_removed)
    EnrollFailure.UnknownNetwork -> stringResource(R.string.enroll_failed_unknown_network)
    EnrollFailure.NameTaken -> stringResource(R.string.enroll_failed_name_taken)
    is EnrollFailure.TryAgain -> reason.retryAfterSeconds?.let { stringResource(R.string.enroll_failed_try_again_after, it) }
        ?: stringResource(R.string.enroll_failed_try_again)
    is EnrollFailure.Refused -> stringResource(R.string.enroll_failed_bad_request, reason.detail)
    is EnrollFailure.Error -> stringResource(R.string.enroll_failed_error, reason.message)
    EnrollFailure.PeerRevoked -> stringResource(R.string.enroll_failed_peer_revoked)
}
