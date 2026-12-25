package eu.wohlben.qits.landing.update

import eu.wohlben.qits.landing.auth.NotSignedInException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * Hands a verified APK to the system installer. The real one is [SystemApkInstaller] (a
 * `PackageInstaller` session); it needs Android, so the unit tests use a fake.
 */
interface ApkInstaller {
    /** Whether the person allowed this app to install unknown apps. */
    fun canInstall(): Boolean

    /** Starts the install; the system may ask the person to confirm. Blocking. */
    fun install(apk: File)
}

/** Where the update stands, for the UI. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val version: String) : UpdateState

    /**
     * Nobody is signed in, or the store refused the sign-in: the store serves updates to a
     * signed-in person only (qits-5197), so the UI says "Sign in to get updates".
     */
    data object NeedsSignIn : UpdateState

    /** A newer release: the UI offers it. */
    data class Available(val release: ApkRelease) : UpdateState

    /** The person said yes, but this app may not install unknown apps yet. */
    data class NeedsPermission(val release: ApkRelease) : UpdateState
    data class Downloading(val release: ApkRelease, val bytes: Long) : UpdateState

    /** Handed to the system installer, which may ask the person to confirm. */
    data class Installing(val release: ApkRelease) : UpdateState
    data class Failed(val reason: String) : UpdateState
}

/**
 * The self-update (owner decision 1: no Play Store, ever). [check] on start reads latest.json from
 * the apk store on the inside, with the sign-in; when it is newer the UI offers it, and [accept]
 * downloads it, checks its size and sha256 and hands it to [installer]. While [signedIn] says no,
 * neither asks the store: the state is [UpdateState.NeedsSignIn], and so it is when the store
 * refuses the session. [beforeInstall] runs right before the hand-over, which kills the process:
 * the app uses it to let an in-flight token call save its rotated refresh token first.
 */
class SelfUpdate(
    private val checker: UpdateChecker,
    private val downloader: ApkDownloader,
    private val installer: ApkInstaller,
    private val downloads: File,
    private val scope: CoroutineScope,
    private val beforeInstall: () -> Unit = {},
    private val signedIn: () -> Boolean = { true },
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    /**
     * Reads latest.json, unless an update is already on its way or waits for the person to come
     * back from the "install unknown apps" setting (the UI then calls [accept] again).
     */
    fun check() {
        when (_state.value) {
            is UpdateState.Checking, is UpdateState.NeedsPermission, is UpdateState.Downloading, is UpdateState.Installing -> return
            else -> Unit
        }
        if (!signedIn()) {
            _state.value = UpdateState.NeedsSignIn
            return
        }
        _state.value = UpdateState.Checking
        scope.launch {
            _state.value = when (val found = checker.check()) {
                is UpdateCheck.Available -> UpdateState.Available(found.release)
                is UpdateCheck.UpToDate -> UpdateState.UpToDate(found.release.version)
                UpdateCheck.NeedsSignIn -> UpdateState.NeedsSignIn
                is UpdateCheck.Failed -> {
                    log("update: $found")
                    UpdateState.Failed(found.reason)
                }
            }
        }
    }

    /** The person said yes: download, verify and install, or ask for the permission first. */
    fun accept() {
        val release = when (val current = _state.value) {
            is UpdateState.Available -> current.release
            is UpdateState.NeedsPermission -> current.release
            else -> return
        }
        if (!signedIn()) {
            _state.value = UpdateState.NeedsSignIn
            return
        }
        if (!installer.canInstall()) {
            _state.value = UpdateState.NeedsPermission(release)
            return
        }
        _state.value = UpdateState.Downloading(release, 0)
        scope.launch {
            try {
                downloads.listFiles()?.forEach { it.delete() }
                val apk = downloader.download(release, File(downloads, "$APK_NAME-${release.versionCode}.apk")) { bytes ->
                    _state.value = UpdateState.Downloading(release, bytes)
                }
                _state.value = UpdateState.Installing(release)
                beforeInstall()
                installer.install(apk)
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotSignedInException) {
                log("update: the store wants a sign-in")
                _state.value = UpdateState.NeedsSignIn
            } catch (e: Exception) {
                log("update: $e")
                _state.value = UpdateState.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** The person said not now: the offer comes back on the next start. */
    fun dismiss() {
        when (_state.value) {
            is UpdateState.Available, is UpdateState.NeedsPermission, is UpdateState.Failed -> _state.value = UpdateState.Idle
            else -> Unit
        }
    }

    /** The system installer's answer, from [InstallResultReceiver]. */
    fun installFinished(success: Boolean, message: String?) {
        if (_state.value !is UpdateState.Installing) return
        _state.value = if (success) UpdateState.Idle else UpdateState.Failed(message ?: "the install did not complete")
    }
}
