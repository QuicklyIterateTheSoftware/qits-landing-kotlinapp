package eu.wohlben.qits.landing.web

import android.annotation.SuppressLint
import android.os.Build
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature

/**
 * Security hardening shared by every in-app WebView (`SignInScreen` and `WebAppScreen`).
 *
 * - No `addJavascriptInterface` anywhere in the app.
 * - File and content access disabled on both WebView and ServiceWorker settings.
 * - Mixed content refused (`MIXED_CONTENT_NEVER_ALLOW`).
 * - Multiple windows and JS-triggered popups disabled so `target="_blank"` routes through
 *   `shouldOverrideUrlLoading`.
 * - SSL errors are not overridden (Android WebView's default refusal stays in force).
 * - Web permissions (camera, microphone, geolocation) are denied by default.
 */
object WebSecurity {
    @SuppressLint("SetJavaScriptEnabled")
    fun harden(webView: WebView) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
        }
        configureDarkMode(webView.settings)
        hardenServiceWorkers()
    }

    /**
     * Configures WebView dark-mode behavior so CSS `prefers-color-scheme` follows the app's
     * day/night window theme (`android:isLightTheme`) without algorithmically inverting pages or
     * elements that explicitly choose light mode (qits-6173).
     */
    fun configureDarkMode(settings: WebSettings) {
        val action = WebDarkModePolicy.decide(
            sdkInt = Build.VERSION.SDK_INT,
            supportsAlgorithmicDarkening = WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING),
            supportsForceDark = WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK),
            supportsForceDarkStrategy = WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK_STRATEGY),
        )
        when (action) {
            WebDarkModeAction.DISABLE_ALGORITHMIC_DARKENING -> {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                    WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, false)
                }
            }
            WebDarkModeAction.LEGACY_WEB_THEME_ONLY_FORCE_DARK -> {
                applyLegacyWebThemeDarkMode(settings)
            }
            WebDarkModeAction.NONE -> Unit
        }
    }

    @Suppress("DEPRECATION")
    private fun applyLegacyWebThemeDarkMode(settings: WebSettings) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK_STRATEGY)) {
                WebSettingsCompat.setForceDark(settings, WebSettingsCompat.FORCE_DARK_AUTO)
                WebSettingsCompat.setForceDarkStrategy(
                    settings,
                    WebSettingsCompat.DARK_STRATEGY_WEB_THEME_DARKENING_ONLY,
                )
            }
        }
    }

    fun hardenServiceWorkers() {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE)) {
            val sw = ServiceWorkerControllerCompat.getInstance().serviceWorkerWebSettings
            if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_FILE_ACCESS)) {
                sw.allowFileAccess = false
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_CONTENT_ACCESS)) {
                sw.allowContentAccess = false
            }
        }
    }
}

/**
 * Base [WebChromeClient] that denies web permission and geolocation prompts by default.
 *
 * `SignInScreen` uses this directly; `WebAppScreen` subclasses it to opt in solely to
 * microphone capture on the exact trusted landing origin (qits-6071).
 */
open class HardenedWebChromeClient : WebChromeClient() {
    override fun onPermissionRequest(request: PermissionRequest) {
        request.deny()
    }

    override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
        callback.invoke(origin, false, false)
    }
}

/** Pure-Kotlin policy deciding how an in-app WebView follows the system color scheme (qits-6173). */
enum class WebDarkModeAction {
    /** Disable algorithmic darkening; CSS `prefers-color-scheme` tracks `android:isLightTheme`. */
    DISABLE_ALGORITHMIC_DARKENING,

    /** Legacy pre-Tiramisu WebView without simplified dark mode: web-theme-only force dark. */
    LEGACY_WEB_THEME_ONLY_FORCE_DARK,

    /** Required dark-mode WebView features are unavailable; leave WebView defaults untouched. */
    NONE,
}

object WebDarkModePolicy {
    fun decide(
        sdkInt: Int,
        supportsAlgorithmicDarkening: Boolean,
        supportsForceDark: Boolean,
        supportsForceDarkStrategy: Boolean,
    ): WebDarkModeAction = when {
        supportsAlgorithmicDarkening -> WebDarkModeAction.DISABLE_ALGORITHMIC_DARKENING
        sdkInt < Build.VERSION_CODES.TIRAMISU && supportsForceDark && supportsForceDarkStrategy ->
            WebDarkModeAction.LEGACY_WEB_THEME_ONLY_FORCE_DARK
        else -> WebDarkModeAction.NONE
    }
}

/** Pure-Kotlin policy deciding which WebView permission requests may be granted (qits-6071). */
object WebPermissionPolicy {
    /**
     * Returns true only when [origin] is the exact trusted landing origin for [domain] and every
     * requested resource is [PermissionRequest.RESOURCE_AUDIO_CAPTURE].
     */
    fun isAudioCaptureAllowed(
        origin: String?,
        resources: List<String>,
        domain: String,
        allowCleartextLocalhost: Boolean = false,
    ): Boolean {
        if (origin == null) return false
        if (!WebAddress.isTrustedLandingOrigin(origin, domain, allowCleartextLocalhost)) return false
        return resources.isNotEmpty() && resources.all { it == PermissionRequest.RESOURCE_AUDIO_CAPTURE }
    }
}

/**
 * Pure-Kotlin coordinator bridging WebView `onPermissionRequest` / `onPermissionRequestCanceled`
 * with Android's runtime `RECORD_AUDIO` permission flow (qits-6071).
 */
class WebMicrophonePermissionCoordinator<T : Any>(
    private val domain: String,
    private val allowCleartextLocalhost: Boolean = false,
    private val isWebViewActive: () -> Boolean,
    private val hasOsPermission: () -> Boolean,
    private val requestOsPermission: () -> Boolean,
    private val grant: (T) -> Unit,
    private val deny: (T) -> Unit,
) {
    private var pending: T? = null

    fun onPermissionRequest(request: T, origin: String?, resources: List<String>) {
        if (
            !isWebViewActive() ||
            !WebPermissionPolicy.isAudioCaptureAllowed(origin, resources, domain, allowCleartextLocalhost)
        ) {
            deny(request)
            return
        }
        if (hasOsPermission()) {
            grant(request)
            return
        }
        val previous = pending
        if (previous != null) {
            pending = null
            runCatching { deny(previous) }
        }
        pending = request
        val launched = runCatching { requestOsPermission() }.getOrDefault(false)
        if (!launched && pending === request) {
            pending = null
            runCatching { deny(request) }
        }
    }

    fun onOsPermissionResult(granted: Boolean) {
        val current = pending ?: return
        pending = null
        if (granted && isWebViewActive()) {
            grant(current)
        } else {
            deny(current)
        }
    }

    fun onPermissionRequestCanceled(request: T) {
        if (pending === request) {
            pending = null
        }
    }

    fun cancelPending() {
        val current = pending ?: return
        pending = null
        runCatching { deny(current) }
    }
}
