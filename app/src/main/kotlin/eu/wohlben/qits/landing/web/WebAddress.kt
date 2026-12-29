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

    /** Deep link to a work item: `https://qits.<domain>/projects/<slug>/work/detail/<qualifiedId>`. */
    fun workItem(domain: String, slug: String, qualifiedId: String): String =
        HttpUrl.Builder()
            .scheme("https")
            .host("qits.${normalizeDomain(domain)}")
            .addPathSegment("projects")
            .addPathSegment(slug)
            .addPathSegment("work")
            .addPathSegment("detail")
            .addPathSegment(qualifiedId)
            .build()
            .toString()

    /** Deep link to a release request: `https://qits.<domain>/projects/<slug>/releases/requests/<qualifiedId>`. */
    fun releaseRequest(domain: String, slug: String, qualifiedId: String): String =
        HttpUrl.Builder()
            .scheme("https")
            .host("qits.${normalizeDomain(domain)}")
            .addPathSegment("projects")
            .addPathSegment(slug)
            .addPathSegment("releases")
            .addPathSegment("requests")
            .addPathSegment(qualifiedId)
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
     * Keeps only `content:` URIs returned by a file chooser (case-insensitive scheme),
     * dropping `file:` and any other scheme so a third-party picker cannot hand the WebView
     * a path to this app's own private files.
     */
    fun <T> filterFileChooserUris(uris: Iterable<T>, schemeOf: (T) -> String?): List<T> =
        uris.filter { schemeOf(it).equals("content", ignoreCase = true) }

    private fun normalizeDomain(domain: String): String =
        domain.trim().lowercase(Locale.ROOT).trimEnd('.')
}
