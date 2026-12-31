package eu.wohlben.qits.landing.web

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebVoiceHintTest {

    @Test
    fun `emits null literal when agentId is null or blank`() {
        val expected = "(() => { const id = null; window.__qitsNativeVoiceAgentId = id; " +
            "window.dispatchEvent(new CustomEvent('qits:native-voice-agent', { detail: { agentId: id } })); })();"
        assertEquals(expected, WebVoiceHint.script(null))
        assertEquals(expected, WebVoiceHint.script(""))
        assertEquals(expected, WebVoiceHint.script("   \t\n  "))
    }

    @Test
    fun `trims and encodes normal agent IDs cleanly`() {
        val expected = "(() => { const id = \"00000000-0000-4000-8000-0000000000a1\"; window.__qitsNativeVoiceAgentId = id; " +
            "window.dispatchEvent(new CustomEvent('qits:native-voice-agent', { detail: { agentId: id } })); })();"
        assertEquals(expected, WebVoiceHint.script("00000000-0000-4000-8000-0000000000a1"))
        assertEquals(expected, WebVoiceHint.script("  00000000-0000-4000-8000-0000000000a1 \n "))
    }

    @Test
    fun `escapes quotes, backslashes, control chars, angle brackets, and Unicode line separators`() {
        val nasty = "id\"with'quotes\\and\nlines\r\t</script><script>alert(1)</script>\u2028sep\u2029end"
        val script = WebVoiceHint.script(nasty)

        assertFalse('<' in script, "Raw '<' must never appear in script: $script")
        assertFalse('\u2028' in script, "Raw U+2028 must never appear in script")
        assertFalse('\u2029' in script, "Raw U+2029 must never appear in script")
        assertFalse('\n' in script, "Raw newline must never appear in script")
        assertFalse('\r' in script, "Raw carriage return must never appear in script")
        assertTrue(script.contains("\\u003c/script>\\u003cscript>"))
        assertTrue(script.contains("\\u2028sep\\u2029end"))

        val prefix = "(() => { const id = "
        val suffix = "; window.__qitsNativeVoiceAgentId = id; " +
            "window.dispatchEvent(new CustomEvent('qits:native-voice-agent', { detail: { agentId: id } })); })();"
        assertTrue(script.startsWith(prefix))
        assertTrue(script.endsWith(suffix))
        val jsonLiteral = script.removePrefix(prefix).removeSuffix(suffix)
        assertEquals(nasty, Json.parseToJsonElement(jsonLiteral).jsonPrimitive.content)
    }
}
