package eu.wohlben.qits.landing

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import eu.wohlben.qits.landing.auth.Callback
import eu.wohlben.qits.landing.ui.SignInScreen
import org.junit.After
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * TRIAL of qits-5870, never to be released: a real WebView over [TrialSite]. It ALWAYS fails, with its
 * results as the message, so that no release request that carries it can release. "ok" or "NO" says whether
 * the expectation held; the lines without either only tell.
 */
class WebAppTrialOnDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val report = mutableListOf<String>()
    private val site = TrialSite()
    private val activity by lazy { compose.activity }
    private var web: WebView? = null

    @After
    fun tearDown() {
        main { close() }
        override { done -> ProxyController.getInstance().clearProxyOverride(Runnable::run, done) }
        site.close()
    }

    @Test
    fun trial() {
        try {
            steps()
        } catch (e: Throwable) {
            report += "STOPPED: $e"
        }
        fail("the trial of qits-5870 always fails; its results:\n" + report.joinToString("\n"))
    }

    private fun steps() {
        report += "WebView ${WebViewCompat.getCurrentWebViewPackage(activity)?.versionName}"
        signIn()

        // From here on the proxy as the ticket would set it: localhost too, and never cleared.
        var tunnel = site.Door("tunnel-1")
        proxy(tunnel.port)
        val before = site.direct()
        open("${site.web}/")
        await("the page's stream and socket") { number("T.ticks") > 0 && number("T.sockets") > 0 }
        val first = site.hits.last { it.host == "qits.localhost" && it.path == "/" }
        check("the session cookie of the sign-in's WebView reaches the web app", "session" in first.cookies, "${first.cookies}")
        val resumed = ask("fetch('${site.idp}/idp/api/auth/resume', {method: 'POST', credentials: 'include'}).then((r) => r.text())")
        check("the remembered device reaches the idp from the web app's page", "device" in resumed, resumed)

        await("the worker answers") { ask(VIA_WORKER) == "worker-1-net" }
        check("the worker's own requests go through the tunnel", doors("/sw").all { it == "tunnel-1" }, "${doors("/sw")}")
        site.version = "2"
        val updated = took { ask("navigator.serviceWorker.getRegistration().then((r) => r.update()).then(() => 'asked')"); await("the new version") { ask(VIA_WORKER) == "worker-2-net" } }
        check("a new version of the worker arrives", updated != null, "$updated ms")
        check("nothing went around the tunnel so far", site.direct() == before, "${site.hits.filter { it.door == TrialSite.DIRECT }.drop(before)}")

        val born = js("T.born")
        tunnel.close()
        check("with the tunnel down the page gets nothing", ask("fetch('/down')").startsWith("error"))
        check("with the tunnel down the worker gets nothing", ask(VIA_WORKER).startsWith("error"))
        tunnel = site.Door("tunnel-2")
        reconnects("a restart of the tunnel", tunnel)

        shell("input keyevent KEYCODE_HOME")
        await("the app is left") { activity.lifecycle.currentState == Lifecycle.State.CREATED }
        tunnel.close()
        Thread.sleep(AWAY)
        tunnel = site.Door("tunnel-3")
        activity.getSystemService(ActivityManager::class.java).appTasks.first().moveToFront()
        reconnects("${AWAY / 1000} s in another app", tunnel)
        report += "visibility: ${js("T.seen.join()")}, failed tries of the stream: ${number("T.failed")}"
        check("it is still the same page", js("T.born") == born)
        check("nothing went around the tunnel at all", site.direct() == before, "${site.hits.filter { it.door == TrialSite.DIRECT }.drop(before)}")

        // What the sign-in's screen does when it goes, with the web app's page alive.
        override { done -> ProxyController.getInstance().clearProxyOverride(Runnable::run, done) }
        val page = ask("fetch('/cleared').then((r) => r.text())")
        val worker = ask(VIA_WORKER)
        check("once the proxy is cleared the requests go around it, and the trial sees that", site.direct() > before, "page: $page, worker: $worker")
        proxy(tunnel.port)
        signOut()
        tunnel.close()
    }

    /** The app's own screen. Its proxy setting leaves localhost out, so these requests show that "direct" is seen. */
    private fun signIn() {
        val door = site.Door("sign-in")
        var shown by mutableStateOf(true)
        var callback = false
        compose.setContent {
            if (shown) {
                SignInScreen(
                    url = "${site.idp}/idp/authorize",
                    proxyPort = door.port,
                    exchanging = false,
                    onNavigation = { url -> Callback.isCallback(url).also { if (it) callback = true } },
                    onPageFailed = { report += "the sign-in's page failed: $it" },
                    onCancel = {},
                )
            }
        }
        compose.waitUntil(WAIT) { callback }
        compose.runOnUiThread { shown = false }
        compose.waitForIdle()
        report += "the sign-in's requests came through: ${doors("/idp/authorize")}"
        door.close()
    }

    private fun close() {
        web?.let { (it.parent as? ViewGroup)?.removeView(it); it.destroy() }
        web = null
    }

    private fun signOut() {
        main { close() }
        val done = CountDownLatch(1)
        val whole = WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)
        main {
            if (whole) {
                WebStorageCompat.deleteBrowsingData(WebStorage.getInstance()) { done.countDown() }
            } else {
                WebStorage.getInstance().deleteAllData()
                CookieManager.getInstance().removeAllCookies { done.countDown() }
            }
        }
        check("the web data is deleted", done.await(WAIT, TimeUnit.MILLISECONDS), "deleteBrowsingData: $whole")
        open("${site.web}/empty")
        await("the empty page") { js("window.T ? 'yes' : ''") == "yes" }
        val left = ask(
            "Promise.all([navigator.serviceWorker.getRegistrations(), caches.keys()])" +
                ".then(([r, c]) => 'workers ' + r.length + ' caches ' + c.length + ' stored ' + localStorage.length)",
        )
        check("nothing is left of the web app", left == "workers 0 caches 0 stored 0", left)
        val cookies = site.hits.last { it.path == "/empty" }.cookies
        check("no cookie is left", cookies.isEmpty(), "$cookies")
    }

    /** The same page finds its stream, its socket and its worker again behind [door]. */
    private fun reconnects(after: String, door: TrialSite.Door) {
        val ticks = number("T.ticks")
        val sockets = number("T.sockets")
        proxy(door.port)
        val millis = took { await("the page reconnects after $after") { number("T.ticks") > ticks && number("T.sockets") > sockets } }
        check("the stream and the socket come back after $after", millis != null, "$millis ms")
        check("the worker too", ask(VIA_WORKER) == "worker-2-net")
    }

    private fun check(what: String, held: Boolean, detail: String = "") {
        report += (if (held) "ok " else "NO ") + what + if (detail.isEmpty()) "" else " ($detail)"
    }

    private fun doors(path: String): Set<String> = site.hits.filter { it.path.startsWith(path) }.map { it.door }.toSet()

    @SuppressLint("SetJavaScriptEnabled")
    private fun open(url: String) = main {
        web = WebView(activity).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = WebViewClient()
            activity.addContentView(this, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            loadUrl(url)
        }
    }

    private fun proxy(port: Int) {
        val config = ProxyConfig.Builder().addProxyRule("127.0.0.1:$port").removeImplicitRules().build()
        override { done -> ProxyController.getInstance().setProxyOverride(config, Runnable::run, done) }
    }

    /** Returns once the setting is in force. */
    private fun override(set: (Runnable) -> Unit) {
        val applied = CountDownLatch(1)
        main { set(Runnable { applied.countDown() }) }
        check(applied.await(WAIT, TimeUnit.MILLISECONDS)) { "the proxy setting did not come into force" }
    }

    /** The answer of [promise], or "error: ..." when it fails. */
    private fun ask(promise: String): String {
        val name = "a${SystemClock.elapsedRealtimeNanos()}"
        js("($promise).then((v) => { T.a.$name = String(v); }, (e) => { T.a.$name = 'error: ' + e; }), ''")
        var answer = ""
        await("an answer to $promise") { js("T.a.$name || ''").also { answer = it }.isNotEmpty() }
        return answer
    }

    private fun number(script: String): Int = js("String($script)").toIntOrNull() ?: 0

    /** A string expression's value; empty while there is no page yet. */
    private fun js(script: String): String {
        var value = ""
        val answered = CountDownLatch(1)
        main {
            web!!.evaluateJavascript(script) {
                value = it.orEmpty().removeSurrounding("\"").takeIf { text -> text != "null" }.orEmpty()
                answered.countDown()
            }
        }
        check(answered.await(WAIT, TimeUnit.MILLISECONDS)) { "the page does not answer to $script" }
        return value
    }

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    private fun took(block: () -> Unit): Long? {
        val from = SystemClock.elapsedRealtime()
        return try {
            block()
            SystemClock.elapsedRealtime() - from
        } catch (e: IllegalStateException) {
            null
        }
    }

    private fun await(what: String, met: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + WAIT
        while (!met()) {
            check(SystemClock.elapsedRealtime() < deadline) { "not within $WAIT ms: $what" }
            Thread.sleep(100)
        }
    }

    private companion object {
        const val WAIT = 20_000L
        const val AWAY = 20_000L
        const val VIA_WORKER = "fetch('/from-sw').then((r) => r.text())"
    }
}
