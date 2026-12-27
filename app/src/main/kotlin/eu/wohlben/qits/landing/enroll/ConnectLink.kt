package eu.wohlben.qits.landing.enroll

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** What the person scanned or pasted to connect this phone. */
sealed interface LinkInput {
    /**
     * The idp's link: the page `https://qits.public.<domain>[:port]/connect/?k=<key>#t=<token>`, or
     * `https://idp.qits.<domain>/idp/join/#t=<token>` on the private network. [redeem] is beside that page. A [token] of an invitation is worth an
     * admin account: never log it, nor put it into an address.
     */
    class Link(val token: String, val downloadKey: String, val redeem: HttpUrl) : LinkInput {
        override fun toString(): String = "Link(redeem=$redeem, token=<redacted>)"
    }

    /** A link of the right form to [host], which is not where the platform this app was built for connects devices. */
    data class OtherPlatform(val host: String) : LinkInput

    /** No such link: a bare token too, since it does not say where to connect. */
    data object Invalid : LinkInput

    /** Nothing entered yet. */
    data object Empty : LinkInput
}

/**
 * Reads the idp's link (qits-5480). The token goes only to the two pages of the app's own platform,
 * over https and on any port: a made-up link cannot collect it, nor put the phone into somebody else's
 * network, and no other host below the domain (a workspace's, say) gets it either.
 *
 * No other app and no web page can hand the app a link: it has no intent filter for one. A person scans
 * or pastes it, and presses Connect.
 */
object ConnectLink {
    /** `qits_idp_<download key>~<secret>`; the public host asks for the key, the idp for the whole token. */
    private val TOKEN_FORM = Regex("^qits_idp_(qk1\\.[A-Za-z0-9_-]{11}\\.[A-Za-z0-9_-]{32}\\.[A-Za-z0-9_-]{86})~[A-Za-z0-9_-]+$")

    /** Reads [input] for the platform at [domain]. Surrounding whitespace is ignored. */
    fun parse(input: String, domain: String): LinkInput {
        val text = input.trim()
        if (text.isEmpty()) return LinkInput.Empty
        val page = text.toHttpUrlOrNull()?.takeIf { it.isHttps } ?: return LinkInput.Invalid
        val token = page.fragment.orEmpty().split('&').firstOrNull { it.startsWith("t=") }?.removePrefix("t=")
        val match = token?.let(TOKEN_FORM::matchEntire) ?: return LinkInput.Invalid
        val path = when (page.host) {
            "qits.public.$domain" -> "/connect"
            "idp.qits.$domain" -> "/idp/join"
            else -> return LinkInput.OtherPlatform(page.host)
        }
        if (page.encodedPath.trimEnd('/') != path) return LinkInput.Invalid
        val redeem = page.newBuilder()
            .username("").password("")
            .encodedPath("$path/redeem")
            .query(null)
            .fragment(null)
            .build()
        return LinkInput.Link(token, match.groupValues[1], redeem)
    }
}

/** The peer name the redeem sends: network-access's rule, a DNS label. */
object DeviceName {
    private val FORM = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")
    const val MAX_LENGTH = 63
    private const val FALLBACK = "android"

    fun isValid(name: String): Boolean = FORM.matches(name)

    /**
     * A valid name made from the phone's model ("Pixel 8 Pro" becomes `pixel-8-pro`): lower case,
     * every run of other characters one dash, no dash at either end, at most 63 characters.
     */
    fun defaultFor(model: String?): String {
        val name = (model ?: "").lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .take(MAX_LENGTH)
            .trim('-')
        return name.ifEmpty { FALLBACK }
    }
}
