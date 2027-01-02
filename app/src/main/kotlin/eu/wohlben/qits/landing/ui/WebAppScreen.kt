package eu.wohlben.qits.landing.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.integrations.android.voice.VoiceAgentRef
import eu.wohlben.qits.integrations.android.voice.VoiceLiveState
import eu.wohlben.qits.landing.web.HardenedWebChromeClient
import eu.wohlben.qits.landing.web.NavigationAction
import eu.wohlben.qits.landing.web.WebAddress
import eu.wohlben.qits.landing.web.WebMicrophonePermissionCoordinator
import eu.wohlben.qits.landing.web.WebProxy
import eu.wohlben.qits.landing.web.WebPullToRefresh
import eu.wohlben.qits.landing.web.WebPullToRefreshGesture
import eu.wohlben.qits.landing.web.WebSecurity
import eu.wohlben.qits.landing.web.WebSession
import eu.wohlben.qits.landing.web.WebVoiceBridge
import eu.wohlben.qits.landing.web.WebVoiceHint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The web landing app inside a hardened in-app [WebView] routed through [webProxy] (qits-5870).
 *
 * Kept mounted above the tab switch while signed in so switching tabs or backgrounding preserves
 * the live page without reloading. Never creates a [WebView] or loads a URL until
 * `webProxy.supported && appliedPort == tunnel.proxyPort`. Signals [WebView.setNetworkAvailable]
 * as soon as [tunnelState] leaves `Up` (even while backgrounded) and again only after the new
 * proxy port is active, so Chromium dispatches `window` `online` after the proxy is ready.
 */
