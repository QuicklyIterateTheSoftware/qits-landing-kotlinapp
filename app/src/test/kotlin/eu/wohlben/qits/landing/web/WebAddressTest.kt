package eu.wohlben.qits.landing.web

import java.net.URI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebAddressTest {

    private val domain = "example.test"

    @Test
    fun `builds landing root and deep link URLs with safe path encoding`() {
        assertEquals("https://qits.example.test/", WebAddress.landingRoot(domain))
        assertEquals("https://qits.example.test/", WebAddress.landingRoot("  EXAMPLE.TEST. "))
        assertEquals(
            "https://qits.example.test/work/detail/qits-5870",
            WebAddress.workItem(domain, "qits-5870"),
        )
        assertEquals(
            "https://qits.example.test/releases/requests/qits-rr-42",
            WebAddress.releaseRequest(domain, "qits-rr-42"),
        )
        assertEquals(
            "https://qits.example.test/agents/00000000-0000-4000-8000-0000000000a1",
            WebAddress.agent(domain, "00000000-0000-4000-8000-0000000000a1"),
        )
        assertEquals(
            "https://qits.example.test/agents/a%2Fb%3Fc=1",
            WebAddress.agent(domain, "a/b?c=1"),
        )
        assertEquals(
            "https://idp.qits.example.test/idp/api/auth/logout",
            WebAddress.logoutUrl(domain).toString(),
        )
        // Path segments with slashes or query/fragment characters are percent-encoded.
        assertEquals(
            "https://qits.example.test/work/detail/id%3Fx=1%23frag",
            WebAddress.workItem(domain, "id?x=1#frag"),
        )
        assertEquals(
            "https://qits.example.test/releases/requests/rr%2F1",
            WebAddress.releaseRequest(domain, "rr/1"),
        )
    }

    @Test
    fun `keeps HTTPS platform domain and subdomains in-app`() {
        assertEquals(NavigationAction.IN_APP, WebAddress.classify("https://example.test/", domain))
        assertEquals(NavigationAction.IN_APP, WebAddress.classify("https://qits.example.test/", domain))
        assertEquals(NavigationAction.IN_APP, WebAddress.classify("https://idp.qits.example.test/idp/login", domain))
        assertEquals(NavigationAction.IN_APP, WebAddress.classify("HTTPS://QITS.EXAMPLE.TEST/projects/demo", domain))
        assertEquals(NavigationAction.IN_APP, WebAddress.classify("https://qits.example.test:8443/projects/demo", domain))
        assertTrue(WebAddress.isInDomain("https://workspaces.qits.example.test/term", domain))
    }

    @Test
    fun `sends external HTTP and HTTPS URLs and suffix traps to external browser`() {
        assertEquals(NavigationAction.EXTERNAL_BROWSER, WebAddress.classify("https://example.com/", domain))
        assertEquals(NavigationAction.EXTERNAL_BROWSER, WebAddress.classify("http://example.com/docs", domain))
        // Suffix traps without dot boundary must never match in-app.
        assertEquals(NavigationAction.EXTERNAL_BROWSER, WebAddress.classify("https://evilexample.test/", domain))
        assertEquals(NavigationAction.EXTERNAL_BROWSER, WebAddress.classify("https://not-example.test/", domain))
        assertEquals(NavigationAction.EXTERNAL_BROWSER, WebAddress.classify("https://example.test.evil.com/", domain))
        // Cleartext HTTP on the platform domain is not kept in-app.
        assertEquals(NavigationAction.EXTERNAL_BROWSER, WebAddress.classify("http://qits.example.test/", domain))
        assertEquals(NavigationAction.EXTERNAL_BROWSER, WebAddress.classify("http://example.test/", domain))
        assertFalse(WebAddress.isInDomain("http://qits.example.test/", domain))
        assertFalse(WebAddress.isInDomain("https://evilexample.test/", domain))
    }

    @Test
    fun `allows cleartext localhost only when explicitly opted in for instrumentation tests`() {
        assertEquals(NavigationAction.EXTERNAL_BROWSER, WebAddress.classify("http://qits.localhost:8080/", "localhost"))
        assertEquals(
            NavigationAction.IN_APP,
            WebAddress.classify("http://qits.localhost:8080/", "localhost", allowCleartextLocalhost = true),
        )
        // Non-localhost domains never allow cleartext even if the flag is true.
        assertEquals(
            NavigationAction.EXTERNAL_BROWSER,
            WebAddress.classify("http://qits.example.test/", domain, allowCleartextLocalhost = true),
        )
    }

    @Test
    fun `blocks non-HTTP schemes and malformed or hostless URLs`() {
        val blocked = listOf(
            "intent://scan/#Intent;scheme=qits;package=eu.wohlben.qits.landing;end",
            "file:///etc/passwd",
            "content://com.android.providers.downloads/1",
            "javascript:alert(1)",
            "blob:https://qits.example.test/550e8400-e29b-41d4-a716-446655440000",
            "data:text/html,<script>alert(1)</script>",
            "mailto:person@example.test",
            "tel:+49123456789",
            "",
            "not-a-url",
            "https://",
            "http://",
            "https:///missing-host",
        )
        for (url in blocked) {
            assertEquals(NavigationAction.BLOCK, WebAddress.classify(url, domain), "Expected BLOCK for $url")
            assertFalse(WebAddress.isInDomain(url, domain), "Expected !isInDomain for $url")
        }
    }

    @Test
    fun `file chooser URI filter keeps only content scheme for single and multi-select`() {
        val singleContent = listOf(URI("content://com.android.providers.downloads/document/42"))
        assertEquals(singleContent, WebAddress.filterFileChooserUris(singleContent) { it.scheme })

        val multiContent = listOf(
            URI("content://com.android.providers.media.documents/document/image:1"),
            URI("CONTENT://com.android.providers.downloads/document/2"),
        )
        assertEquals(multiContent, WebAddress.filterFileChooserUris(multiContent) { it.scheme })

        val mixed = listOf(
            URI("file:///data/user/0/eu.wohlben.qits.landing/no_backup/enrollment.json"),
            URI("content://com.android.providers.downloads/document/10"),
            URI("FILE:///etc/hosts"),
            URI("https://example.com/report.pdf"),
            URI("CONTENT://com.android.providers.media.documents/document/20"),
            URI("intent://scan/#Intent;scheme=qits;end"),
            URI("javascript:alert(1)"),
            URI("/relative/private/file.json"),
        )
        assertEquals(
            listOf(
                URI("content://com.android.providers.downloads/document/10"),
                URI("CONTENT://com.android.providers.media.documents/document/20"),
            ),
            WebAddress.filterFileChooserUris(mixed) { it.scheme },
        )

        val rejectedOnly = listOf(
            URI("file:///data/user/0/eu.wohlben.qits.landing/no_backup/session.json"),
            URI("http://example.com/file.txt"),
            URI("data:text/plain,hello"),
            URI("/no/scheme/path"),
        )
        assertEquals(emptyList<URI>(), WebAddress.filterFileChooserUris(rejectedOnly) { it.scheme })
    }

    @Test
    fun `trusted landing origin accepts only canonical HTTPS landing root and opted-in localhost`() {
        assertTrue(WebAddress.isTrustedLandingOrigin("https://qits.example.test", domain))
        assertTrue(WebAddress.isTrustedLandingOrigin("https://qits.example.test/", domain))
        assertTrue(WebAddress.isTrustedLandingOrigin("HTTPS://QITS.EXAMPLE.TEST/", "  EXAMPLE.TEST. "))
        assertTrue(WebAddress.isTrustedLandingOrigin("https://qits.example.test:443", domain))
        assertTrue(WebAddress.isTrustedLandingOrigin("https://qits.example.test:443/", domain))
        assertTrue(WebAddress.isTrustedLandingOrigin("https://qits.localhost", "localhost"))
        assertTrue(
            WebAddress.isTrustedLandingOrigin(
                "http://qits.localhost:8080",
                "localhost",
                allowCleartextLocalhost = true,
            ),
        )
        assertTrue(
            WebAddress.isTrustedLandingOrigin(
                "http://qits.localhost:18443/",
                "  LOCALHOST. ",
                allowCleartextLocalhost = true,
            ),
        )
    }

    @Test
    fun `trusted landing origin rejects other subdomains, non-default ports, cleartext, userinfo, paths, and bad schemes`() {
        val rejectedProd = listOf(
            // Apex and other platform subdomains
            "https://example.test",
            "https://example.test/",
            "https://idp.qits.example.test",
            "https://idp.qits.example.test/",
            "https://workspaces.qits.example.test",
            "https://sub.qits.example.test",
            // Prefix and suffix traps
            "https://evilqits.example.test",
            "https://qits.evilexample.test",
            "https://qits.example.test.evil.com",
            "https://qits.example.test.",
            // Non-default HTTPS port and cleartext HTTP
            "https://qits.example.test:8443",
            "https://qits.example.test:8443/",
            "http://qits.example.test",
            "http://qits.example.test/",
            "http://qits.example.test:8080",
            // Userinfo
            "https://user@qits.example.test",
            "https://user:pass@qits.example.test/",
            "https://:pass@qits.example.test",
            "https://@qits.example.test",
            // Non-canonical path, query, fragment, backslash
            "https://qits.example.test/work",
            "https://qits.example.test//",
            "https://qits.example.test/?foo=bar",
            "https://qits.example.test/?",
            "https://qits.example.test/#section",
            "https://qits.example.test/#",
            "https://qits.example.test\\@evil.com",
            // Non-HTTP schemes and malformed values
            "blob:https://qits.example.test/550e8400-e29b-41d4-a716-446655440000",
            "file:///etc/passwd",
            "data:text/html,<script>alert(1)</script>",
            "javascript:alert(1)",
            "intent://scan/#Intent;scheme=qits;end",
            "wss://qits.example.test",
            "",
            "   ",
            "not-a-url",
            "https://",
            "https:///qits.example.test",
        )
        for (origin in rejectedProd) {
            assertFalse(
                WebAddress.isTrustedLandingOrigin(origin, domain),
                "Expected untrusted origin for $origin",
            )
        }

        // Blank domain is always rejected.
        assertFalse(WebAddress.isTrustedLandingOrigin("https://qits.example.test", ""))
        assertFalse(WebAddress.isTrustedLandingOrigin("https://qits.example.test", "   "))
        assertFalse(WebAddress.isTrustedLandingOrigin("https://qits.example.test", "."))

        // Cleartext localhost requires explicit opt-in and localhost domain.
        assertFalse(WebAddress.isTrustedLandingOrigin("http://qits.localhost:8080", "localhost"))
        assertFalse(
            WebAddress.isTrustedLandingOrigin("http://qits.example.test", domain, allowCleartextLocalhost = true),
        )
        assertFalse(
            WebAddress.isTrustedLandingOrigin("http://idp.qits.localhost:8080", "localhost", allowCleartextLocalhost = true),
        )
        assertFalse(
            WebAddress.isTrustedLandingOrigin("https://qits.localhost:8443", "localhost", allowCleartextLocalhost = true),
        )
    }

    @Test
    fun `trusted landing URL accepts only exact HTTPS landing pages and opted-in localhost`() {
        assertTrue(WebAddress.isTrustedLandingUrl("https://qits.example.test", domain))
        assertTrue(WebAddress.isTrustedLandingUrl("https://qits.example.test/", domain))
        assertTrue(WebAddress.isTrustedLandingUrl("https://qits.example.test/work/detail/qits-6092", domain))
        assertTrue(WebAddress.isTrustedLandingUrl("https://qits.example.test/agents/a1?tab=logs#bottom", domain))
        assertTrue(WebAddress.isTrustedLandingUrl("https://qits.example.test?email=person@example.com", domain))
        assertTrue(WebAddress.isTrustedLandingUrl("https://qits.example.test/agents/foo@bar#user@host", domain))
        assertTrue(
            WebAddress.isTrustedLandingUrl(
                "HTTPS://QITS.EXAMPLE.TEST/releases/requests/qits-rr-1",
                "  EXAMPLE.TEST. ",
            ),
        )
        assertTrue(WebAddress.isTrustedLandingUrl("https://qits.example.test:443/work", domain))
        assertTrue(WebAddress.isTrustedLandingUrl("https://qits.localhost/work", "localhost"))
        assertTrue(
            WebAddress.isTrustedLandingUrl(
                "http://qits.localhost:8080/work/detail/qits-6092?x=1",
                "localhost",
                allowCleartextLocalhost = true,
            ),
        )
        assertTrue(
            WebAddress.isTrustedLandingUrl(
                "http://qits.localhost/empty",
                "  LOCALHOST. ",
                allowCleartextLocalhost = true,
            ),
        )
    }

    @Test
    fun `trusted landing URL rejects null, sibling subdomains, non-443 ports, userinfo, backslashes, and non-HTTP schemes`() {
        val rejectedProd = listOf(
            null,
            "",
            "   ",
            // Apex and sibling subdomains
            "https://example.test/",
            "https://idp.qits.example.test/idp/login",
            "https://workspaces.qits.example.test/term",
            "https://sub.qits.example.test/work",
            // Prefix/suffix traps and trailing dot host
            "https://evilqits.example.test/work",
            "https://qits.evilexample.test/work",
            "https://qits.example.test.evil.com/work",
            "https://qits.example.test./work",
            // Non-default HTTPS port and cleartext HTTP
            "https://qits.example.test:8443/work",
            "http://qits.example.test/work",
            "http://qits.example.test:8080/",
            // Userinfo
            "https://user@qits.example.test/work",
            "https://user:pass@qits.example.test/work",
            "https://:pass@qits.example.test/work",
            "https://@qits.example.test/work",
            "https://@qits.example.test?foo=1",
            // Backslashes
            "https://qits.example.test\\@evil.com",
            "https://qits.example.test/work\\detail",
            // Non-HTTP schemes and malformed values
            "about:blank",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "blob:https://qits.example.test/550e8400-e29b-41d4-a716-446655440000",
            "intent://scan/#Intent;scheme=qits;end",
            "wss://qits.example.test/ws",
            "not-a-url",
            "https://",
            "https:///qits.example.test/work",
        )
        for (url in rejectedProd) {
            assertFalse(
                WebAddress.isTrustedLandingUrl(url, domain),
                "Expected untrusted URL for $url",
            )
        }

        // Blank domain is always rejected.
        assertFalse(WebAddress.isTrustedLandingUrl("https://qits.example.test/work", ""))
        assertFalse(WebAddress.isTrustedLandingUrl("https://qits.example.test/work", "   "))
        assertFalse(WebAddress.isTrustedLandingUrl("https://qits.example.test/work", "."))

        // Cleartext localhost requires explicit opt-in and localhost domain.
        assertFalse(WebAddress.isTrustedLandingUrl("http://qits.localhost:8080/work", "localhost"))
        assertFalse(
            WebAddress.isTrustedLandingUrl("http://qits.example.test/work", domain, allowCleartextLocalhost = true),
        )
        assertFalse(
            WebAddress.isTrustedLandingUrl(
                "http://idp.qits.localhost:8080/idp/login",
                "localhost",
                allowCleartextLocalhost = true,
            ),
        )
        assertFalse(
            WebAddress.isTrustedLandingUrl(
                "http://workspaces.qits.localhost:8080/term",
                "localhost",
                allowCleartextLocalhost = true,
            ),
        )
        assertFalse(
            WebAddress.isTrustedLandingUrl(
                "https://qits.localhost:8443/work",
                "localhost",
                allowCleartextLocalhost = true,
            ),
        )
    }

    @Test
    fun `trusted landing origin rules scope strictly to landing origin and opted-in localhost`() {
        assertEquals(
            setOf("https://qits.example.test"),
            WebAddress.trustedLandingOriginRules(domain),
        )
        assertEquals(
            setOf("https://qits.example.test"),
            WebAddress.trustedLandingOriginRules("  EXAMPLE.TEST. "),
        )
        assertEquals(
            setOf("https://qits.example.test"),
            WebAddress.trustedLandingOriginRules(domain, allowCleartextLocalhost = true),
        )
        assertEquals(
            setOf("https://qits.localhost"),
            WebAddress.trustedLandingOriginRules("localhost"),
        )
        assertEquals(
            setOf("https://qits.localhost", "http://qits.localhost:*"),
            WebAddress.trustedLandingOriginRules("  LOCALHOST. ", allowCleartextLocalhost = true),
        )
        assertEquals(emptySet<String>(), WebAddress.trustedLandingOriginRules(""))
        assertEquals(emptySet<String>(), WebAddress.trustedLandingOriginRules("   "))
        assertEquals(emptySet<String>(), WebAddress.trustedLandingOriginRules("."))
    }
}
