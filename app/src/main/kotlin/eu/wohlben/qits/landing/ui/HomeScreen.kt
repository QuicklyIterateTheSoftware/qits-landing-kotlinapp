package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import eu.wohlben.qits.integrations.android.pitch.qitsPitchTarget
import eu.wohlben.qits.integrations.android.update.UpdateState
import eu.wohlben.qits.integrations.android.update.UpdatedInfo
import eu.wohlben.qits.landing.AppInfo
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.auth.SessionState
import eu.wohlben.qits.landing.auth.SignInState
import eu.wohlben.qits.landing.enroll.EnrollState
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.update.ReleaseNotesResult
import eu.wohlben.qits.landing.update.ReleaseVersionsResult
import eu.wohlben.qits.landing.update.SingleVersionNotesResult
import java.time.LocalTime
import java.time.temporal.ChronoUnit

/**
 * The home pane: the app's name, its version, the estate it was built for and the tunnel's state;
 * while the phone is not enrolled, the enrollment form ([EnrollCard]); once it is, sign-in
 * ([SignInCard]) until a person is signed in, then Sign out: it is the Phone tab of [PanesScreen] then.
 * [foregrounds] changes every time the app comes to the front; what the pane loads is keyed on
 * it, so the pane refreshes on every onStart. [updated] is the version an update just brought (and
 * the previous version, when known), until the person dismisses it.
 */
@Composable
fun HomeScreen(
    info: AppInfo,
    tunnel: TunnelController.State,
    foregrounds: Long,
    update: UpdateState,
    enroll: EnrollState,
    defaultDeviceName: String,
    onEnroll: (link: String, name: String) -> Unit,
    session: SessionState,
    signIn: SignInState,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit,
    onAcceptUpdate: () -> Unit,
    onDismissUpdate: () -> Unit,
    onAllowInstalls: () -> Unit,
    modifier: Modifier = Modifier,
    onRegister: () -> Unit = {},
    onEnrollAgain: () -> Unit = {},
    updated: UpdatedInfo? = null,
    onDismissUpdated: () -> Unit = {},
    onLoadReleaseNotes: suspend (previousVersion: String?, newVersion: String) -> ReleaseNotesResult = { _, _ ->
        ReleaseNotesResult.Empty
    },
    onListReleaseVersions: suspend () -> ReleaseVersionsResult = { ReleaseVersionsResult.Empty },
    onLoadVersionReleaseNotes: suspend (version: String, publishedAt: String?) -> SingleVersionNotesResult = { _, _ ->
        SingleVersionNotesResult.Empty
    },
    webDomain: String = info.domain,
    onOpenInWeb: ((String) -> Unit)? = null,
) {
    // Keyed on foregrounds: when the app last came to the front.
    var refreshedAt by remember { mutableStateOf<LocalTime?>(null) }
    var releaseNotesRequest by remember { mutableStateOf<ReleaseNotesRequest?>(null) }
    LaunchedEffect(foregrounds) {
        refreshedAt = LocalTime.now().truncatedTo(ChronoUnit.SECONDS)
    }
    releaseNotesRequest?.let { request ->
        ReleaseNotesDialog(
            request = request,
            load = onLoadReleaseNotes,
            listVersions = onListReleaseVersions,
            loadVersion = onLoadVersionReleaseNotes,
            domain = webDomain,
            onOpenInWeb = onOpenInWeb,
            onDismiss = { releaseNotesRequest = null },
        )
    }
    Scaffold(modifier = modifier.fillMaxSize()) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.qitsPitchTarget(targetId = "phone.status", label = "App & tunnel status"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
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
            }
            when (enroll) {
                is EnrollState.Enrolled -> {
                    Text(
                        text = stringResource(R.string.enrolled_as, enroll.name),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    when (session) {
                        SessionState.SignedIn -> {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(text = stringResource(R.string.signed_in), style = MaterialTheme.typography.bodyMedium)
                                TextButton(onClick = onSignOut) { Text(stringResource(R.string.sign_out)) }
                            }
                            OutlinedButton(
                                onClick = { releaseNotesRequest = ReleaseNotesRequest.AllReleases },
                                modifier = Modifier.testTag("home_past_releases"),
                            ) {
                                Text(stringResource(R.string.home_past_releases))
                            }
                        }
                        is SessionState.SignedOut -> SignInCard(
                            session, signIn, onSignIn, onRegister.takeIf { enroll.register }, onEnrollAgain,
                        )
                        SessionState.Loading -> Unit
                    }
                }
                EnrollState.NotEnrolled, EnrollState.Enrolling, is EnrollState.Failed ->
                    EnrollCard(
                        state = enroll,
                        defaultName = defaultDeviceName,
                        onEnroll = onEnroll,
                        modifier = Modifier.qitsPitchTarget(targetId = "phone.enroll_card", label = "Connect phone card"),
                    )
                EnrollState.Loading -> Unit
            }
            updated?.let { notice ->
                UpdatedCard(
                    updated = notice,
                    onDismiss = onDismissUpdated,
                    onReleaseNotes = {
                        releaseNotesRequest = ReleaseNotesRequest.Delta(
                            previousVersion = notice.previousVersion,
                            newVersion = notice.version,
                        )
                    },
                )
            }
            UpdateOffer(
                update = update,
                onAccept = onAcceptUpdate,
                onDismiss = onDismissUpdate,
                onAllowInstalls = onAllowInstalls,
                onReleaseNotes = { newVersion ->
                    releaseNotesRequest = ReleaseNotesRequest.Delta(
                        previousVersion = info.versionName,
                        newVersion = newVersion,
                    )
                },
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

/**
 * Sign-in, once the phone is enrolled and nobody is signed in: why, and the button. With [onRegister],
 * after an invitation, making the account comes first; whoever made it elsewhere signs in. An
 * invitation that ended or a phone that was removed leaves neither: [onEnrollAgain] is the way out.
 */
@Composable
private fun SignInCard(
    session: SessionState.SignedOut,
    signIn: SignInState,
    onSignIn: () -> Unit,
    onRegister: (() -> Unit)?,
    onEnrollAgain: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp)
            .qitsPitchTarget(targetId = "phone.sign_in_card", label = "Sign-in card"),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(if (onRegister != null) R.string.register_title else R.string.sign_in_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(
                    when {
                        onRegister != null -> R.string.register_explain
                        session.expired -> R.string.sign_in_expired
                        else -> R.string.sign_in_explain
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            when (signIn) {
                is SignInState.Failed -> stringResource(R.string.sign_in_failed, signIn.reason)
                SignInState.CutOff -> stringResource(R.string.sign_in_cut_off)
                else -> null
            }?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (onRegister != null) {
                Button(onClick = onRegister) { Text(stringResource(R.string.register_accept)) }
                TextButton(onClick = onSignIn) { Text(stringResource(R.string.register_have_account)) }
            } else {
                Button(onClick = onSignIn) { Text(stringResource(R.string.sign_in_accept)) }
            }
            ConnectAgain(onEnrollAgain)
        }
    }
}

/** After an update: which version runs now, since the app closed without a word. */
@Composable
private fun UpdatedCard(
    updated: UpdatedInfo,
    onDismiss: () -> Unit,
    onReleaseNotes: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp)
            .qitsPitchTarget(targetId = "phone.updated_card", label = "Updated notice"),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text = stringResource(R.string.updated_to, updated.version), style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("updated_dismiss"),
                ) {
                    Text(stringResource(R.string.updated_dismiss))
                }
                TextButton(
                    onClick = onReleaseNotes,
                    modifier = Modifier.testTag("updated_release_notes"),
                ) {
                    Text(stringResource(R.string.release_notes))
                }
            }
        }
    }
}

