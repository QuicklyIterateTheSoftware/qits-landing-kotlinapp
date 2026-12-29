package eu.wohlben.qits.landing.web

import android.os.Handler
import android.os.Looper
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import eu.wohlben.qits.landing.tunnel.TunnelController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * The single process-wide owner of WebView's [ProxyController] (qits-5870).
 *
 * Whenever [TunnelController.state] enters [TunnelController.State.Up], this sets the process-wide
 * WebView proxy rule to `127.0.0.1:<proxyPort>` with implicit bypass rules removed (so nothing
 * bypasses the tunnel) and never calls `clearProxyOverride` or `addDirect`. When the tunnel stops
 * or restarts, the previous (closed) proxy rule stays in place until replaced by the next port.
 *
 * [appliedPort] reflects the port Chromium has confirmed is in force; neither `SignInScreen` nor
 * `WebAppScreen` may create a `WebView` or load a URL until [supported] is true and
 * `appliedPort.value == tunnel.proxyPort`.
 */
class WebProxy(
    tunnelState: StateFlow<TunnelController.State>,
    scope: CoroutineScope,
    val supported: Boolean = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE),
    private val applyProxy: (port: Int, onApplied: () -> Unit) -> Unit = ::defaultApply,
    private val log: (String) -> Unit = {},
) {
    private val _appliedPort = MutableStateFlow<Int?>(null)
    val appliedPort: StateFlow<Int?> = _appliedPort.asStateFlow()

    private val generation = AtomicLong(0)

    init {
        if (supported) {
            scope.launch {
                tunnelState.collect { state ->
                    if (state is TunnelController.State.Up) {
                        apply(state.proxyPort)
                    }
                }
            }
        }
    }

    private fun apply(port: Int, onDone: () -> Unit = {}) {
        val gen = generation.incrementAndGet()
        applyProxy(port) {
            if (generation.get() == gen) {
                _appliedPort.value = port
                log("web-proxy: proxy override active on 127.0.0.1:$port")
            }
            onDone()
        }
    }

    /** Re-applies [port] even if [appliedPort] already matches it (used by device tests after a control clear). */
    internal fun reapply(port: Int, onDone: () -> Unit = {}) {
        if (!supported) return
        _appliedPort.value = null
        apply(port, onDone)
    }

    private companion object {
        fun defaultApply(port: Int, onApplied: () -> Unit) {
            val main = Handler(Looper.getMainLooper())
            main.post {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return@post
                val config = ProxyConfig.Builder()
                    .addProxyRule("127.0.0.1:$port")
                    .removeImplicitRules()
                    .build()
                ProxyController.getInstance().setProxyOverride(config, main::post, onApplied)
            }
        }
    }
}
