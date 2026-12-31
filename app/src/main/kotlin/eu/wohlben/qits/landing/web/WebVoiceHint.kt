package eu.wohlben.qits.landing.web

import kotlinx.serialization.json.JsonPrimitive

/**
 * Pure-Kotlin builder for the one-way native Voice Live -> WebView hint script (qits-6092).
 *
 * Updates `window.__qitsNativeVoiceAgentId` and dispatches the `qits:native-voice-agent`
 * `CustomEvent` without any `addJavascriptInterface` bridge.
 */
object WebVoiceHint {
    const val WINDOW_KEY: String = "__qitsNativeVoiceAgentId"
    const val EVENT_NAME: String = "qits:native-voice-agent"

    /**
     * Returns an immediately invoked JavaScript expression setting `window.__qitsNativeVoiceAgentId`
     * to the trimmed [agentId] (or `null` when null/blank) and dispatching
     * `CustomEvent('qits:native-voice-agent', { detail: { agentId: id } })`.
     */
    fun script(agentId: String?): String {
        val clean = agentId?.trim()?.takeIf { it.isNotEmpty() }
        val literal = if (clean == null) {
            "null"
        } else {
            JsonPrimitive(clean)
                .toString()
                .replace("<", "\\u003c")
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029")
        }
        return "(() => { const id = $literal; window.$WINDOW_KEY = id; " +
            "window.dispatchEvent(new CustomEvent('$EVENT_NAME', { detail: { agentId: id } })); })();"
    }
}