/** The self-update's offer and progress; nothing while there is nothing to say. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UpdateOffer(
    update: UpdateState,
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
    onAllowInstalls: () -> Unit,
    onReleaseNotes: (newVersion: String) -> Unit,
) {
    val text = when (update) {
        is UpdateState.Available -> stringResource(R.string.update_available, update.release.version)
        is UpdateState.NeedsPermission -> stringResource(R.string.update_needs_permission)
        is UpdateState.Downloading -> if (update.progress.totalBytes > 0L) {
            stringResource(R.string.update_downloading, update.progress.percent)
        } else {
            stringResource(R.string.update_downloading_indeterminate)
        }
        is UpdateState.Installing -> stringResource(R.string.update_installing, update.release.version)
        is UpdateState.Failed -> stringResource(R.string.update_failed, update.reason)
        UpdateState.NeedsSignIn -> stringResource(R.string.update_needs_sign_in)
        UpdateState.Idle, UpdateState.Checking, is UpdateState.UpToDate -> return
    }
    val offerVersion = when (update) {
        is UpdateState.Available -> update.release.version
        is UpdateState.NeedsPermission -> update.release.version
        else -> null
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp)
            .qitsPitchTarget(targetId = "phone.update_offer", label = "Update card"),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text = text, style = MaterialTheme.typography.bodyMedium)
            if (update is UpdateState.Downloading) {
                val progress = update.progress
                val fraction = determinateProgressFraction(progress)
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth().testTag("update_download_progress"),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().testTag("update_download_progress"),
                    )
                }
                formatDownloadTransferLine(progress)?.let { transferLine ->
                    Text(
                        text = transferLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("update_download_transfer"),
                    )
                }
                if (progress.totalSegments > 0) {
                    Text(
                        text = stringResource(
                            R.string.update_downloading_segments,
                            progress.verifiedSegments,
                            progress.totalSegments,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("update_download_segments"),
                    )
                }
                progress.retryingSegmentIndex?.let { segmentIndex ->
                    val retryText = if (progress.maxRetries > 0) {
                        stringResource(
                            R.string.update_downloading_retrying,
                            segmentIndex + 1,
                            progress.retryAttempt,
                            progress.maxRetries,
                        )
                    } else {
                        stringResource(R.string.update_downloading_retrying_simple, segmentIndex + 1)
                    }
                    Text(
                        text = retryText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.testTag("update_download_retrying"),
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (update) {
                    is UpdateState.Available -> Button(onClick = onAccept) { Text(stringResource(R.string.update_accept)) }
                    is UpdateState.NeedsPermission -> Button(onClick = onAllowInstalls) { Text(stringResource(R.string.update_allow)) }
                    else -> Unit
                }
                if (update is UpdateState.Available || update is UpdateState.NeedsPermission || update is UpdateState.Failed) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.update_dismiss)) }
                }
                if (offerVersion != null) {
                    TextButton(
                        onClick = { onReleaseNotes(offerVersion) },
                        modifier = Modifier.testTag("update_offer_release_notes"),
                    ) {
                        Text(stringResource(R.string.release_notes))
                    }
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenPreview() {
    QitsTheme {
        HomeScreen(
            AppInfo(versionName = "dev", versionCode = 1, domain = "localhost"),
            TunnelController.State.NotEnrolled,
            foregrounds = 1,
            update = UpdateState.Idle,
            enroll = EnrollState.NotEnrolled,
            defaultDeviceName = "pixel-8",
            onEnroll = { _, _ -> },
            session = SessionState.Loading,
            signIn = SignInState.Idle,
            onSignIn = {},
            onSignOut = {},
            onAcceptUpdate = {},
            onDismissUpdate = {},
            onAllowInstalls = {},
        )
    }
}
