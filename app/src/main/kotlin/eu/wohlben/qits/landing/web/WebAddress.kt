package eu.wohlben.qits.landing.web

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/** How the in-app WebView handles a navigation request. */
enum class NavigationAction {
    /** Stay inside the WebView (HTTPS within the platform's own domain). */
    IN_APP,

    /** Hand off to an external browser via `ACTION_VIEW` + `CATEGORY_BROWSABLE`. */
    EXTERNAL_BROWSER,

    /** Refuse the navigation and open nothing (non-HTTP(S) schemes or malformed URLs). */
    BLOCK,
}

/** Platform web URLs and navigation policy for the in-app landing WebView (qits-5870). */
object WebAddress {
    /** Root URL of the web landing app: `https://qits.<domain>/`. */
    fun landingRoot(domain: String): String =
        HttpUrl.Builder()
            .scheme("https")
            .host("qits.${normalizeDomain(domain)}")
            .build()
            .toString()

    /** Deep link to a work item: `https://qits.<domain>/work/detail/<qualifiedId>`. */
    fun workItem(domain: String, qualifiedId: String): String =
        HttpUrl.Builder()
            .scheme("https")
            .host("qits.${normalizeDomain(domain)}")
            .addPathSegment("work")
            .addPathSegment("detail")
            .addPathSegment(qualifiedId)
            .build()
            .toString()

    /** Deep link to a release request: `https://qits.<domain>/releases/requests/<qualifiedId>`. */
    fun releaseRequest(domain: String, qualifiedId: String): String =
        HttpUrl.Builder()
            .scheme("https")
            .host("qits.${normalizeDomain(domain)}")
            .addPathSegment("releases")
            .addPathSegment("requests")
            .addPathSegment(qualifiedId)
            .build()
            .toString()

    /** Deep link to an agent: `https://qits.<domain>/agents/<agentId>`. */
    fun agent(domain: String, agentId: String): String =
        HttpUrl.Builder()
            .scheme("https")
            .host("qits.${normalizeDomain(domain)}")
            .addPathSegment("agents")
            .addPathSegment(agentId)
            .build()
            .toString()

    /** The idp's browser-session logout endpoint: `https://idp.qits.<domain>/idp/api/auth/logout`. */
    fun logoutUrl(domain: String): HttpUrl =
        "https://idp.qits.${normalizeDomain(domain)}/idp/api/auth/logout".toHttpUrl()

    /**
     * Classifies [url] against [domain]:
     * - `https` with host equal to [domain] or ending in `.<domain>` (case-insensitive): [NavigationAction.IN_APP].
     * - Any other `http` or `https` URL: [NavigationAction.EXTERNAL_BROWSER].
     * - Any other scheme (`intent:`, `file:`, `content:`, `javascript:`, `blob:`, `data:`, etc.)
     *   or malformed/missing host: [NavigationAction.BLOCK].
     *
     * [allowCleartextLocalhost] is false in production and may be enabled only by instrumentation
     * tests serving cleartext HTTP on localhost subdomains as a secure context without a custom CA.
     */
    fun classify(
        url: String,
        domain: String,
        allowCleartextLocalhost: Boolean = false,
    ): NavigationAction {
        val trimmed = url.trim()
        if (trimmed.startsWith("http:///", ignoreCase = true) || trimmed.startsWith("https:///", ignoreCase = true)) {
            return NavigationAction.BLOCK
        }
        val parsed = trimmed.toHttpUrlOrNull() ?: return NavigationAction.BLOCK
        val host = parsed.host.lowercase(Locale.ROOT)
        if (host.isEmpty()) return NavigationAction.BLOCK
        val normalizedDomain = normalizeDomain(domain)
        val inDomain = normalizedDomain.isNotEmpty() && (host == normalizedDomain || host.endsWith(".$normalizedDomain"))
        val schemeInApp = parsed.scheme == "https" ||
            (allowCleartextLocalhost && parsed.scheme == "http" && normalizedDomain == "localhost")
        return if (inDomain && schemeInApp) {
            NavigationAction.IN_APP
        } else {
            NavigationAction.EXTERNAL_BROWSER
        }
    }

    /** Whether [url] is an in-app platform URL worth remembering across process death. */
    fun isInDomain(url: String, domain: String, allowCleartextLocalhost: Boolean = false): Boolean =
        classify(url, domain, allowCleartextLocalhost) == NavigationAction.IN_APP

