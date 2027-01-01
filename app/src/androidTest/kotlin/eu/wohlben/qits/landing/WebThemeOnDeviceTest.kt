package eu.wohlben.qits.landing

import android.app.UiModeManager
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import eu.wohlben.qits.landing.web.WebSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * On-device verification for qits-6173: `Theme.QitsLanding` resolves `android:isLightTheme` for
 * day and night configurations, and a hardened in-app [WebView] exposes CSS
 * `prefers-color-scheme: light` / `dark` without `<meta name="color-scheme">` and with
 * algorithmic darkening disabled.
 *
 * Kept separate from `createAndroidComposeRule` tests so `cmd uimode night` configuration changes
 * do not race with pre-launched Compose test activities.
 */
class WebThemeOnDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext

    @Test
    fun themeQitsLandingResolvesIsLightThemeForDayAndNightConfigurations() {
        val dayConfig = Configuration(app.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
        }
        val dayContext = ContextThemeWrapper(app.createConfigurationContext(dayConfig), R.style.Theme_QitsLanding)
        assertTrue(
            "Theme.QitsLanding must resolve isLightTheme=true in day configuration",
            resolveIsLightTheme(dayContext.theme),
        )

        val nightConfig = Configuration(app.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
        }
        val nightContext = ContextThemeWrapper(app.createConfigurationContext(nightConfig), R.style.Theme_QitsLanding)
        assertFalse(
            "Theme.QitsLanding must resolve isLightTheme=false in night configuration",
            resolveIsLightTheme(nightContext.theme),
        )
    }

    @Test
    fun hardenedWebViewTracksSystemLightAndDarkThemeWithoutAlgorithmicDarkening() {
        val originalNightMode = readNightMode()
        val originalUiModeMask = app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        try {
            verifyWebViewColorScheme(expectDark = false)
            verifyWebViewColorScheme(expectDark = true)
        } finally {
            shell("cmd uimode night $originalNightMode")
            val expectedRestoreMask = when (originalNightMode) {
                "yes" -> Configuration.UI_MODE_NIGHT_YES
                "no" -> Configuration.UI_MODE_NIGHT_NO
                else -> originalUiModeMask
            }
            val deadline = SystemClock.elapsedRealtime() + RESTORE_WAIT
            while (
                (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) != expectedRestoreMask &&
                SystemClock.elapsedRealtime() < deadline
            ) {
                Thread.sleep(50)
            }
            instrumentation.waitForIdleSync()
        }
    }

    private fun verifyWebViewColorScheme(expectDark: Boolean) {
        val expectedConfigMask = if (expectDark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        val expectedManagerMode = if (expectDark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
        shell("cmd uimode night ${if (expectDark) "yes" else "no"}")
        val uiModeManager = app.getSystemService(UiModeManager::class.java)
        await("system uiMode switches to dark=$expectDark") {
            uiModeManager.nightMode == expectedManagerMode &&
                (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == expectedConfigMask
        }

        // Launch the real MainActivity (inherits @style/Theme.QitsLanding from <application>;
        // ui-test-manifest's ComponentActivity hardcodes Theme.Material.Light.NoActionBar).
        val intent = Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val activity = instrumentation.startActivitySync(intent) as MainActivity
        var webView: WebView? = null
        try {
            instrumentation.waitForIdleSync()
            assertEquals(
                "launched activity uiMode must match dark=$expectDark",
                expectedConfigMask,
                activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK,
            )
            assertEquals(
                "Theme.QitsLanding on activity must have isLightTheme=${!expectDark}",
                !expectDark,
                resolveIsLightTheme(activity.theme),
            )

            val loaded = CountDownLatch(1)
            main {
                val created = WebView(activity).apply {
                    WebSecurity.harden(this)
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            loaded.countDown()
                        }
                    }
                }
                webView = created
                activity.setContentView(
                    created,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                )
                created.loadDataWithBaseURL(PROBE_BASE_URL, PROBE_HTML, "text/html", "UTF-8", null)
            }

            assertTrue("theme probe HTML did not finish loading", loaded.await(WAIT, TimeUnit.MILLISECONDS))
            val web = requireNotNull(webView)
            await("theme probe document ready") { js(web, "document.readyState") == "complete" }

            main {
                assertFalse(web.settings.allowFileAccess)
                assertFalse(web.settings.allowContentAccess)
                assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, web.settings.mixedContentMode)
                if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                    assertFalse(
                        "algorithmic darkening must stay disabled",
                        WebSettingsCompat.isAlgorithmicDarkeningAllowed(web.settings),
                    )
                }
            }

            assertEquals(
                "prefers-color-scheme: dark mismatch when expectDark=$expectDark",
                expectDark.toString(),
                js(web, "String(window.matchMedia('(prefers-color-scheme: dark)').matches)"),
            )
            assertEquals(
                "prefers-color-scheme: light mismatch when expectDark=$expectDark",
                (!expectDark).toString(),
                js(web, "String(window.matchMedia('(prefers-color-scheme: light)').matches)"),
            )
            assertEquals(
                "CSS @media (prefers-color-scheme: dark) rule mismatch when expectDark=$expectDark",
                if (expectDark) DARK_BG else LIGHT_BG,
                js(web, "getComputedStyle(document.body).backgroundColor"),
            )
        } finally {
            main {
                webView?.let {
                    it.stopLoading()
                    (it.parent as? ViewGroup)?.removeView(it)
                    it.destroy()
                }
                activity.finish()
            }
            val deadline = SystemClock.elapsedRealtime() + RESTORE_WAIT
            while (!activity.isDestroyed && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(50)
            }
            instrumentation.waitForIdleSync()
        }
    }

    private fun resolveIsLightTheme(theme: Resources.Theme): Boolean {
        val value = TypedValue()
        assertTrue("android.R.attr.isLightTheme must resolve on Theme.QitsLanding", theme.resolveAttribute(android.R.attr.isLightTheme, value, true))
        return value.data != 0
    }

    private fun readNightMode(): String {
        val output = shell("cmd uimode night").trim()
        val value = output.substringAfter("Night mode:", "").trim().lowercase()
        return when (value) {
            "yes", "no", "auto", "custom_schedule", "custom_bedtime" -> value
            else -> "no"
        }
    }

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

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes().toString(Charsets.UTF_8) }

    private fun await(what: String, met: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + WAIT
        while (!met()) {
            assertTrue("not within $WAIT ms: $what", SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(50)
        }
    }

    private companion object {
        const val WAIT = 20_000L
        const val RESTORE_WAIT = 5_000L
        const val PROBE_BASE_URL = "https://qits.localhost/"
        const val LIGHT_BG = "rgb(250, 250, 250)"
        const val DARK_BG = "rgb(18, 18, 18)"
        val PROBE_HTML = """
            <!doctype html>
            <html>
            <head>
            <meta charset="utf-8">
            <style>
              body { background-color: $LIGHT_BG; color: rgb(17, 17, 17); }
              @media (prefers-color-scheme: dark) {
                body { background-color: $DARK_BG; color: rgb(240, 240, 240); }
              }
            </style>
            </head>
            <body><div id="probe">theme-probe</div></body>
            </html>
        """.trimIndent()
    }
}
