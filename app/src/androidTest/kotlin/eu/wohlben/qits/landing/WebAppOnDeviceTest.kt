package eu.wohlben.qits.landing

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProxyController
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewFeature
import eu.wohlben.qits.landing.auth.Callback
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.ui.QitsTheme
import eu.wohlben.qits.landing.ui.SignInScreen
import eu.wohlben.qits.landing.ui.WebAppScreen
import eu.wohlben.qits.landing.ui.extractFileChooserUris
import eu.wohlben.qits.landing.web.HardenedWebChromeClient
import eu.wohlben.qits.landing.web.NavigationAction
import eu.wohlben.qits.landing.web.StoredPendingClear
import eu.wohlben.qits.landing.web.WebAddress
import eu.wohlben.qits.landing.web.WebProxy
import eu.wohlben.qits.landing.web.WebSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * End-to-end device test for qits-5870: exercises [WebProxy], [SignInScreen], [WebAppScreen],
 * [WebSession], and [WebAddress] on a real Android WebView over [WebAppTestSite].
 */
class WebAppOnDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val activity by lazy { compose.activity }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val site = WebAppTestSite()
    private val doorsToClose = mutableListOf<WebAppTestSite.Door>()
    private var inspectWeb: WebView? = null

    @After
    fun tearDown() {
        doorsToClose.forEach { runCatching { it.close() } }
        main {
            inspectWeb?.let {
                (it.parent as? ViewGroup)?.removeView(it)
                it.destroy()
            }
            inspectWeb = null
        }
        val cleared = CountDownLatch(1)
        main {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                ProxyController.getInstance().clearProxyOverride(Runnable::run) { cleared.countDown() }
            } else {
                cleared.countDown()
            }
        }
        cleared.await(WAIT, TimeUnit.MILLISECONDS)
        wipeAllWebData()
        activity.deleteSharedPreferences(PREFS_NAME)
        scope.cancel()
        site.close()
    }

    @Test
    fun webAppFlowsThroughProxyReconnectsAfterBackgroundAndWipesOffline() {
        assumeTrue("WebView PROXY_OVERRIDE required", WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE))

        val tunnelState = MutableStateFlow<TunnelController.State>(TunnelController.State.Stopped)
        val webProxy = WebProxy(tunnelState, scope)
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val pendingStore = StoredPendingClear(prefs)
        val webSession = WebSession(
            logoutUrl = "${site.idp}/idp/api/auth/logout".toHttpUrl(),
            http = OkHttpClient(),
            isTunnelUp = { tunnelState.value is TunnelController.State.Up },
            pendingStore = pendingStore,
            scope = scope,
        )

        // 1. SignInScreen through WebProxy: /idp/authorize goes strictly through the tunnel door,
        //    ZERO direct hits, and leaving SignInScreen does not clear the proxy override.
        val signInDoor = openDoor("sign-in")
        tunnelState.value = TunnelController.State.Up(signInDoor.port)
        var showSignIn by mutableStateOf(true)
        var showWeb by mutableStateOf(false)
        var callbackHit = false
        var activeWebView: WebView? = null

        compose.setContent {
            QitsTheme {
                if (showSignIn) {
                    SignInScreen(
                        url = "${site.idp}/idp/authorize",
                        proxyPort = signInDoor.port,
                        webProxy = webProxy,
                        exchanging = false,
                        onNavigation = { url -> Callback.isCallback(url).also { if (it) callbackHit = true } },
                        onPageFailed = {},
                        onCancel = {},
                    )
                }
                if (showWeb) {
                    WebAppScreen(
                        domain = "localhost",
                        url = "${site.web}/",
                        navigateRequest = null,
                        tunnelState = tunnelState,
                        webProxy = webProxy,
                        webSession = webSession,
                        visible = true,
                        onUrlChanged = {},
                        onBackToNative = {},
                        allowCleartextLocalhost = true,
                        onWebViewChanged = { activeWebView = it },
                    )
                }
            }
        }

        compose.waitUntil(WAIT) { callbackHit }
        compose.runOnUiThread { showSignIn = false }
        compose.waitForIdle()
        assertEquals("sign-in requests must use only sign-in door", setOf("sign-in"), doors("/idp/authorize"))
        assertEquals("zero direct hits during sign-in", 0, site.direct())
        assertEquals("leaving SignInScreen must keep WebProxy rule intact", signInDoor.port, webProxy.appliedPort.value)
        signInDoor.close()

        // 2. WebAppScreen carries sign-in cookies to web app and idp, service worker fetches go
        //    strictly through tunnel and updates v1 -> v2, and tunnel down fails both cleanly.
        val tunnel1 = openDoor("tunnel-1")
        tunnelState.value = TunnelController.State.Up(tunnel1.port)
        await("WebProxy applies tunnel-1") { webProxy.appliedPort.value == tunnel1.port }

        compose.runOnUiThread { showWeb = true }
        compose.waitUntil(WAIT) { activeWebView != null }
        compose.waitForIdle()
        val web = activeWebView!!

        // Verify security hardening on the live WebView.
        main {
            assertFalse(web.settings.allowFileAccess)
            assertFalse(web.settings.allowContentAccess)
            assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, web.settings.mixedContentMode)
            assertFalse(web.settings.javaScriptCanOpenWindowsAutomatically)
            assertFalse(web.settings.supportMultipleWindows())
            assertTrue(web.settings.mediaPlaybackRequiresUserGesture)
        }

        await("page stream, socket, and lost-socket connect") {
            number(web, "T.ticks") > 0 && number(web, "T.sockets") > 0 && number(web, "T.lostSockets") > 0
        }
        val firstHit = site.hits.last { it.host == "qits.localhost" && it.path == "/" }
        assertTrue("session cookie must reach web app: ${firstHit.cookies}", "session" in firstHit.cookies)
        val resumed = ask(web, "fetch('${site.idp}/idp/api/auth/resume', {method: 'POST', credentials: 'include'}).then((r) => r.text())")
        assertTrue("remembered device cookie must reach idp: $resumed", "device" in resumed)

        await("service worker v1 answers") { ask(web, VIA_WORKER) == "worker-1-net" }
        assertTrue("worker requests must use tunnel-1: ${doors("/sw")}", doors("/sw").all { it == "tunnel-1" })
        site.version = "2"
        ask(web, "navigator.serviceWorker.getRegistration().then((r) => r.update()).then(() => 'asked')")
        await("service worker updates to v2") { ask(web, VIA_WORKER) == "worker-2-net" }
        assertEquals("zero direct hits through SW update", 0, site.direct())

        val born = js(web, "T.born")
        tunnelState.value = TunnelController.State.Stopped
        tunnel1.close()
        assertTrue("page fetch must fail while tunnel down", ask(web, "fetch('/down')").startsWith("error"))
        assertTrue("worker fetch must fail while tunnel down", ask(web, VIA_WORKER).startsWith("error"))
        await("reconnecting-socket enters lost state while offline") { js(web, "T.lostState") == "lost" }

        // 3a. Tunnel restart: stream, regular socket, lost-state socket (via window online event),
        //     and service worker all reconnect on the same page.
        val ticksBeforeRestart = number(web, "T.ticks")
        val socketsBeforeRestart = number(web, "T.sockets")
        val lostBeforeRestart = number(web, "T.lostSockets")
        val tunnel2 = openDoor("tunnel-2")
        tunnelState.value = TunnelController.State.Up(tunnel2.port)
        await("WebProxy applies tunnel-2") { webProxy.appliedPort.value == tunnel2.port }
        await("all transports reconnect after tunnel restart") {
            number(web, "T.ticks") > ticksBeforeRestart &&
                number(web, "T.sockets") > socketsBeforeRestart &&
                number(web, "T.lostSockets") > lostBeforeRestart
        }
        assertEquals("worker-2-net", ask(web, VIA_WORKER))
        assertEquals("same page after tunnel restart", born, js(web, "T.born"))

        // 3b. 20 s background (KEYCODE_HOME) with tunnel closed, then return on tunnel-3.
        shell("input keyevent KEYCODE_HOME")
        await("activity moved to background") { activity.lifecycle.currentState == Lifecycle.State.CREATED }
        tunnelState.value = TunnelController.State.Stopped
        tunnel2.close()
        Thread.sleep(AWAY)
        activity.getSystemService(ActivityManager::class.java).appTasks.first().moveToFront()
        await("activity returned to foreground") { activity.lifecycle.currentState == Lifecycle.State.RESUMED }
        await("reconnecting-socket is lost while tunnel still down") { js(web, "T.lostState") == "lost" }

        val ticksBeforeResume = number(web, "T.ticks")
        val socketsBeforeResume = number(web, "T.sockets")
        val lostBeforeResume = number(web, "T.lostSockets")
        val tunnel3 = openDoor("tunnel-3")
        tunnelState.value = TunnelController.State.Up(tunnel3.port)
        await("WebProxy applies tunnel-3") { webProxy.appliedPort.value == tunnel3.port }
        await("all transports reconnect after 20s background") {
            number(web, "T.ticks") > ticksBeforeResume &&
                number(web, "T.sockets") > socketsBeforeResume &&
                number(web, "T.lostSockets") > lostBeforeResume
        }
        assertEquals("worker-2-net", ask(web, VIA_WORKER))
        assertEquals("same page after 20s background", born, js(web, "T.born"))
        assertEquals("zero direct hits across restart and background", 0, site.direct())

        // 4. Hardening & routing check: dangerous schemes blocked by WebAddress and live WebViewClient.
        assertEquals(NavigationAction.IN_APP, WebAddress.classify("https://qits.localhost/projects/demo", "localhost"))
        assertEquals(NavigationAction.EXTERNAL_BROWSER, WebAddress.classify("https://example.com/", "localhost"))
        assertEquals(NavigationAction.BLOCK, WebAddress.classify("intent://scan/#Intent;scheme=qits;end", "localhost"))
        assertEquals(NavigationAction.BLOCK, WebAddress.classify("file:///etc/hosts", "localhost"))
        assertEquals(NavigationAction.BLOCK, WebAddress.classify("content://settings/system", "localhost"))
        for (blocked in listOf("intent://scan/#Intent;scheme=qits;end", "file:///etc/hosts", "content://settings/system")) {
            js(web, "(() => { const a = document.createElement('a'); a.href = '$blocked'; document.body.appendChild(a); a.click(); a.remove(); return 'clicked'; })()")
        }
        Thread.sleep(300)
        assertEquals("blocked schemes must not leave current page", born, js(web, "T.born"))
        assertEquals(site.web, js(web, "location.origin"))

        // 5. Control check: clearing ProxyController causes BOTH page and service worker requests
        //    to leak to direct, proving this test detects proxy bypasses.
        val beforeDirect = site.direct()
        val clearLatch = CountDownLatch(1)
        main { ProxyController.getInstance().clearProxyOverride(Runnable::run) { clearLatch.countDown() } }
        assertTrue(clearLatch.await(WAIT, TimeUnit.MILLISECONDS))
        assertEquals("net", ask(web, "fetch('/cleared').then((r) => r.text())"))
        assertEquals("worker-2-net", ask(web, VIA_WORKER))
        assertTrue("control check: page fetch must hit direct", site.hits.any { it.door == WebAppTestSite.DIRECT && it.path == "/cleared" })
        assertTrue("control check: SW fetch must hit direct", site.hits.any { it.door == WebAppTestSite.DIRECT && it.path.startsWith("/sw-net") })
        assertTrue("control check: direct count must increase", site.direct() > beforeDirect)

        val restoreLatch = CountDownLatch(1)
        webProxy.reapply(tunnel3.port) { restoreLatch.countDown() }
        assertTrue("WebProxy restores cleanly after control check", restoreLatch.await(WAIT, TimeUnit.MILLISECONDS))

        // 6. Offline sign-out wipe: WebSession with tunnel DOWN deletes cookies, localStorage,
        //    caches, and service workers without making any HTTP request or hanging.
        tunnelState.value = TunnelController.State.Stopped
        tunnel3.close()
        val logoutHitsBefore = site.hits.count { it.path == "/idp/api/auth/logout" }
        webSession.clear()
        runBlocking { withTimeout(10.seconds) { webSession.awaitClear() } }

        assertNull("WebSession must destroy active WebView", activeWebView)
        assertEquals("offline wipe must skip server logout", logoutHitsBefore, site.hits.count { it.path == "/idp/api/auth/logout" })
        assertFalse("pendingClear must clear after wipe", pendingStore.pending)

        compose.runOnUiThread { showWeb = false }
        compose.waitForIdle()

        val tunnel4 = openDoor("tunnel-4")
        tunnelState.value = TunnelController.State.Up(tunnel4.port)
        await("WebProxy applies tunnel-4") { webProxy.appliedPort.value == tunnel4.port }
        val verifyWeb = openFresh("${site.web}/empty")
        await("empty verification page loads") { js(verifyWeb, "window.T ? 'yes' : ''") == "yes" }
        val left = ask(
            verifyWeb,
            "Promise.all([navigator.serviceWorker.getRegistrations(), caches.keys()])" +
                ".then(([r, c]) => 'workers ' + r.length + ' caches ' + c.length + ' stored ' + localStorage.length)",
        )
        assertEquals("nothing may remain after offline sign-out wipe", "workers 0 caches 0 stored 0", left)
        val remainingCookies = site.hits.last { it.path == "/empty" }.cookies
        assertTrue("no cookies may remain after offline sign-out wipe: $remainingCookies", remainingCookies.isEmpty())
        tunnel4.close()
    }

    @Test
    fun extractFileChooserUrisAcceptsOnlyContentScheme() {
        val contentOne = "content://com.android.providers.downloads/document/1".toUri()
        val contentUpper = "CONTENT://com.android.providers.media.documents/document/image:2".toUri()
        val privateFile = "file:///data/user/0/eu.wohlben.qits.landing/no_backup/enrollment.json".toUri()

        val singleContent = Intent().setData(contentOne)
        assertEquals(listOf(contentOne), extractFileChooserUris(Activity.RESULT_OK, singleContent)?.toList())

        val singleFile = Intent().setData(privateFile)
        assertNull(extractFileChooserUris(Activity.RESULT_OK, singleFile))

        val mixedClip = ClipData.newUri(activity.contentResolver, "files", contentOne).apply {
            addItem(ClipData.Item(privateFile))
            addItem(ClipData.Item(contentUpper))
        }
        val multiMixed = Intent().apply { clipData = mixedClip }
        assertEquals(listOf(contentOne, contentUpper), extractFileChooserUris(Activity.RESULT_OK, multiMixed)?.toList())

        val fileOnlyClip = ClipData.newUri(activity.contentResolver, "files", privateFile)
        val multiFileOnly = Intent().apply { clipData = fileOnlyClip }
        assertNull(extractFileChooserUris(Activity.RESULT_OK, multiFileOnly))

        assertNull(extractFileChooserUris(Activity.RESULT_CANCELED, singleContent))
    }

    @Test
    fun webAppSupportsBlobAudioWorkletAndRestrictsMicrophonePermission() {
        assumeTrue("WebView PROXY_OVERRIDE required", WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE))

        val tunnelState = MutableStateFlow<TunnelController.State>(TunnelController.State.Stopped)
        val webProxy = WebProxy(tunnelState, scope)
        val door = openDoor("audio-test")
        tunnelState.value = TunnelController.State.Up(door.port)
        await("WebProxy applies audio-test door") { webProxy.appliedPort.value == door.port }

        var showWeb by mutableStateOf(true)
        var activeWebView: WebView? = null
        compose.setContent {
            QitsTheme {
                if (showWeb) {
                    WebAppScreen(
                        domain = "localhost",
                        url = "${site.web}/empty",
                        navigateRequest = null,
                        tunnelState = tunnelState,
                        webProxy = webProxy,
                        webSession = null,
                        visible = true,
                        onUrlChanged = {},
                        onBackToNative = {},
                        allowCleartextLocalhost = true,
                        onWebViewChanged = { activeWebView = it },
                    )
                }
            }
        }

        compose.waitUntil(WAIT) { activeWebView != null }
        compose.waitForIdle()
        val web = activeWebView!!

        main {
            assertFalse(web.settings.allowFileAccess)
            assertFalse(web.settings.allowContentAccess)
            assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, web.settings.mixedContentMode)
            assertFalse(web.settings.javaScriptCanOpenWindowsAutomatically)
            assertFalse(web.settings.supportMultipleWindows())
            assertTrue(web.settings.mediaPlaybackRequiresUserGesture)
        }

        await("empty landing page loads") { js(web, "window.T ? 'yes' : ''") == "yes" }
        assertEquals(site.web, js(web, "location.origin"))

        // 1. AudioContext + blob URL AudioWorklet + AudioBufferSourceNode succeed inside hardened WebView.
        val audioResult = ask(
            web,
            """
            (async () => {
              const ctx = new (window.AudioContext || window.webkitAudioContext)();
              const code = "class QitsTestProcessor extends AudioWorkletProcessor { process() { return true; } } registerProcessor('qits-test-processor', QitsTestProcessor);";
              const blob = new Blob([code], { type: 'application/javascript' });
              const url = URL.createObjectURL(blob);
              try {
                await ctx.audioWorklet.addModule(url);
                const workletNode = new AudioWorkletNode(ctx, 'qits-test-processor');
                const buffer = ctx.createBuffer(1, 256, ctx.sampleRate);
                const source = ctx.createBufferSource();
                source.buffer = buffer;
                source.connect(workletNode);
                workletNode.connect(ctx.destination);
                source.start(0);
                return 'ok:' + (typeof workletNode.port === 'object');
              } finally {
                URL.revokeObjectURL(url);
                ctx.close().catch(() => {});
              }
            })()
            """.trimIndent(),
        )
        assertEquals("ok:true", audioResult)

        // 2. MODIFY_AUDIO_SETTINGS is a normal install-time permission (qits-6082); verify it is
        //    already granted without any runtime prompt or pm grant.
        assertEquals(
            PackageManager.PERMISSION_GRANTED,
            ContextCompat.checkSelfPermission(activity, Manifest.permission.MODIFY_AUDIO_SETTINGS),
        )

        // 3. With RECORD_AUDIO granted, WebAppScreen grants RESOURCE_AUDIO_CAPTURE strictly for site.web
        //    and denies untrusted origins, disallowed/combined resources, and geolocation.
        shell("pm grant ${activity.packageName} ${Manifest.permission.RECORD_AUDIO}")
        assertEquals(
            PackageManager.PERMISSION_GRANTED,
            ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO),
        )

        main {
            val chromeClient = requireNotNull(web.webChromeClient)

            val trustedAudio = RecordingPermissionRequest(site.web.toUri(), arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            chromeClient.onPermissionRequest(trustedAudio)
            assertEquals(listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE), trustedAudio.grantedResources)
            assertFalse(trustedAudio.denied)

            val trustedAudioSlash = RecordingPermissionRequest("${site.web}/".toUri(), arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            chromeClient.onPermissionRequest(trustedAudioSlash)
            assertEquals(listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE), trustedAudioSlash.grantedResources)
            assertFalse(trustedAudioSlash.denied)

            val untrustedOrigins = listOf(
                site.idp,
                "http://workspaces.qits.localhost:${site.port}",
                "https://example.com",
            )
            for (origin in untrustedOrigins) {
                val req = RecordingPermissionRequest(origin.toUri(), arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                chromeClient.onPermissionRequest(req)
                assertNull("Expected no grant for $origin", req.grantedResources)
                assertTrue("Expected denial for $origin", req.denied)
            }

            val disallowedResources = listOf(
                arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE),
                arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE, PermissionRequest.RESOURCE_VIDEO_CAPTURE),
                arrayOf(PermissionRequest.RESOURCE_MIDI_SYSEX),
                arrayOf(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID),
                emptyArray(),
            )
            for (resources in disallowedResources) {
                val req = RecordingPermissionRequest(site.web.toUri(), resources)
                chromeClient.onPermissionRequest(req)
                assertNull("Expected no grant for ${resources.toList()}", req.grantedResources)
                assertTrue("Expected denial for ${resources.toList()}", req.denied)
            }

            var geoAllowed: Boolean? = null
            var geoRetained: Boolean? = null
            chromeClient.onGeolocationPermissionsShowPrompt(site.web) { _, allow, retain ->
                geoAllowed = allow
                geoRetained = retain
            }
            assertEquals(false, geoAllowed)
            assertEquals(false, geoRetained)

            // 4. HardenedWebChromeClient (as used by SignInScreen) denies RESOURCE_AUDIO_CAPTURE
            //    even for the trusted landing origin.
            val signInChrome = HardenedWebChromeClient()
            for (origin in listOf(site.web, "https://qits.localhost/")) {
                val req = RecordingPermissionRequest(origin.toUri(), arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                signInChrome.onPermissionRequest(req)
                assertNull("HardenedWebChromeClient must not grant for $origin", req.grantedResources)
                assertTrue("HardenedWebChromeClient must deny for $origin", req.denied)
            }
        }

        compose.runOnUiThread { showWeb = false }
        compose.waitForIdle()
        door.close()
    }

    @Test
    fun webAppPropagatesNativeVoiceHintOnlyToTrustedLandingWithoutReloading() {
        assumeTrue("WebView PROXY_OVERRIDE required", WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE))

        val tunnelState = MutableStateFlow<TunnelController.State>(TunnelController.State.Stopped)
        val webProxy = WebProxy(tunnelState, scope)
        val door = openDoor("voice-hint-test")
        tunnelState.value = TunnelController.State.Up(door.port)
        await("WebProxy applies voice-hint-test door") { webProxy.appliedPort.value == door.port }

        var showWeb by mutableStateOf(true)
        var activeVoiceAgentId by mutableStateOf<String?>("agent-initial")
        var navigateRequest by mutableStateOf<Pair<Long, String>?>(null)
        var activeWebView: WebView? = null

        compose.setContent {
            QitsTheme {
                if (showWeb) {
                    WebAppScreen(
                        domain = "localhost",
                        url = "${site.web}/empty",
                        navigateRequest = navigateRequest,
                        tunnelState = tunnelState,
                        webProxy = webProxy,
                        webSession = null,
                        visible = true,
                        onUrlChanged = {},
                        onBackToNative = {},
                        allowCleartextLocalhost = true,
                        onWebViewChanged = { activeWebView = it },
                        activeVoiceAgentId = activeVoiceAgentId,
                    )
                }
            }
        }

        compose.waitUntil(WAIT) { activeWebView != null }
        compose.waitForIdle()
        val web = activeWebView!!

        // Verify WebSecurity hardening stays intact.
        main {
            assertFalse(web.settings.allowFileAccess)
            assertFalse(web.settings.allowContentAccess)
            assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, web.settings.mixedContentMode)
            assertFalse(web.settings.javaScriptCanOpenWindowsAutomatically)
            assertFalse(web.settings.supportMultipleWindows())
            assertTrue(web.settings.mediaPlaybackRequiresUserGesture)
        }

        await("trusted landing page loads") {
            js(web, "window.T && document.readyState === 'complete' ? 'yes' : ''") == "yes"
        }
        assertEquals(site.web, js(web, "location.origin"))

        // 1. Page loaded while native Voice Live is already active receives the hint on commit/finish.
        await("initial native voice hint injected on load") {
            js(web, "window.__qitsNativeVoiceAgentId || ''") == "agent-initial"
        }

        // Mark this document instance and subscribe to live hint events.
        js(
            web,
            "T.born = 'p1'; T.events = []; " +
                "window.addEventListener('qits:native-voice-agent', (e) => { T.events.push(e.detail && e.detail.agentId); }); 'ok'",
        )

        // 2. Changing activeVoiceAgentId propagates live via window property + CustomEvent without reloading.
        compose.runOnUiThread { activeVoiceAgentId = "agent-live-2" }
        compose.waitForIdle()
        await("updated native voice hint propagates") {
            js(web, "window.__qitsNativeVoiceAgentId || ''") == "agent-live-2"
        }
        assertEquals("must not reload when voice agent changes", "p1", js(web, "T.born"))
        assertEquals("agent-live-2", js(web, "String(T.events[T.events.length - 1])"))

        // 3. Clearing activeVoiceAgentId (null) clears the hint and dispatches null without reloading.
        compose.runOnUiThread { activeVoiceAgentId = null }
        compose.waitForIdle()
        await("clearing native voice hint sets null") {
            js(web, "String(window.__qitsNativeVoiceAgentId === null)") == "true"
        }
        assertEquals("must not reload when voice agent clears", "p1", js(web, "T.born"))
        assertEquals("true", js(web, "String(T.events.length > 0 && T.events[T.events.length - 1] === null)"))

        // 4. Special characters / script tags / Unicode line separators evaluate safely without injection.
        // Keep U+2028/U+2029 internal because Kotlin's String.trim() strips Unicode separators at the ends.
        val specialId = "agent-\"q\"\\</script>\u2028sep\u2029end"
        compose.runOnUiThread { activeVoiceAgentId = specialId }
        compose.waitForIdle()
        await("escaped native voice hint propagates cleanly") {
            jsString(web, "window.__qitsNativeVoiceAgentId") == specialId
        }
        assertEquals("must not reload on special-char voice hint", "p1", js(web, "T.born"))
        assertEquals(specialId, jsString(web, "T.events[T.events.length - 1]"))

        // 5. Navigating to untrusted site.idp never injects on load or on subsequent voice state changes.
        compose.runOnUiThread { activeVoiceAgentId = "agent-secret-1" }
        compose.waitForIdle()
        await("secret-1 active before idp navigation") {
            js(web, "window.__qitsNativeVoiceAgentId || ''") == "agent-secret-1"
        }
        compose.runOnUiThread { navigateRequest = 1L to "${site.idp}/empty" }
        compose.waitForIdle()
        await("untrusted idp page loads") {
            js(web, "location.origin") == site.idp &&
                js(web, "window.T && document.readyState === 'complete' ? 'yes' : ''") == "yes"
        }
        js(web, "T.idpEvents = 0; window.addEventListener('qits:native-voice-agent', () => { T.idpEvents++; }); 'ok'")
        assertEquals("idp must not receive hint on load", "undefined", js(web, "typeof window.__qitsNativeVoiceAgentId"))

        compose.runOnUiThread { activeVoiceAgentId = "agent-secret-2" }
        compose.waitForIdle()
        compose.runOnUiThread { activeVoiceAgentId = null }
        compose.waitForIdle()
        compose.runOnUiThread { activeVoiceAgentId = "agent-secret-3" }
        compose.waitForIdle()

        assertEquals("idp must never receive window hint", "undefined", js(web, "typeof window.__qitsNativeVoiceAgentId"))
        assertEquals("idp must never receive CustomEvent", 0, number(web, "T.idpEvents"))

        // 6. Returning to trusted site.web automatically delivers the active voice hint on load.
        compose.runOnUiThread { navigateRequest = 2L to "${site.web}/empty" }
        compose.waitForIdle()
        await("returning to trusted landing page restores active voice hint") {
            js(web, "location.origin") == site.web &&
                js(web, "window.__qitsNativeVoiceAgentId || ''") == "agent-secret-3"
        }

        compose.runOnUiThread { showWeb = false }
        compose.waitForIdle()
        door.close()
    }

    @Test
    fun webAppPullToRefreshReloadsAtTopAndRespectsScrollAndTouchAction() {
        assumeTrue("WebView PROXY_OVERRIDE required", WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE))

        val tunnelState = MutableStateFlow<TunnelController.State>(TunnelController.State.Stopped)
        val webProxy = WebProxy(tunnelState, scope)
        val door = openDoor("pull-refresh-test")
        tunnelState.value = TunnelController.State.Up(door.port)
        await("WebProxy applies pull-refresh-test door") { webProxy.appliedPort.value == door.port }

        var showWeb by mutableStateOf(true)
        var activeWebView: WebView? = null
        compose.setContent {
            QitsTheme {
                if (showWeb) {
                    WebAppScreen(
                        domain = "localhost",
                        url = "${site.web}/pull-refresh",
                        navigateRequest = null,
                        tunnelState = tunnelState,
                        webProxy = webProxy,
                        webSession = null,
                        visible = true,
                        onUrlChanged = {},
                        onBackToNative = {},
                        allowCleartextLocalhost = true,
                        onWebViewChanged = { activeWebView = it },
                        activeVoiceAgentId = "agent-refresh-1",
                    )
                }
            }
        }

        compose.waitUntil(WAIT) { activeWebView != null }
        compose.waitForIdle()
        val web = activeWebView!!
        val refreshLayout = requireNotNull(findSwipeRefreshLayout(web)) {
            "WebAppScreen must wrap its WebView in a SwipeRefreshLayout"
        }

        await("pull-refresh page loads") {
            js(web, "window.T && document.readyState === 'complete' ? 'yes' : ''") == "yes"
        }
        await("initial voice hint delivered") {
            js(web, "window.__qitsNativeVoiceAgentId || ''") == "agent-refresh-1"
        }
        val born1 = js(web, "T.born")
        val hits1 = site.hits.count { it.path == "/pull-refresh" }
        assertTrue(born1.startsWith("pull-"))

        // 1. Dragging down on a touch-action: none element does not trigger reload.
        val (dragX, dragY) = elementCenterOnScreen(web, "drag-box")
        swipeOnScreen(dragX, dragY, dragX, dragY + 420f)
        Thread.sleep(400)
        assertEquals("touch-action: none must not trigger pull-to-refresh", born1, js(web, "T.born"))
        assertEquals(hits1, site.hits.count { it.path == "/pull-refresh" })

        // 2. Dragging down inside a scrolled inner container scrolls it up instead of reloading.
        js(web, "document.getElementById('inner').scrollTop = 400; 'ok'")
        await("inner container scrolled to 400") { number(web, "T.innerScroll()") == 400 }
        val (innerX, innerY) = elementCenterOnScreen(web, "inner")
        swipeOnScreen(innerX, innerY, innerX, innerY + 360f)
        Thread.sleep(400)
        assertEquals("scrolled inner container must not trigger pull-to-refresh", born1, js(web, "T.born"))
        assertTrue("inner container should scroll up", number(web, "T.innerScroll()") < 400)

        // 3. Dragging down when the document itself is scrolled scrolls up instead of reloading.
        js(web, "document.getElementById('inner').scrollTop = 0; window.scrollTo(0, 800); 'ok'")
        await("document scrolled down") { webScrollY(web) > 0 }
        val scrolledBefore = webScrollY(web)
        val (webX, webTop, webWidth, webHeight) = viewRectOnScreen(web)
        swipeOnScreen(webX + webWidth / 2f, webTop + webHeight * 0.35f, webX + webWidth / 2f, webTop + webHeight * 0.85f)
        Thread.sleep(400)
        assertEquals("scrolled document must not trigger pull-to-refresh", born1, js(web, "T.born"))
        assertTrue("document should scroll up", webScrollY(web) < scrolledBefore)

        // 4. Horizontal swipe (even with slight downward slant) at top of page does not reload.
        js(web, "window.scrollTo(0, 0); document.getElementById('inner').scrollTop = 0; 'ok'")
        await("document and inner back at top") { webScrollY(web) == 0 && number(web, "T.innerScroll()") == 0 }
        val spacerY = elementTopOnScreen(web, "spacer") + 80f
        swipeOnScreen(webX + webWidth * 0.15f, spacerY, webX + webWidth * 0.85f, spacerY + 30f)
        Thread.sleep(400)
        assertEquals("horizontal swipe must not trigger pull-to-refresh", born1, js(web, "T.born"))
        assertEquals(hits1, site.hits.count { it.path == "/pull-refresh" })

        // 5. Pulling down at the top of the page reloads, clears the spinner, keeps proxy & hardening.
        swipeOnScreen(webX + webWidth / 2f, spacerY, webX + webWidth / 2f, minOf(spacerY + 500f, webTop + webHeight - 20f))
        await("pull-to-refresh reloads page") {
            js(web, "window.T && document.readyState === 'complete' ? T.born : ''").let { it.startsWith("pull-") && it != born1 }
        }
        await("refresh indicator stops after reload finishes") { !isRefreshing(refreshLayout) }
        assertTrue("reload must issue a new HTTP request", site.hits.count { it.path == "/pull-refresh" } > hits1)
        assertEquals("zero direct hits across pull-to-refresh", 0, site.direct())
        await("voice hint re-injected after pull-to-refresh") {
            js(web, "window.__qitsNativeVoiceAgentId || ''") == "agent-refresh-1"
        }
        main {
            assertFalse(web.settings.allowFileAccess)
            assertFalse(web.settings.allowContentAccess)
            assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, web.settings.mixedContentMode)
            assertFalse(web.settings.javaScriptCanOpenWindowsAutomatically)
            assertFalse(web.settings.supportMultipleWindows())
            assertTrue(web.settings.mediaPlaybackRequiresUserGesture)
        }

        // 6. Tunnel going down disables pull-to-refresh and clears any spinner state.
        tunnelState.value = TunnelController.State.Stopped
        door.close()
        await("pull-to-refresh disabled while tunnel is down") { !isRefreshEnabled(refreshLayout) }
        assertFalse(isRefreshing(refreshLayout))

        compose.runOnUiThread { showWeb = false }
        compose.waitForIdle()
    }

    private fun findSwipeRefreshLayout(web: WebView): SwipeRefreshLayout? {
        var found: SwipeRefreshLayout? = null
        main {
            var cur = web.parent
            while (cur != null) {
                if (cur is SwipeRefreshLayout) {
                    found = cur
                    break
                }
                cur = cur.parent
            }
        }
        return found
    }

    private fun webScrollY(web: WebView): Int {
        var value = 0
        main { value = web.scrollY }
        return value
    }

    private fun isRefreshing(layout: SwipeRefreshLayout): Boolean {
        var value = false
        main { value = layout.isRefreshing }
        return value
    }

    private fun isRefreshEnabled(layout: SwipeRefreshLayout): Boolean {
        var value = false
        main { value = layout.isEnabled }
        return value
    }

    private data class ScreenRect(val x: Float, val y: Float, val width: Float, val height: Float)

    private fun viewRectOnScreen(web: WebView): ScreenRect {
        lateinit var rect: ScreenRect
        main {
            val loc = IntArray(2)
            web.getLocationOnScreen(loc)
            rect = ScreenRect(loc[0].toFloat(), loc[1].toFloat(), web.width.toFloat(), web.height.toFloat())
        }
        return rect
    }

    private fun elementCenterOnScreen(web: WebView, id: String): Pair<Float, Float> {
        val parts = js(web, "T.rectOf('$id')").split(",").map { it.toFloat() }
        val dpr = js(web, "String(window.devicePixelRatio || 1)").toFloat()
        val rect = viewRectOnScreen(web)
        return (rect.x + (parts[0] + parts[2] / 2f) * dpr) to (rect.y + (parts[1] + parts[3] / 2f) * dpr)
    }

    private fun elementTopOnScreen(web: WebView, id: String): Float {
        val parts = js(web, "T.rectOf('$id')").split(",").map { it.toFloat() }
        val dpr = js(web, "String(window.devicePixelRatio || 1)").toFloat()
        val rect = viewRectOnScreen(web)
        return rect.y + parts[1] * dpr
    }

    private fun swipeOnScreen(startX: Float, startY: Float, endX: Float, endY: Float, steps: Int = 20) {
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, startX, startY, 0)
        instrumentation.sendPointerSync(down)
        down.recycle()
        // Brief pause after ACTION_DOWN so the async inner-scroll / touch-action probe completes
        // before crossing touch slop, matching normal human touch timing.
        SystemClock.sleep(50)
        for (i in 1..steps) {
            val fraction = i.toFloat() / steps
            val x = startX + (endX - startX) * fraction
            val y = startY + (endY - startY) * fraction
            val eventTime = SystemClock.uptimeMillis()
            val move = MotionEvent.obtain(downTime, eventTime, MotionEvent.ACTION_MOVE, x, y, 0)
            instrumentation.sendPointerSync(move)
            move.recycle()
            SystemClock.sleep(15)
        }
        val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, endX, endY, 0)
        instrumentation.sendPointerSync(up)
        up.recycle()
    }

    private class RecordingPermissionRequest(
        private val originUri: Uri,
        private val requestedResources: Array<String>,
    ) : PermissionRequest() {
        var grantedResources: List<String>? = null
            private set
        var denied: Boolean = false
            private set

        override fun getOrigin(): Uri = originUri

        override fun getResources(): Array<String> = requestedResources

        override fun grant(resources: Array<out String>?) {
            grantedResources = resources?.toList()
        }

        override fun deny() {
            denied = true
        }
    }

    private fun openDoor(name: String): WebAppTestSite.Door = site.Door(name).also { doorsToClose += it }

    private fun doors(path: String): Set<String> = site.hits.filter { it.path.startsWith(path) }.map { it.door }.toSet()

    @SuppressLint("SetJavaScriptEnabled")
    private fun openFresh(url: String): WebView {
        lateinit var created: WebView
        main {
            created = WebView(activity).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                webViewClient = WebViewClient()
                activity.addContentView(
                    this,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                )
                loadUrl(url)
            }
            inspectWeb = created
        }
        return created
    }

    private fun wipeAllWebData() {
        val done = CountDownLatch(2)
        main {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) {
                WebStorageCompat.deleteBrowsingData(WebStorage.getInstance()) { done.countDown() }
            } else {
                WebStorage.getInstance().deleteAllData()
                done.countDown()
            }
            CookieManager.getInstance().removeAllCookies {
                CookieManager.getInstance().flush()
                done.countDown()
            }
        }
        done.await(WAIT, TimeUnit.MILLISECONDS)
    }

    private fun ask(web: WebView, promise: String): String {
        val name = "a${SystemClock.elapsedRealtimeNanos()}"
        js(web, "($promise).then((v) => { T.a.$name = String(v); }, (e) => { T.a.$name = 'error: ' + e; }), ''")
        var answer = ""
        await("answer to $promise") { js(web, "T.a.$name || ''").also { answer = it }.isNotEmpty() }
        return answer
    }

    private fun number(web: WebView, script: String): Int = js(web, "String($script)").toIntOrNull() ?: 0

    private fun js(web: WebView, script: String): String {
        var value = ""
        val answered = CountDownLatch(1)
        main {
            web.evaluateJavascript(script) {
                value = it.orEmpty().takeIf { raw -> raw != "null" }?.removeSurrounding("\"").orEmpty()
                answered.countDown()
            }
        }
        assertTrue("page did not answer to $script", answered.await(WAIT, TimeUnit.MILLISECONDS))
        return value
    }

    private fun jsString(web: WebView, script: String): String? {
        var raw: String? = null
        val answered = CountDownLatch(1)
        main {
            web.evaluateJavascript(script) {
                raw = it
                answered.countDown()
            }
        }
        assertTrue("page did not answer to $script", answered.await(WAIT, TimeUnit.MILLISECONDS))
        val json = raw?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { Json.decodeFromString<String?>(json) }.getOrNull()
    }

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    private fun await(what: String, met: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + WAIT
        while (!met()) {
            assertTrue("not within $WAIT ms: $what", SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(100)
        }
    }

    private companion object {
        const val WAIT = 20_000L
        const val AWAY = 20_000L
        const val PREFS_NAME = "web_session_test"
        const val VIA_WORKER = "fetch('/from-sw').then((r) => r.text())"
    }
}