    /**
     * Whether [origin] is the exact trusted platform landing origin (`https://qits.<domain>`,
     * default HTTPS port 443, canonical root origin with no userinfo, path, query, or fragment).
     *
     * Unlike [isInDomain], this rejects the apex `<domain>` and every sibling or nested subdomain
     * (`idp.qits.<domain>`, `workspaces.qits.<domain>`, `sub.qits.<domain>`).
     *
     * [allowCleartextLocalhost] is false in production and may be enabled only by instrumentation
     * tests serving cleartext `http://qits.localhost:<port>` as a secure context without a custom CA.
     */
    fun isTrustedLandingOrigin(
        origin: String,
        domain: String,
        allowCleartextLocalhost: Boolean = false,
    ): Boolean {
        val trimmed = origin.trim()
        if (trimmed.isEmpty() || '\\' in trimmed) return false
        if (trimmed.startsWith("http:///", ignoreCase = true) || trimmed.startsWith("https:///", ignoreCase = true)) {
            return false
        }
        val normalizedDomain = normalizeDomain(domain)
        if (normalizedDomain.isEmpty()) return false
        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        if (trimmed.substringAfter("://", "").substringBefore('/').contains('@')) return false
        if (parsed.encodedPath != "/" || parsed.encodedQuery != null || parsed.encodedFragment != null) {
            return false
        }
        val expectedHost = "qits.$normalizedDomain"
        if (!parsed.host.equals(expectedHost, ignoreCase = true)) return false
        return when (parsed.scheme) {
            "https" -> parsed.port == 443
            "http" -> allowCleartextLocalhost && normalizedDomain == "localhost"
            else -> false
        }
    }

    /**
     * Whether [url] is an HTTP(S) page URL whose canonical origin satisfies [isTrustedLandingOrigin]
     * (rejecting sibling subdomains such as `idp.qits.<domain>` and `workspaces.qits.<domain>`,
     * non-443 HTTPS ports, userinfo, backslashes, `about:blank`, `file:`, `javascript:`, etc.).
     *
     * Used to gate one-way native hints injected via `WebView.evaluateJavascript` (qits-6092).
     */
    fun isTrustedLandingUrl(
        url: String?,
        domain: String,
        allowCleartextLocalhost: Boolean = false,
    ): Boolean {
        val trimmed = url?.trim() ?: return false
        if (trimmed.isEmpty() || '\\' in trimmed) return false
        if (trimmed.startsWith("http:///", ignoreCase = true) || trimmed.startsWith("https:///", ignoreCase = true)) {
            return false
        }
        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        val authority = trimmed.substringAfter("://", "").takeWhile { it != '/' && it != '?' && it != '#' }
        if ('@' in authority) return false
        val host = if (':' in parsed.host) "[${parsed.host}]" else parsed.host
        val origin = if (parsed.port == HttpUrl.defaultPort(parsed.scheme)) {
            "${parsed.scheme}://$host"
        } else {
            "${parsed.scheme}://$host:${parsed.port}"
        }
        return isTrustedLandingOrigin(origin, domain, allowCleartextLocalhost)
    }

    /**
     * Exact AndroidX WebKit origin rules (`WebViewCompat.addWebMessageListener`) matching only
     * [isTrustedLandingOrigin]: `https://qits.<domain>` in production, plus `http://qits.localhost:*`
     * solely when [allowCleartextLocalhost] is enabled for localhost instrumentation tests.
     * Returns an empty set when [domain] is blank.
     */
    fun trustedLandingOriginRules(
        domain: String,
        allowCleartextLocalhost: Boolean = false,
    ): Set<String> {
        val normalizedDomain = normalizeDomain(domain)
        if (normalizedDomain.isEmpty()) return emptySet()
        val httpsOrigin = "https://qits.$normalizedDomain"
        return if (allowCleartextLocalhost && normalizedDomain == "localhost") {
            setOf(httpsOrigin, "http://qits.localhost:*")
        } else {
            setOf(httpsOrigin)
        }
    }

    /**
     * Keeps only `content:` URIs returned by a file chooser (case-insensitive scheme),
     * dropping `file:` and any other scheme so a third-party picker cannot hand the WebView
     * a path to this app's own private files.
     */
    fun <T> filterFileChooserUris(uris: Iterable<T>, schemeOf: (T) -> String?): List<T> =
        uris.filter { schemeOf(it).equals("content", ignoreCase = true) }

    private fun normalizeDomain(domain: String): String =
        domain.trim().lowercase(Locale.ROOT).trimEnd('.')
}