@Composable
fun WebAppScreen(
    domain: String,
    url: String,
    navigateRequest: Pair<Long, String>?,
    tunnelState: StateFlow<TunnelController.State>,
    webProxy: WebProxy,
    webSession: WebSession?,
    visible: Boolean,
    onUrlChanged: (String) -> Unit,
    onBackToNative: () -> Unit,
    modifier: Modifier = Modifier,
    allowCleartextLocalhost: Boolean = false,
    onWebViewChanged: (WebView?) -> Unit = {},
    activeVoiceAgentId: String? = null,
    voiceState: VoiceLiveState? = null,
    voicePermissionError: VoiceLiveState.Error? = null,
    onStartNativeVoice: ((VoiceAgentRef) -> Unit)? = null,
    onStopNativeVoice: ((Boolean) -> Unit)? = null,
    onToggleNativeVoiceMute: (() -> Unit)? = null,
    onSetNativeVoiceMuted: ((Boolean) -> Unit)? = null,
) {
    if (!webProxy.supported) {
        BackHandler(enabled = visible, onBack = onBackToNative)
        if (visible) {
            Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.web_no_proxy),
                    modifier = Modifier.padding(24.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        return
    }

    val tunnel by tunnelState.collectAsState()
    val appliedPort by webProxy.appliedPort.collectAsState()
    val proxyPort = (tunnel as? TunnelController.State.Up)?.proxyPort
    val proxyReady = proxyPort != null && appliedPort == proxyPort

    val context = LocalContext.current
    val host = remember { WebViewHost() }
    val latestVisible by rememberUpdatedState(visible)
    val latestProxyReady by rememberUpdatedState(proxyReady)
    val latestContext by rememberUpdatedState(context)
    val latestOnUrlChanged by rememberUpdatedState(onUrlChanged)
    val latestOnBackToNative by rememberUpdatedState(onBackToNative)
    val latestOnWebViewChanged by rememberUpdatedState(onWebViewChanged)
    val spinnerColor = MaterialTheme.colorScheme.primary.toArgb()
    val spinnerBackground = MaterialTheme.colorScheme.surfaceContainerHigh.toArgb()
    val webBackgroundColor = MaterialTheme.colorScheme.background.toArgb()

    var recreateCount by remember { mutableIntStateOf(0) }
    var downloadUnsupported by remember { mutableStateOf(false) }
    var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        host.micCoordinator?.onOsPermissionResult(granted)
    }
    val latestMicPermissionLauncher by rememberUpdatedState(micPermissionLauncher)
    val micCoordinator = remember(domain, allowCleartextLocalhost) {
        WebMicrophonePermissionCoordinator<PermissionRequest>(
            domain = domain,
            allowCleartextLocalhost = allowCleartextLocalhost,
            isWebViewActive = { latestVisible && host.webView != null && !host.destroyedBySession },
            hasOsPermission = {
                ContextCompat.checkSelfPermission(latestContext, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
            },
            requestOsPermission = {
                try {
                    latestMicPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    true
                } catch (_: ActivityNotFoundException) {
                    false
                } catch (_: SecurityException) {
                    false
                } catch (_: IllegalStateException) {
                    false
                }
            },
            grant = { it.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) },
            deny = { it.deny() },
        ).also { host.micCoordinator = it }
    }

    val effectiveVoiceState = when {
        voiceState == null -> voicePermissionError
        voiceState is VoiceLiveState.Idle && voicePermissionError != null -> voicePermissionError
        else -> voiceState
    }
    val latestVoiceState by rememberUpdatedState(effectiveVoiceState ?: VoiceLiveState.Idle)
    val latestOnStartNativeVoice by rememberUpdatedState(onStartNativeVoice)
    val latestOnStopNativeVoice by rememberUpdatedState(onStopNativeVoice)
    val latestOnToggleNativeVoiceMute by rememberUpdatedState(onToggleNativeVoiceMute)
    val latestOnSetNativeVoiceMuted by rememberUpdatedState(onSetNativeVoiceMuted)
    val voiceBridgeEnabled = onStartNativeVoice != null && onStopNativeVoice != null
    val voiceBridge = remember(domain, allowCleartextLocalhost, voiceBridgeEnabled) {
        if (!voiceBridgeEnabled) {
            null
        } else {
            WebVoiceBridge(
                domain = domain,
                allowCleartextLocalhost = allowCleartextLocalhost,
                currentState = { latestVoiceState },
                onStart = { latestOnStartNativeVoice?.invoke(it) },
                onStop = { latestOnStopNativeVoice?.invoke(it) },
                onToggleMute = { latestOnToggleNativeVoiceMute?.invoke() },
                onSetMuted = { latestOnSetNativeVoiceMuted?.invoke(it) },
            )
        }
    }

    val normalizedVoiceAgentId = (activeVoiceAgentId ?: voiceState?.activeAgentId)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    SideEffect {
        host.currentUrl = url
        host.micCoordinator = micCoordinator
        host.activeVoiceAgentId = normalizedVoiceAgentId
        host.voiceBridge = voiceBridge
    }

    DisposableEffect(voiceBridge) {
        onDispose {
            voiceBridge?.detachReply()
        }
    }

    DisposableEffect(voiceBridge, effectiveVoiceState) {
        if (voiceBridge != null && effectiveVoiceState != null) {
            voiceBridge.onStateChanged(effectiveVoiceState)
        }
        onDispose {}
    }

    DisposableEffect(normalizedVoiceAgentId, domain, allowCleartextLocalhost) {
        host.activeVoiceAgentId = normalizedVoiceAgentId
        val view = host.webView
        if (view != null && !host.destroyedBySession &&
            WebAddress.isTrustedLandingUrl(view.url, domain, allowCleartextLocalhost)
        ) {
            view.evaluateJavascript(WebVoiceHint.script(normalizedVoiceAgentId), null)
        }
        onDispose {}
    }

    val fileChooserLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val callback = pendingFileCallback
        pendingFileCallback = null
        callback?.onReceiveValue(extractFileChooserUris(result.resultCode, result.data))
    }

    fun destroyCurrentWebView() {
        host.micCoordinator?.cancelPending()
        host.voiceBridge?.detachReply()
        host.refreshLayout?.isRefreshing = false
        host.refreshLayout?.isEnabled = false
        val view = host.webView ?: return
        host.webView = null
        host.lastBackgroundColor = null
        host.isOnline = false
        host.lastOnlinePort = null
        latestOnWebViewChanged(null)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            runCatching { WebViewCompat.removeWebMessageListener(view, WebVoiceBridge.JS_OBJECT_NAME) }
        }
        view.stopLoading()
        view.clearCache(true)
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
    }

    DisposableEffect(Unit) {
        onDispose {
            pendingFileCallback?.onReceiveValue(null)
            pendingFileCallback = null
            host.micCoordinator?.cancelPending()
        }
    }

    DisposableEffect(micCoordinator) {
        onDispose {
            micCoordinator.cancelPending()
        }
    }

    DisposableEffect(webSession) {
        val unregister = webSession?.registerWebView {
            host.destroyedBySession = true
            destroyCurrentWebView()
        }
        onDispose {
            unregister?.invoke()
            destroyCurrentWebView()
        }
    }

    BackHandler(enabled = visible) {
        val view = host.webView
        if (view != null && view.canGoBack()) {
            view.goBack()
        } else {
            latestOnBackToNative()
        }
    }

    // Tracks tunnel + proxy state directly on Android's main Looper (independent of Compose's
    // frame clock) so setNetworkAvailable(false) runs even while the Activity is stopped in the
    // background and setNetworkAvailable(true) runs only once the new proxy port is active.
    DisposableEffect(tunnelState, webProxy) {
        val networkScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        networkScope.launch {
            combine(tunnelState, webProxy.appliedPort) { state, applied ->
                val port = (state as? TunnelController.State.Up)?.proxyPort
                if (port != null && applied == port) port else null
            }.collect { readyPort ->
                if (readyPort == null) {
                    host.refreshLayout?.isRefreshing = false
                    host.refreshLayout?.isEnabled = false
                } else {
                    host.refreshLayout?.isEnabled =
                        latestVisible && host.webView != null && !host.destroyedBySession
                }
                val view = host.webView ?: return@collect
                if (readyPort == null) {
                    if (host.isOnline) {
                        view.setNetworkAvailable(false)
                        host.isOnline = false
                    }
                } else {
                    if (!host.isOnline) {
                        view.setNetworkAvailable(true)
                        host.isOnline = true
                    } else if (host.lastOnlinePort != null && host.lastOnlinePort != readyPort) {
                        view.setNetworkAvailable(false)
                        view.setNetworkAvailable(true)
                    }
                    host.lastOnlinePort = readyPort
                }
            }
        }
        onDispose {
            networkScope.cancel()
        }
    }

    fun syncWebView(
        container: FrameLayout,
        activeProxyPort: Int?,
        isProxyReady: Boolean,
        request: Pair<Long, String>?,
        backgroundColor: Int,
    ) {
        if (request != null && request.first != host.handledNavigateSeq) {
            host.handledNavigateSeq = request.first
            host.pendingUrl = request.second
        }
        if (!isProxyReady || host.destroyedBySession) return
        val existing = host.webView
        if (existing == null) {
            val created = WebView(container.context).apply {
                setBackgroundColor(backgroundColor)
                WebSecurity.harden(this)
                val originRules = WebAddress.trustedLandingOriginRules(domain, allowCleartextLocalhost)
                if (host.voiceBridge != null && originRules.isNotEmpty() &&
                    WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
                ) {
                    WebViewCompat.addWebMessageListener(
                        this,
                        WebVoiceBridge.JS_OBJECT_NAME,
                        originRules,
                    ) { view, message, sourceOrigin, isMainFrame, replyProxy ->
                        if (host.destroyedBySession || view !== host.webView) return@addWebMessageListener
                        host.voiceBridge?.onWebMessage(
                            rawMessage = message.data,
                            sourceOrigin = sourceOrigin.toString(),
                            isMainFrame = isMainFrame,
                            reply = { payload ->
                                if (!host.destroyedBySession && view === host.webView) {
                                    runCatching { replyProxy.postMessage(payload) }
                                }
                            },
                        )
                    }
                }
                webViewClient = LandingWebViewClient(
                    domain = domain,
                    allowCleartextLocalhost = allowCleartextLocalhost,
                    activeVoiceAgentId = { host.activeVoiceAgentId },
                    onUntrustedPage = { host.voiceBridge?.detachReply() },
                    onInDomainUrl = { latestOnUrlChanged(it) },
                    onLoadSettled = { settled ->
                        if (settled === host.webView) {
                            host.refreshLayout?.isRefreshing = false
                        }
                    },
                    onRendererGone = { dead ->
                        if (dead === host.webView) {
                            host.micCoordinator?.cancelPending()
                            host.voiceBridge?.detachReply()
                            host.refreshLayout?.isRefreshing = false
                            host.refreshLayout?.isEnabled = false
                            host.webView = null
                            host.lastBackgroundColor = null
                            host.isOnline = false
                            host.lastOnlinePort = null
                            latestOnWebViewChanged(null)
                            (dead.parent as? ViewGroup)?.removeView(dead)
                            dead.destroy()
                            host.pendingUrl = host.currentUrl
                            recreateCount++
                        }
                    },
                )
                webChromeClient = object : HardenedWebChromeClient() {
                    override fun onPermissionRequest(request: PermissionRequest) {
                        val coordinator = host.micCoordinator
                        if (coordinator == null) {
                            request.deny()
                            return
                        }
                        coordinator.onPermissionRequest(
                            request = request,
                            origin = request.origin?.toString(),
                            resources = request.resources?.toList().orEmpty(),
                        )
                    }

                    override fun onPermissionRequestCanceled(request: PermissionRequest) {
                        host.micCoordinator?.onPermissionRequestCanceled(request)
                    }

                    override fun onShowFileChooser(
                        webView: WebView,
                        filePathCallback: ValueCallback<Array<Uri>>,
                        fileChooserParams: FileChooserParams,
                    ): Boolean {
                        pendingFileCallback?.onReceiveValue(null)
                        pendingFileCallback = filePathCallback
                        val chooserIntent = fileChooserParams.createIntent().apply {
                            if (fileChooserParams.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                            }
                        }
                        try {
                            fileChooserLauncher.launch(chooserIntent)
                        } catch (_: ActivityNotFoundException) {
                            pendingFileCallback = null
                            filePathCallback.onReceiveValue(null)
                        } catch (_: SecurityException) {
                            pendingFileCallback = null
                            filePathCallback.onReceiveValue(null)
                        }
                        return true
                    }
                }
                setDownloadListener { _, _, _, _, _ ->
                    downloadUnsupported = true
                }
            }
            container.removeAllViews()
            container.addView(
                created,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            host.webView = created
            host.lastBackgroundColor = backgroundColor
            host.isOnline = true
            host.lastOnlinePort = activeProxyPort
            latestOnWebViewChanged(created)
            val target = host.pendingUrl ?: host.currentUrl
            host.pendingUrl = null
            if (target.isNotEmpty()) {
                created.loadUrl(target)
            }
        } else {
            if (host.lastBackgroundColor != backgroundColor) {
                existing.setBackgroundColor(backgroundColor)
                host.lastBackgroundColor = backgroundColor
            }
            val target = host.pendingUrl
            if (target != null) {
                host.pendingUrl = null
                existing.loadUrl(target)
            }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                WebViewSwipeRefreshLayout(context).apply {
                    webViewProvider = { host.webView }
                    setColorSchemeColors(spinnerColor)
                    setProgressBackgroundColorSchemeColor(spinnerBackground)
                    setOnRefreshListener {
                        val view = host.webView
                        if (!latestProxyReady || host.destroyedBySession || view == null) {
                            isRefreshing = false
                            return@setOnRefreshListener
                        }
                        val current = view.url
                        if (!current.isNullOrBlank()) {
                            view.reload()
                        } else if (host.currentUrl.isNotEmpty()) {
                            view.loadUrl(host.currentUrl)
                        } else {
                            isRefreshing = false
                        }
                    }
                    visibility = if (visible) View.VISIBLE else View.INVISIBLE
                    host.refreshLayout = this
                }
            },
            update = { refreshLayout ->
                host.refreshLayout = refreshLayout
                host.recreateGeneration = recreateCount
                refreshLayout.visibility = if (visible) View.VISIBLE else View.INVISIBLE
                refreshLayout.setColorSchemeColors(spinnerColor)
                refreshLayout.setProgressBackgroundColorSchemeColor(spinnerBackground)
                host.currentUrl = url
                host.activeVoiceAgentId = normalizedVoiceAgentId
                syncWebView(refreshLayout.contentFrame, proxyPort, proxyReady, navigateRequest, webBackgroundColor)
                val canRefresh = visible && proxyReady && host.webView != null && !host.destroyedBySession
                refreshLayout.isEnabled = canRefresh
                if (!canRefresh) {
                    refreshLayout.isRefreshing = false
                }
            },
        )
        if (visible && !proxyReady) {
            Surface(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator()
                    Text(
                        text = stringResource(R.string.web_waiting_for_tunnel),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        if (visible && downloadUnsupported) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 4.dp,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.web_download_unsupported),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    TextButton(onClick = { downloadUnsupported = false }) {
                        Text(stringResource(R.string.dismiss))
                    }
                }
            }
        }
    }
}

