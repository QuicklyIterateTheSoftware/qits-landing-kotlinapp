package eu.wohlben.qits.landing.ui

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.auth.Callback
import eu.wohlben.qits.landing.web.HardenedWebChromeClient
import eu.wohlben.qits.landing.web.WebProxy
import eu.wohlben.qits.landing.web.WebSecurity
import java.io.ByteArrayInputStream

/**
 * The sign-in, in an in-app WebView routed through the process-wide [webProxy]: a Custom Tab is
 * the system browser, which cannot see an in-app tunnel. It opens [url] only once
 * `webProxy.supported && webProxy.appliedPort == proxyPort`; every URL the WebView is about to
 * load goes to [onNavigation] first, and the redirect to the loopback callback is never loaded.
 * [onPageFailed] hears of a page that did not load. While [exchanging] the code, it shows progress
 * over the page.
 */
@Composable
fun SignInScreen(
    url: String,
    proxyPort: Int?,
    webProxy: WebProxy,
    exchanging: Boolean,
    onNavigation: (String) -> Boolean,
    onPageFailed: (status: Int?) -> Unit,
    onCancel: () -> Unit,
) {
    BackHandler(onBack = onCancel)
    val navigation by rememberUpdatedState(onNavigation)
    val pageFailed by rememberUpdatedState(onPageFailed)
    Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when {
                !webProxy.supported ->
                    Notice(stringResource(R.string.sign_in_no_proxy), onCancel)
                else -> ProxiedWebView(
                    url = url,
                    proxyPort = proxyPort,
                    webProxy = webProxy,
                    onNavigation = { navigation(it) },
                    onPageFailed = { pageFailed(it) },
                    onCancel = onCancel,
                )
            }
            if (exchanging) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            }
        }
    }
}

@Composable
private fun Notice(text: String, onCancel: () -> Unit, busy: Boolean = false) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (busy) CircularProgressIndicator()
        Text(text = text, style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = onCancel) { Text(stringResource(R.string.sign_in_cancel)) }
    }
}

/**
 * Waits for [webProxy] to apply [proxyPort] before creating the WebView or loading [url]. While
 * the tunnel is down ([proxyPort] is null: the person looked at another app) the page stays, under
 * a notice: the register page shows a password only once, and the person may be putting it into
 * their password manager. [webProxy] keeps the previous rule in force and never clears it; once
 * the tunnel's next port is applied, only a page that did not load is loaded again.
 */
@Composable
private fun ProxiedWebView(
    url: String,
    proxyPort: Int?,
    webProxy: WebProxy,
    onNavigation: (String) -> Boolean,
    onPageFailed: (status: Int?) -> Unit,
    onCancel: () -> Unit,
) {
    val appliedPort by webProxy.appliedPort.collectAsState()
    val proxyReady = proxyPort != null && appliedPort == proxyPort
    var created by remember { mutableStateOf(false) }
    var page by remember { mutableStateOf<WebView?>(null) }
    var lastBackgroundColor by remember { mutableStateOf<Int?>(null) }
    val webBackgroundColor = MaterialTheme.colorScheme.background.toArgb()
    val client = remember(onCancel) { CallbackClient(onNavigation, onPageFailed, onRendererGone = { page?.destroy(); page = null; onCancel() }) }

    LaunchedEffect(proxyReady) {
        if (proxyReady) {
            created = true
            if (client.failed) {
                client.failed = false
                page?.reload()
            }
        }
    }

    if (created) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                WebView(context).apply {
                    setBackgroundColor(webBackgroundColor)
                    lastBackgroundColor = webBackgroundColor
                    WebSecurity.harden(this)
                    webViewClient = client
                    webChromeClient = HardenedWebChromeClient()
                    loadUrl(url)
                    page = this
                }
            },
            update = { webView ->
                if (lastBackgroundColor != webBackgroundColor) {
                    webView.setBackgroundColor(webBackgroundColor)
                    lastBackgroundColor = webBackgroundColor
                }
            },
            onRelease = {
                page = null
                lastBackgroundColor = null
                it.destroy()
            },
        )
    }
    if (!proxyReady) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Notice(stringResource(R.string.sign_in_waiting_for_tunnel), onCancel, busy = true)
        }
    }
}

/**
 * Hands every URL to the sign-in before the WebView loads it. A server redirect normally reaches
 * [shouldOverrideUrlLoading]; [shouldInterceptRequest] (a background thread) and [onPageStarted]
 * also catch it, so the loopback callback is never fetched. The sign-in handles it once.
 */
private class CallbackClient(
    private val onNavigation: (String) -> Boolean,
    private val onPageFailed: (status: Int?) -> Unit,
    private val onRendererGone: () -> Unit,
) : WebViewClient() {
    private val main = Handler(Looper.getMainLooper())

    /** Whether the page itself, not something in it, could not be loaded. */
    var failed = false

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (!request.isForMainFrame) return
        failed = true
        onPageFailed(null)
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
        if (request.isForMainFrame) onPageFailed(errorResponse.statusCode)
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        onNavigation(request.url.toString())

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        if (!Callback.isCallback(url)) return null
        main.post { onNavigation(url) }
        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        if (Callback.isCallback(url)) {
            view.stopLoading()
            onNavigation(url)
        }
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        onRendererGone()
        return true
    }
}
