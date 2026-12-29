package eu.wohlben.qits.landing.web

import android.annotation.SuppressLint
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.ServiceWorkerControllerCompat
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
        hardenServiceWorkers()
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

/** Base [WebChromeClient] that denies web permission and geolocation prompts. */
open class HardenedWebChromeClient : WebChromeClient() {
    override fun onPermissionRequest(request: PermissionRequest) {
        request.deny()
    }

    override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
        callback.invoke(origin, false, false)
    }
}
