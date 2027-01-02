package eu.wohlben.qits.landing.web

import android.webkit.PermissionRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class WebSecurityTest {

    private val domain = "example.test"
    private val trustedOrigin = "https://qits.example.test/"

    private class FakeRequest(val name: String)

    @Test
    fun `policy allows strictly audio capture on the exact trusted landing origin`() {
        assertTrue(
            WebPermissionPolicy.isAudioCaptureAllowed(
                origin = "https://qits.example.test",
                resources = listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE),
                domain = domain,
            ),
        )
        assertTrue(
            WebPermissionPolicy.isAudioCaptureAllowed(
                origin = trustedOrigin,
                resources = listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE),
                domain = domain,
            ),
        )
        assertTrue(
            WebPermissionPolicy.isAudioCaptureAllowed(
                origin = "http://qits.localhost:12345/",
                resources = listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE),
                domain = "localhost",
                allowCleartextLocalhost = true,
            ),
        )

        val disallowedResources = listOf(
            emptyList(),
            listOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE),
            listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE, PermissionRequest.RESOURCE_VIDEO_CAPTURE),
            listOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE, PermissionRequest.RESOURCE_AUDIO_CAPTURE),
            listOf(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID),
            listOf(PermissionRequest.RESOURCE_MIDI_SYSEX),
            listOf("android.webkit.resource.UNKNOWN"),
            listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE, "android.webkit.resource.UNKNOWN"),
        )
        for (resources in disallowedResources) {
            assertFalse(
                WebPermissionPolicy.isAudioCaptureAllowed(trustedOrigin, resources, domain),
                "Expected denial for resources=$resources",
            )
        }

        val untrustedOrigins = listOf(
            null,
            "",
            "https://example.test/",
            "https://idp.qits.example.test/",
            "https://workspaces.qits.example.test/",
            "https://example.com/",
            "http://qits.example.test/",
            "https://qits.example.test:8443/",
        )
        for (origin in untrustedOrigins) {
            assertFalse(
                WebPermissionPolicy.isAudioCaptureAllowed(
                    origin = origin,
                    resources = listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE),
                    domain = domain,
                ),
                "Expected denial for origin=$origin",
            )
        }
    }

    @Test
    fun `coordinator grants immediately when OS permission is already granted`() {
        val granted = mutableListOf<FakeRequest>()
        val denied = mutableListOf<FakeRequest>()
        var prompts = 0
        val coordinator = WebMicrophonePermissionCoordinator<FakeRequest>(
            domain = domain,
            isWebViewActive = { true },
            hasOsPermission = { true },
            requestOsPermission = {
                prompts++
                true
            },
            grant = { granted += it },
            deny = { denied += it },
        )

        val req = FakeRequest("r1")
        coordinator.onPermissionRequest(req, trustedOrigin, listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))

        assertEquals(listOf(req), granted)
        assertTrue(denied.isEmpty())
        assertEquals(0, prompts)
    }

    @Test
    fun `coordinator prompts for OS permission when missing and applies allow or deny result`() {
        val granted = mutableListOf<FakeRequest>()
        val denied = mutableListOf<FakeRequest>()
        var prompts = 0
        val coordinator = WebMicrophonePermissionCoordinator<FakeRequest>(
            domain = domain,
            isWebViewActive = { true },
            hasOsPermission = { false },
            requestOsPermission = {
                prompts++
                true
            },
            grant = { granted += it },
            deny = { denied += it },
        )

        val reqAllow = FakeRequest("allow")
        coordinator.onPermissionRequest(reqAllow, trustedOrigin, listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        assertEquals(1, prompts)
        assertTrue(granted.isEmpty())
        assertTrue(denied.isEmpty())

        coordinator.onOsPermissionResult(true)
        assertEquals(listOf(reqAllow), granted)
        assertTrue(denied.isEmpty())

        val reqDeny = FakeRequest("deny")
        coordinator.onPermissionRequest(reqDeny, trustedOrigin, listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        assertEquals(2, prompts)
        coordinator.onOsPermissionResult(false)
        assertEquals(listOf(reqAllow), granted)
        assertEquals(listOf(reqDeny), denied)
    }

    @Test
    fun `coordinator denies when WebView becomes inactive before OS result arrives`() {
        val granted = mutableListOf<FakeRequest>()
        val denied = mutableListOf<FakeRequest>()
        var active = true
        val coordinator = WebMicrophonePermissionCoordinator<FakeRequest>(
            domain = domain,
            isWebViewActive = { active },
            hasOsPermission = { false },
            requestOsPermission = { true },
            grant = { granted += it },
            deny = { denied += it },
        )

        val req = FakeRequest("r1")
        coordinator.onPermissionRequest(req, trustedOrigin, listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        active = false
        coordinator.onOsPermissionResult(true)

        assertTrue(granted.isEmpty())
        assertEquals(listOf(req), denied)
    }

    @Test
    fun `coordinator immediately denies untrusted origins, disallowed resources, and inactive WebView without prompting`() {
        val granted = mutableListOf<FakeRequest>()
        val denied = mutableListOf<FakeRequest>()
        var active = true
        var prompts = 0
        val coordinator = WebMicrophonePermissionCoordinator<FakeRequest>(
            domain = domain,
            isWebViewActive = { active },
            hasOsPermission = { false },
            requestOsPermission = {
                prompts++
                true
            },
            grant = { granted += it },
            deny = { denied += it },
        )

        val untrusted = FakeRequest("untrusted")
        coordinator.onPermissionRequest(
            untrusted,
            "https://idp.qits.example.test/",
            listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE),
        )
        val combined = FakeRequest("combined")
        coordinator.onPermissionRequest(
            combined,
            trustedOrigin,
            listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE, PermissionRequest.RESOURCE_VIDEO_CAPTURE),
        )
        active = false
        val hidden = FakeRequest("hidden")
        coordinator.onPermissionRequest(
            hidden,
            trustedOrigin,
            listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE),
        )

        assertTrue(granted.isEmpty())
        assertEquals(listOf(untrusted, combined, hidden), denied)
        assertEquals(0, prompts)
    }

    @Test
    fun `coordinator denies previous pending request when a second arrives`() {
        val granted = mutableListOf<FakeRequest>()
        val denied = mutableListOf<FakeRequest>()
        var prompts = 0
        val coordinator = WebMicrophonePermissionCoordinator<FakeRequest>(
            domain = domain,
            isWebViewActive = { true },
            hasOsPermission = { false },
            requestOsPermission = {
                prompts++
                true
            },
            grant = { granted += it },
            deny = { denied += it },
        )

        val first = FakeRequest("first")
        val second = FakeRequest("second")
        coordinator.onPermissionRequest(first, trustedOrigin, listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        coordinator.onPermissionRequest(second, trustedOrigin, listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))

        assertEquals(listOf(first), denied)
        assertEquals(2, prompts)

        coordinator.onOsPermissionResult(true)
        assertEquals(listOf(second), granted)
        assertEquals(listOf(first), denied)
    }

    @Test
    fun `coordinator denies and clears pending when OS launcher returns false or throws`() {
        val granted = mutableListOf<FakeRequest>()
        val denied = mutableListOf<FakeRequest>()
        var shouldThrow = false
        val coordinator = WebMicrophonePermissionCoordinator<FakeRequest>(
            domain = domain,
            isWebViewActive = { true },
            hasOsPermission = { false },
            requestOsPermission = {
                if (shouldThrow) throw IllegalStateException("activity unavailable")
                false
            },
            grant = { granted += it },
            deny = { denied += it },
        )

        val reqFalse = FakeRequest("false")
        coordinator.onPermissionRequest(reqFalse, trustedOrigin, listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        coordinator.onOsPermissionResult(true)

        shouldThrow = true
        val reqThrow = FakeRequest("throw")
        coordinator.onPermissionRequest(reqThrow, trustedOrigin, listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        coordinator.onOsPermissionResult(true)

        assertTrue(granted.isEmpty())
        assertEquals(listOf(reqFalse, reqThrow), denied)
    }

    @Test
    fun `onPermissionRequestCanceled clears matching pending without calling grant or deny`() {
        val granted = mutableListOf<FakeRequest>()
        val denied = mutableListOf<FakeRequest>()
        val coordinator = WebMicrophonePermissionCoordinator<FakeRequest>(
            domain = domain,
            isWebViewActive = { true },
            hasOsPermission = { false },
            requestOsPermission = { true },
            grant = { granted += it },
            deny = { denied += it },
        )

        val req = FakeRequest("r1")
        val other = FakeRequest("other")
        coordinator.onPermissionRequest(req, trustedOrigin, listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))

        // Canceling an unrelated request does not disturb the active pending request.
        coordinator.onPermissionRequestCanceled(other)
        coordinator.onPermissionRequestCanceled(req)
        coordinator.onOsPermissionResult(true)
        coordinator.onOsPermissionResult(false)

        assertTrue(granted.isEmpty())
        assertTrue(denied.isEmpty())
    }

    @Test
    fun `cancelPending denies pending request once and makes subsequent callbacks no-ops`() {
        val granted = mutableListOf<FakeRequest>()
        val denied = mutableListOf<FakeRequest>()
        val coordinator = WebMicrophonePermissionCoordinator<FakeRequest>(
            domain = domain,
            isWebViewActive = { true },
            hasOsPermission = { false },
            requestOsPermission = { true },
            grant = { granted += it },
            deny = { denied += it },
        )

        val req = FakeRequest("r1")
        coordinator.onPermissionRequest(req, trustedOrigin, listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))

        coordinator.cancelPending()
        coordinator.cancelPending()
        coordinator.onOsPermissionResult(true)

        assertTrue(granted.isEmpty())
        assertEquals(listOf(req), denied)
    }

    @Test
    fun `manifest declares microphone, audio settings, and voice foreground service permissions without unexpected dangerous permissions`() {
        val manifest = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val nodes = manifest.getElementsByTagName("uses-permission")
        val permissions = (0 until nodes.length).map { (nodes.item(it) as Element).getAttribute("android:name") }.toSet()

        assertTrue("android.permission.RECORD_AUDIO" in permissions)
        assertTrue("android.permission.MODIFY_AUDIO_SETTINGS" in permissions)
        assertEquals(
            setOf(
                "android.permission.INTERNET",
                "android.permission.ACCESS_NETWORK_STATE",
                "android.permission.REQUEST_INSTALL_PACKAGES",
                "android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION",
                "android.permission.CAMERA",
                "android.permission.RECORD_AUDIO",
                "android.permission.MODIFY_AUDIO_SETTINGS",
                "android.permission.FOREGROUND_SERVICE",
                "android.permission.FOREGROUND_SERVICE_MICROPHONE",
                "android.permission.POST_NOTIFICATIONS",
            ),
            permissions,
        )

        // VoiceLiveService is auto-merged from qits-integrations-android; the app manifest must not
        // declare a duplicate local service entry.
        val services = manifest.getElementsByTagName("service")
        val localVoiceServices = (0 until services.length)
            .map { services.item(it) as Element }
            .filter { it.getAttribute("android:name").endsWith("VoiceLiveService") }
        assertTrue(localVoiceServices.isEmpty())
    }

    @Test
    fun `day and night theme resources and manifest configure dark-mode WebView propagation`() {
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()

        val dayThemes = builder.parse(File("src/main/res/values/themes.xml"))
        val dayStyles = dayThemes.getElementsByTagName("style")
        val dayStyle = (0 until dayStyles.length)
            .map { dayStyles.item(it) as Element }
            .single { it.getAttribute("name") == "Theme.QitsLanding" }
        assertEquals("android:Theme.Material.Light.NoActionBar", dayStyle.getAttribute("parent"))

        val nightThemes = builder.parse(File("src/main/res/values-night/themes.xml"))
        val nightStyles = nightThemes.getElementsByTagName("style")
        val nightStyle = (0 until nightStyles.length)
            .map { nightStyles.item(it) as Element }
            .single { it.getAttribute("name") == "Theme.QitsLanding" }
        assertEquals("android:Theme.Material.NoActionBar", nightStyle.getAttribute("parent"))

        val manifest = builder.parse(File("src/main/AndroidManifest.xml"))
        val application = manifest.getElementsByTagName("application").item(0) as Element
        assertEquals("@style/Theme.QitsLanding", application.getAttribute("android:theme"))

        val activities = manifest.getElementsByTagName("activity")
        val mainActivity = (0 until activities.length)
            .map { activities.item(it) as Element }
            .single { it.getAttribute("android:name") == ".MainActivity" }
        val configChanges = mainActivity.getAttribute("android:configChanges")
            .split('|')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        assertFalse(
            "uiMode" in configChanges,
            "MainActivity must exclude uiMode from configChanges so dark theme toggles recreate it",
        )
    }

    @Test
    fun `dark mode policy disables algorithmic darkening whenever supported across API 29 to 37`() {
        for (sdk in 29..37) {
            for (supportsForceDark in listOf(false, true)) {
                for (supportsForceDarkStrategy in listOf(false, true)) {
                    assertEquals(
                        WebDarkModeAction.DISABLE_ALGORITHMIC_DARKENING,
                        WebDarkModePolicy.decide(
                            sdkInt = sdk,
                            supportsAlgorithmicDarkening = true,
                            supportsForceDark = supportsForceDark,
                            supportsForceDarkStrategy = supportsForceDarkStrategy,
                        ),
                        "Expected DISABLE_ALGORITHMIC_DARKENING for sdk=$sdk forceDark=$supportsForceDark strategy=$supportsForceDarkStrategy",
                    )
                }
            }
        }
    }

    @Test
    fun `dark mode policy uses legacy web-theme-only force dark strictly on pre-Tiramisu when both features exist`() {
        for (sdk in 29..32) {
            assertEquals(
                WebDarkModeAction.LEGACY_WEB_THEME_ONLY_FORCE_DARK,
                WebDarkModePolicy.decide(
                    sdkInt = sdk,
                    supportsAlgorithmicDarkening = false,
                    supportsForceDark = true,
                    supportsForceDarkStrategy = true,
                ),
                "Expected LEGACY_WEB_THEME_ONLY_FORCE_DARK for sdk=$sdk",
            )
            // Missing FORCE_DARK_STRATEGY must not enable FORCE_DARK_AUTO (would allow algorithmic darkening).
            assertEquals(
                WebDarkModeAction.NONE,
                WebDarkModePolicy.decide(
                    sdkInt = sdk,
                    supportsAlgorithmicDarkening = false,
                    supportsForceDark = true,
                    supportsForceDarkStrategy = false,
                ),
                "Expected NONE without FORCE_DARK_STRATEGY for sdk=$sdk",
            )
            assertEquals(
                WebDarkModeAction.NONE,
                WebDarkModePolicy.decide(
                    sdkInt = sdk,
                    supportsAlgorithmicDarkening = false,
                    supportsForceDark = false,
                    supportsForceDarkStrategy = true,
                ),
                "Expected NONE without FORCE_DARK for sdk=$sdk",
            )
            assertEquals(
                WebDarkModeAction.NONE,
                WebDarkModePolicy.decide(
                    sdkInt = sdk,
                    supportsAlgorithmicDarkening = false,
                    supportsForceDark = false,
                    supportsForceDarkStrategy = false,
                ),
                "Expected NONE when no dark-mode features exist for sdk=$sdk",
            )
        }
    }

    @Test
    fun `dark mode policy never falls back to deprecated force-dark APIs on API 33 and above`() {
        for (sdk in 33..37) {
            for (supportsForceDark in listOf(false, true)) {
                for (supportsForceDarkStrategy in listOf(false, true)) {
                    assertEquals(
                        WebDarkModeAction.NONE,
                        WebDarkModePolicy.decide(
                            sdkInt = sdk,
                            supportsAlgorithmicDarkening = false,
                            supportsForceDark = supportsForceDark,
                            supportsForceDarkStrategy = supportsForceDarkStrategy,
                        ),
                        "Expected NONE for sdk=$sdk without ALGORITHMIC_DARKENING",
                    )
                }
            }
        }
    }
}