private class WebViewHost {
    var webView: WebView? = null
    var lastBackgroundColor: Int? = null
    var refreshLayout: WebViewSwipeRefreshLayout? = null
    var isOnline: Boolean = false
    var lastOnlinePort: Int? = null
    var handledNavigateSeq: Long = 0L
    var pendingUrl: String? = null
    var currentUrl: String = ""
    var recreateGeneration: Int = 0
    var destroyedBySession: Boolean = false
    var micCoordinator: WebMicrophonePermissionCoordinator<PermissionRequest>? = null
    var activeVoiceAgentId: String? = null
    var voiceBridge: WebVoiceBridge? = null
}

private class WebViewSwipeRefreshLayout(context: Context) : SwipeRefreshLayout(context) {
    val contentFrame: FrameLayout = FrameLayout(context)
    var webViewProvider: () -> WebView? = { null }
    private val gesture = WebPullToRefreshGesture(ViewConfiguration.get(context).scaledTouchSlop.toFloat())

    init {
        addView(
            contentFrame,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        setOnChildScrollUpCallback { _, _ ->
            val webView = webViewProvider() ?: return@setOnChildScrollUpCallback true
            gesture.isBlockedByChild(
                webViewScrollY = webView.scrollY,
                webViewCanScrollUp = webView.canScrollVertically(-1),
            )
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val seq = gesture.onDown(ev.x, ev.y)
                val webView = webViewProvider()
                if (!isRefreshing && webView != null && webView.scrollY == 0 && !webView.canScrollVertically(-1)) {
                    val localX = ev.x - contentFrame.left - webView.left
                    val localY = ev.y - contentFrame.top - webView.top
                    webView.evaluateJavascript(WebPullToRefresh.scrollBlockProbeScript(localX, localY)) { raw ->
                        gesture.onProbeResult(seq, raw)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                gesture.onPointerDown()
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!gesture.onMove(ev.x, ev.y)) {
                    return false
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                gesture.onUpOrCancel()
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            gesture.onUpOrCancel()
        }
        return super.onTouchEvent(ev)
    }
}

private class LandingWebViewClient(
    private val domain: String,
    private val allowCleartextLocalhost: Boolean,
    private val activeVoiceAgentId: () -> String?,
    private val onUntrustedPage: () -> Unit,
    private val onInDomainUrl: (String) -> Unit,
    private val onLoadSettled: (WebView) -> Unit,
    private val onRendererGone: (WebView) -> Unit,
) : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val target = request.url.toString()
        return when (WebAddress.classify(target, domain, allowCleartextLocalhost)) {
            NavigationAction.IN_APP -> false
            NavigationAction.EXTERNAL_BROWSER -> {
                openExternalBrowser(view.context, target)
                true
            }
            NavigationAction.BLOCK -> true
        }
    }

    override fun onPageCommitVisible(view: WebView, url: String) {
        rememberIfInDomain(url)
        pushVoiceHintIfTrusted(view, url)
    }

    override fun onPageFinished(view: WebView, url: String) {
        rememberIfInDomain(url)
        pushVoiceHintIfTrusted(view, url)
        onLoadSettled(view)
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (request.isForMainFrame) {
            onLoadSettled(view)
        }
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
        if (request.isForMainFrame) {
            onLoadSettled(view)
        }
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
        rememberIfInDomain(url)
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        onRendererGone(view)
        return true
    }

    private fun rememberIfInDomain(url: String) {
        if (WebAddress.isInDomain(url, domain, allowCleartextLocalhost)) {
            onInDomainUrl(url)
        }
    }

    private fun pushVoiceHintIfTrusted(view: WebView, pageUrl: String) {
        if (!WebAddress.isTrustedLandingUrl(pageUrl, domain, allowCleartextLocalhost)) {
            onUntrustedPage()
            return
        }
        val currentUrl = view.url
        if (currentUrl != null && !WebAddress.isTrustedLandingUrl(currentUrl, domain, allowCleartextLocalhost)) {
            onUntrustedPage()
            return
        }
        view.evaluateJavascript(WebVoiceHint.script(activeVoiceAgentId()), null)
    }
}

private fun openExternalBrowser(context: Context, url: String) {
    val externalIntent = Intent(Intent.ACTION_VIEW, url.toUri()).apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(externalIntent)
    } catch (_: ActivityNotFoundException) {
        // No external browser available on this device.
    }
}

internal fun extractFileChooserUris(resultCode: Int, data: Intent?): Array<Uri>? {
    if (resultCode != Activity.RESULT_OK || data == null) return null
    val raw = buildList {
        val clipData = data.clipData
        if (clipData != null && clipData.itemCount > 0) {
            for (i in 0 until clipData.itemCount) {
                clipData.getItemAt(i).uri?.let(::add)
            }
        }
        if (isEmpty()) {
            data.data?.let(::add)
        }
        if (isEmpty()) {
            WebChromeClient.FileChooserParams.parseResult(resultCode, data)?.let(::addAll)
        }
    }
    return WebAddress.filterFileChooserUris(raw) { it.scheme }
        .takeIf { it.isNotEmpty() }
        ?.toTypedArray()
}
