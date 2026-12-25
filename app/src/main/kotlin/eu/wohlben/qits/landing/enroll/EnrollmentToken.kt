package eu.wohlben.qits.landing.enroll

/**
 * What the person pasted or scanned: a qits-onboarding token, either bare or inside the redeem page's
 * link, the QR the landing page shows, `https://public.qits.<domain>/onboarding/?k=<key>#t=<token>`
 * (before qits-5197 `…/onboarding/#t=<token>`). A token is `qits_onb_<kind>_<key>~<secret>` and, from
 * before qits-5197, `qits_onb_<kind>_<secret>` without a key. Only a DEVICE token (`_d_`) enrolls the app.
 */
sealed interface TokenInput {
    /** A device token, ready to redeem. Never log it. */
    data class Device(val token: String) : TokenInput {
        override fun toString(): String = "Device(token=<redacted>)"
    }

    /** A token of another kind: a person, workstation or target token, which is not for a phone. */
    data class WrongKind(val kind: TokenKind) : TokenInput

    /** Neither a token nor a link carrying one. */
    data object Invalid : TokenInput

    /** Nothing entered yet. */
    data object Empty : TokenInput
}

/** The kinds a token's letter names (qits-onboarding `tokens.KindOfToken`). */
enum class TokenKind(val letter: Char, val label: String) {
    PERSON('p', "person"),
    DEVICE('d', "device"),
    WORKSTATION('w', "workstation"),
    TARGET('t', "target"),
}

object EnrollmentToken {
    private const val PREFIX = "qits_onb_"

    /**
     * The whole token: the prefix, the kind letter, the download key and `~` when it has one, and 43
     * characters of unpadded base64url (32 bytes). The key is `qk1.<kid>.<payload>.<sig>`, 135
     * characters (qits-5197).
     */
    private val TOKEN_FORM = Regex("^qits_onb_([pdwt])_(?:(qk1\\.[A-Za-z0-9_-]{11}\\.[A-Za-z0-9_-]{32}\\.[A-Za-z0-9_-]{86})~)?[A-Za-z0-9_-]{43}$")

    /**
     * Reads [input]: a bare token, or a link whose fragment carries `t=<token>` (the redeem page's
     * QR). Surrounding whitespace is ignored.
     */
    fun parse(input: String): TokenInput {
        val text = input.trim()
        if (text.isEmpty()) return TokenInput.Empty
        val candidate = if (text.startsWith(PREFIX)) text else fromLink(text) ?: return TokenInput.Invalid
        val match = TOKEN_FORM.matchEntire(candidate) ?: return TokenInput.Invalid
        val kind = TokenKind.entries.first { it.letter == match.groupValues[1][0] }
        return if (kind == TokenKind.DEVICE) TokenInput.Device(candidate) else TokenInput.WrongKind(kind)
    }

    /**
     * The download key [token] carries (the part between `qits_onb_<kind>_` and `~`), or null for a
     * token from before qits-5197, which has none. The public host lets a request through only with
     * it (`Qits-Key`). The key alone joins nothing; it is no secret, but it is not logged either.
     */
    fun downloadKey(token: String): String? = TOKEN_FORM.matchEntire(token)?.groups?.get(2)?.value

    /**
     * The `t` parameter of a link's fragment (`…/onboarding/?k=<key>#t=<token>`), or null. The
     * token carries its key, so the link's `k` is not read.
     */
    private fun fromLink(text: String): String? {
        if (!text.startsWith("https://") && !text.startsWith("http://")) return null
        val fragment = text.substringAfter('#', missingDelimiterValue = "").takeIf { it.isNotEmpty() } ?: return null
        return fragment.split('&')
            .firstOrNull { it.startsWith("t=") }
            ?.removePrefix("t=")
            ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
    }
}

/** The peer name the redeem sends: network-access's rule, a DNS label (qits-onboarding `nameForm`). */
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
