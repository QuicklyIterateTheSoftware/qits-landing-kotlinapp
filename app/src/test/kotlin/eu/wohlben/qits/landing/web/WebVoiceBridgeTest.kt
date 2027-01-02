package eu.wohlben.qits.landing.web

import eu.wohlben.qits.integrations.android.agents.AgentSummary
import eu.wohlben.qits.integrations.android.voice.VoiceAgentRef
import eu.wohlben.qits.integrations.android.voice.VoiceLiveState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebVoiceBridgeTest {

    private val domain = "example.test"
    private val trustedOrigin = "https://qits.example.test"

    @Test
    fun `parses valid sync, start, stop, toggleMute, and setMuted commands`() {
        assertEquals(WebVoiceBridge.Command.Sync, WebVoiceBridge.parseCommand("""{"type":"sync"}"""))
        assertEquals(
            WebVoiceBridge.Command.Start(VoiceAgentRef("agent-1", "Refiner", AgentSummary.HARNESS_AGY)),
            WebVoiceBridge.parseCommand("""{"type":"start","agentId":" agent-1 ","agentLabel":" Refiner ","harness":"AGY"}"""),
        )
        assertEquals(
            WebVoiceBridge.Command.Start(VoiceAgentRef("agent-2", "Claude Desk", AgentSummary.HARNESS_CLAUDE)),
            WebVoiceBridge.parseCommand("""{"type":"start","agentId":"agent-2","agentLabel":"Claude Desk","harness":"claude"}"""),
        )
        // Omitted harness defaults to AGY; blank/missing label falls back to agentId.take(8).
        assertEquals(
            WebVoiceBridge.Command.Start(VoiceAgentRef("00000000-0000-4000-8000-0000000000a1", "00000000", AgentSummary.HARNESS_AGY)),
            WebVoiceBridge.parseCommand("""{"type":"start","agentId":"00000000-0000-4000-8000-0000000000a1"}"""),
        )
        assertEquals(
            WebVoiceBridge.Command.Start(VoiceAgentRef("a1", "a1", AgentSummary.HARNESS_AGY)),
            WebVoiceBridge.parseCommand("""{"type":"start","agentId":"a1","agentLabel":"   ","harness":null}"""),
        )
        assertEquals(
            WebVoiceBridge.Command.Stop(sendStopCommand = true),
            WebVoiceBridge.parseCommand("""{"type":"stop"}"""),
        )
        assertEquals(
            WebVoiceBridge.Command.Stop(sendStopCommand = false),
            WebVoiceBridge.parseCommand("""{"type":"stop","sendStopCommand":false}"""),
        )
        assertEquals(
            WebVoiceBridge.Command.ToggleMute,
            WebVoiceBridge.parseCommand("""{"type":"toggleMute"}"""),
        )
        assertEquals(
            WebVoiceBridge.Command.SetMuted(true),
            WebVoiceBridge.parseCommand("""{"type":"setMuted","muted":true}"""),
        )
        assertEquals(
            WebVoiceBridge.Command.SetMuted(false),
            WebVoiceBridge.parseCommand("""{"type":"setMuted","muted":false}"""),
        )
    }

    @Test
    fun `rejects malformed, oversized, unknown, and invalid-typed commands safely`() {
        val invalid = listOf(
            null,
            "",
            "   ",
            "not json",
            "[]",
            "\"start\"",
            "123",
            "{}",
            """{"type":42}""",
            """{"type":"unknown"}""",
            """{"type":"start"}""",
            """{"type":"start","agentId":"   "}""",
            """{"type":"start","agentId":123}""",
            """{"type":"start","agentId":"a1","agentLabel":123}""",
            """{"type":"start","agentId":"a1","harness":"CODEX"}""",
            """{"type":"start","agentId":"a1","harness":123}""",
            """{"type":"stop","sendStopCommand":"true"}""",
            """{"type":"stop","sendStopCommand":1}""",
            """{"type":"setMuted"}""",
            """{"type":"setMuted","muted":"true"}""",
            """{"type":"setMuted","muted":null}""",
            """{"type":"start","agentId":"${"a".repeat(WebVoiceBridge.MAX_MESSAGE_CHARS + 1)}"}""",
        )
        for (raw in invalid) {
            assertNull(WebVoiceBridge.parseCommand(raw), "Expected null for payload=$raw")
        }
    }

    @Test
    fun `encodes idle, connecting, reconnecting, live, and error voice states symmetrically`() {
        val idle = Json.parseToJsonElement(WebVoiceBridge.encodeState(VoiceLiveState.Idle)).jsonObject
        assertEquals("state", idle["type"]?.jsonPrimitive?.content)
        assertEquals("idle", idle["state"]?.jsonPrimitive?.content)
        assertEquals(JsonNull, idle["agentId"])
        assertEquals(JsonNull, idle["agentLabel"])
        assertEquals(JsonNull, idle["harness"])
        assertFalse(idle["muted"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, idle["error"])
        assertEquals(JsonNull, idle["hint"])

        val agent = VoiceAgentRef("a1", "Refiner", AgentSummary.HARNESS_CLAUDE)
        val connecting = Json.parseToJsonElement(WebVoiceBridge.encodeState(VoiceLiveState.Connecting(agent))).jsonObject
        assertEquals("connecting", connecting["state"]?.jsonPrimitive?.content)
        assertEquals("a1", connecting["agentId"]?.jsonPrimitive?.content)
        assertEquals("Refiner", connecting["agentLabel"]?.jsonPrimitive?.content)
        assertEquals("CLAUDE", connecting["harness"]?.jsonPrimitive?.content)
        assertFalse(connecting["muted"]!!.jsonPrimitive.boolean)

        val reconnecting = Json.parseToJsonElement(
            WebVoiceBridge.encodeState(VoiceLiveState.Reconnecting(agent, attempt = 2, maxAttempts = 6, muted = true)),
        ).jsonObject
        assertEquals("reconnecting", reconnecting["state"]?.jsonPrimitive?.content)
        assertEquals("a1", reconnecting["agentId"]?.jsonPrimitive?.content)
        assertEquals("Refiner", reconnecting["agentLabel"]?.jsonPrimitive?.content)
        assertEquals("CLAUDE", reconnecting["harness"]?.jsonPrimitive?.content)
        assertTrue(reconnecting["muted"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, reconnecting["error"])
        assertEquals(JsonNull, reconnecting["hint"])

        val live = Json.parseToJsonElement(
            WebVoiceBridge.encodeState(VoiceLiveState.Live(agent, muted = true, hint = "Waiting for Claude audio…")),
        ).jsonObject
        assertEquals("live", live["state"]?.jsonPrimitive?.content)
        assertEquals("a1", live["agentId"]?.jsonPrimitive?.content)
        assertTrue(live["muted"]!!.jsonPrimitive.boolean)
        assertEquals("Waiting for Claude audio…", live["hint"]?.jsonPrimitive?.content)
        assertEquals(JsonNull, live["error"])

        val err = Json.parseToJsonElement(
            WebVoiceBridge.encodeState(VoiceLiveState.Error(agent, "Microphone permission is required.")),
        ).jsonObject
        assertEquals("error", err["state"]?.jsonPrimitive?.content)
        assertEquals("a1", err["agentId"]?.jsonPrimitive?.content)
        assertEquals("Microphone permission is required.", err["error"]?.jsonPrimitive?.content)
        assertFalse(err["muted"]!!.jsonPrimitive.boolean)

        val anonErr = Json.parseToJsonElement(
            WebVoiceBridge.encodeState(VoiceLiveState.Error(null, "Disconnected")),
        ).jsonObject
        assertEquals("error", anonErr["state"]?.jsonPrimitive?.content)
        assertEquals(JsonNull, anonErr["agentId"])
        assertEquals("Disconnected", anonErr["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `rejects untrusted origins and subframes without invoking any voice callback`() {
        var state: VoiceLiveState = VoiceLiveState.Idle
        val started = mutableListOf<VoiceAgentRef>()
        val stopped = mutableListOf<Boolean>()
        var toggled = 0
        val setMutedCalls = mutableListOf<Boolean>()
        val replies = mutableListOf<String>()

        val bridge = WebVoiceBridge(
            domain = domain,
            currentState = { state },
            onStart = { started += it },
            onStop = { stopped += it },
            onToggleMute = { toggled++ },
            onSetMuted = { setMutedCalls += it },
        )

        // Subframe even on trusted origin must be refused.
        assertFalse(
            bridge.onWebMessage(
                rawMessage = """{"type":"start","agentId":"a1"}""",
                sourceOrigin = trustedOrigin,
                isMainFrame = false,
                reply = { replies += it },
            ),
        )

        val untrustedOrigins = listOf(
            null,
            "",
            "https://example.test",
            "https://idp.qits.example.test",
            "https://workspaces.qits.example.test",
            "https://evil.example.com",
            "http://qits.example.test",
            "https://qits.example.test:8443",
            "https://qits.example.test/work",
        )
        for (origin in untrustedOrigins) {
            assertFalse(
                bridge.onWebMessage(
                    rawMessage = """{"type":"start","agentId":"a1"}""",
                    sourceOrigin = origin,
                    isMainFrame = true,
                    reply = { replies += it },
                ),
                "Expected rejection for origin=$origin",
            )
            assertFalse(
                bridge.onWebMessage(
                    rawMessage = """{"type":"stop"}""",
                    sourceOrigin = origin,
                    isMainFrame = true,
                    reply = { replies += it },
                ),
            )
            assertFalse(
                bridge.onWebMessage(
                    rawMessage = """{"type":"sync"}""",
                    sourceOrigin = origin,
                    isMainFrame = true,
                    reply = { replies += it },
                ),
            )
        }

        // State changes must not push to any untrusted reply channel.
        state = VoiceLiveState.Connecting(VoiceAgentRef("a1", "Alpha"))
        bridge.onStateChanged(state)

        assertTrue(started.isEmpty())
        assertTrue(stopped.isEmpty())
        assertEquals(0, toggled)
        assertTrue(setMutedCalls.isEmpty())
        assertTrue(replies.isEmpty())
    }

    @Test
    fun `delegates start, mute, stop, deduplicates same-agent start, and pushes state changes strictly to trusted main frame`() {
        var state: VoiceLiveState = VoiceLiveState.Idle
        val started = mutableListOf<VoiceAgentRef>()
        val stopped = mutableListOf<Boolean>()
        var toggled = 0
        val setMutedCalls = mutableListOf<Boolean>()
        val replies = mutableListOf<String>()

        lateinit var bridge: WebVoiceBridge
        bridge = WebVoiceBridge(
            domain = domain,
            currentState = { state },
            onStart = { agent ->
                started += agent
                state = VoiceLiveState.Connecting(agent)
                bridge.onStateChanged(state)
            },
            onStop = { sendStop ->
                stopped += sendStop
                state = VoiceLiveState.Idle
                bridge.onStateChanged(state)
            },
            onToggleMute = {
                toggled++
                val live = state as? VoiceLiveState.Live ?: return@WebVoiceBridge
                state = live.copy(muted = !live.muted)
                bridge.onStateChanged(state)
            },
            onSetMuted = { muted ->
                setMutedCalls += muted
                val live = state as? VoiceLiveState.Live ?: return@WebVoiceBridge
                state = live.copy(muted = muted)
                bridge.onStateChanged(state)
            },
        )

        // 1. Initial sync immediately returns Idle state.
        assertTrue(bridge.onWebMessage("""{"type":"sync"}""", trustedOrigin, true) { replies += it })
        assertEquals(1, replies.size)
        assertEquals("idle", Json.parseToJsonElement(replies.last()).jsonObject["state"]?.jsonPrimitive?.content)

        // 2. Start delegates to native onStart and pushes Connecting.
        assertTrue(
            bridge.onWebMessage(
                """{"type":"start","agentId":"a1","agentLabel":"Refiner","harness":"CLAUDE"}""",
                trustedOrigin,
                true,
            ) { replies += it },
        )
        assertEquals(listOf(VoiceAgentRef("a1", "Refiner", "CLAUDE")), started)
        assertEquals("connecting", Json.parseToJsonElement(replies.last()).jsonObject["state"]?.jsonPrimitive?.content)

        // 3. Native transitions to Live -> pushed to web. Duplicate state update is deduplicated.
        state = VoiceLiveState.Live(VoiceAgentRef("a1", "Refiner", "CLAUDE"), muted = false)
        bridge.onStateChanged(state)
        val countAfterLive = replies.size
        bridge.onStateChanged(state)
        assertEquals(countAfterLive, replies.size)
        assertEquals("live", Json.parseToJsonElement(replies.last()).jsonObject["state"]?.jsonPrimitive?.content)

        // 4. Duplicate start for same active agent does not call onStart again, but re-syncs state.
        assertTrue(
            bridge.onWebMessage("""{"type":"start","agentId":"a1","agentLabel":"Refiner","harness":"CLAUDE"}""", trustedOrigin, true) {
                replies += it
            },
        )
        assertEquals(1, started.size)
        assertEquals(countAfterLive + 1, replies.size)

        // 5. Toggle mute and explicit setMuted delegate cleanly and push updated mute state.
        assertTrue(bridge.onWebMessage("""{"type":"toggleMute"}""", trustedOrigin, true) { replies += it })
        assertEquals(1, toggled)
        assertTrue(Json.parseToJsonElement(replies.last()).jsonObject["muted"]!!.jsonPrimitive.boolean)

        assertTrue(bridge.onWebMessage("""{"type":"setMuted","muted":false}""", trustedOrigin, true) { replies += it })
        assertEquals(listOf(false), setMutedCalls)
        assertFalse(Json.parseToJsonElement(replies.last()).jsonObject["muted"]!!.jsonPrimitive.boolean)

        // 6. Switching to a different agent delegates onStart for the new agent.
        assertTrue(
            bridge.onWebMessage("""{"type":"start","agentId":"a2","agentLabel":"Ad Hoc","harness":"AGY"}""", trustedOrigin, true) {
                replies += it
            },
        )
        assertEquals(2, started.size)
        assertEquals(VoiceAgentRef("a2", "Ad Hoc", "AGY"), started.last())
        assertEquals("a2", Json.parseToJsonElement(replies.last()).jsonObject["agentId"]?.jsonPrimitive?.content)

        // 7. Stop delegates to native onStop with sendStopCommand and pushes Idle.
        assertTrue(bridge.onWebMessage("""{"type":"stop","sendStopCommand":true}""", trustedOrigin, true) { replies += it })
        assertEquals(listOf(true), stopped)
        assertEquals("idle", Json.parseToJsonElement(replies.last()).jsonObject["state"]?.jsonPrimitive?.content)

        // 8. After detachReply (e.g. navigating to idp), state updates no longer push to old channel.
        val beforeDetach = replies.size
        bridge.detachReply()
        state = VoiceLiveState.Connecting(VoiceAgentRef("a3", "Native Only"))
        bridge.onStateChanged(state)
        assertEquals(beforeDetach, replies.size)
    }

    @Test
    fun `allows cleartext localhost origin only when explicitly opted in`() {
        val started = mutableListOf<VoiceAgentRef>()
        val prodBridge = WebVoiceBridge(
            domain = "localhost",
            allowCleartextLocalhost = false,
            currentState = { VoiceLiveState.Idle },
            onStart = { started += it },
            onStop = {},
            onToggleMute = {},
            onSetMuted = {},
        )
        assertFalse(
            prodBridge.onWebMessage("""{"type":"start","agentId":"a1"}""", "http://qits.localhost:18443", true) {},
        )
        assertTrue(started.isEmpty())

        val testBridge = WebVoiceBridge(
            domain = "localhost",
            allowCleartextLocalhost = true,
            currentState = { VoiceLiveState.Idle },
            onStart = { started += it },
            onStop = {},
            onToggleMute = {},
            onSetMuted = {},
        )
        assertTrue(
            testBridge.onWebMessage("""{"type":"start","agentId":"a1","agentLabel":"Local"}""", "http://qits.localhost:18443", true) {},
        )
        assertEquals(listOf(VoiceAgentRef("a1", "Local", AgentSummary.HARNESS_AGY)), started)
    }

    @Test
    fun `retry after error pushes repeated error state back to web`() {
        val replies = mutableListOf<String>()
        var state: VoiceLiveState = VoiceLiveState.Idle
        lateinit var bridge: WebVoiceBridge
        bridge = WebVoiceBridge(
            domain = domain,
            currentState = { state },
            onStart = { agent ->
                state = VoiceLiveState.Error(agent, "Microphone permission is required.")
                bridge.onStateChanged(state)
            },
            onStop = {},
            onToggleMute = {},
            onSetMuted = {},
        )

        assertTrue(bridge.onWebMessage("""{"type":"start","agentId":"a1","agentLabel":"Refiner"}""", trustedOrigin, true) { replies += it })
        assertEquals(1, replies.size)
        assertEquals("error", Json.parseToJsonElement(replies[0]).jsonObject["state"]?.jsonPrimitive?.content)

        // Retrying start with the same failure still delivers the error snapshot again.
        assertTrue(bridge.onWebMessage("""{"type":"start","agentId":"a1","agentLabel":"Refiner"}""", trustedOrigin, true) { replies += it })
        assertEquals(2, replies.size)
        assertEquals("error", Json.parseToJsonElement(replies[1]).jsonObject["state"]?.jsonPrimitive?.content)
    }
}
