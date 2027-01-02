package eu.wohlben.qits.landing.web

import eu.wohlben.qits.integrations.android.agents.AgentSummary
import eu.wohlben.qits.integrations.android.voice.VoiceAgentRef
import eu.wohlben.qits.integrations.android.voice.VoiceLiveState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * Pure-Kotlin coordinator for the trusted-origin WebView <-> native Voice Live bridge (qits-6182).
 *
 * Registered via `WebViewCompat.addWebMessageListener` under [JS_OBJECT_NAME] strictly for
 * [WebAddress.trustedLandingOriginRules]. Every incoming message is additionally validated against
 * `isMainFrame` and [WebAddress.isTrustedLandingOrigin] before parsing JSON or delegating to
 * native `VoiceLiveHandle`.
 */
class WebVoiceBridge(
    private val domain: String,
    private val allowCleartextLocalhost: Boolean = false,
    private val currentState: () -> VoiceLiveState,
    private val onStart: (VoiceAgentRef) -> Unit,
    private val onStop: (sendStopCommand: Boolean) -> Unit,
    private val onToggleMute: () -> Unit,
    private val onSetMuted: (Boolean) -> Unit,
) {
    sealed interface Command {
        data object Sync : Command
        data class Start(val agent: VoiceAgentRef) : Command
        data class Stop(val sendStopCommand: Boolean) : Command
        data object ToggleMute : Command
        data class SetMuted(val muted: Boolean) : Command
    }

    private var replySink: ((String) -> Unit)? = null
    private var lastSentPayload: String? = null

    /**
     * Handles one incoming message from `WebViewCompat.WebMessageListener.onPostMessage`.
     *
     * Returns `true` when the message came from the trusted landing main frame and parsed into a
     * valid [Command]; returns `false` and takes no action for subframes, untrusted origins, or
     * malformed/unknown payloads.
     */
    fun onWebMessage(
        rawMessage: String?,
        sourceOrigin: String?,
        isMainFrame: Boolean,
        reply: (String) -> Unit,
    ): Boolean {
        if (!isMainFrame) return false
        if (sourceOrigin == null || !WebAddress.isTrustedLandingOrigin(sourceOrigin, domain, allowCleartextLocalhost)) {
            return false
        }
        val command = parseCommand(rawMessage) ?: return false
        replySink = reply

        when (command) {
            Command.Sync -> pushState(currentState(), force = true)
            is Command.Start -> {
                val state = currentState()
                if (state.isActive && state.activeAgentId == command.agent.agentId) {
                    pushState(state, force = true)
                } else {
                    lastSentPayload = null
                    onStart(command.agent)
                }
            }
            is Command.Stop -> {
                lastSentPayload = null
                onStop(command.sendStopCommand)
            }
            Command.ToggleMute -> onToggleMute()
            is Command.SetMuted -> onSetMuted(command.muted)
        }
        return true
    }

    /** Pushes [state] to the active trusted main-frame reply channel when changed. */
    fun onStateChanged(state: VoiceLiveState) {
        pushState(state, force = false)
    }

    /** Drops any stored reply channel on WebView teardown or navigation away from the landing origin. */
    fun detachReply() {
        replySink = null
        lastSentPayload = null
    }

    private fun pushState(state: VoiceLiveState, force: Boolean) {
        val sink = replySink ?: return
        val payload = encodeState(state)
        if (!force && payload == lastSentPayload) return
        lastSentPayload = payload
        sink(payload)
    }

    companion object {
        const val JS_OBJECT_NAME: String = "__qitsNativeVoice"
        const val MAX_MESSAGE_CHARS: Int = 8_192

        fun parseCommand(rawMessage: String?): Command? {
            if (rawMessage.isNullOrBlank() || rawMessage.length > MAX_MESSAGE_CHARS) return null
            val obj = runCatching { Json.parseToJsonElement(rawMessage) }.getOrNull() as? JsonObject
                ?: return null
            val type = obj.stringOrNull("type") ?: return null
            return when (type) {
                "sync" -> Command.Sync
                "start" -> parseStart(obj)
                "stop" -> parseStop(obj)
                "toggleMute" -> Command.ToggleMute
                "setMuted" -> parseSetMuted(obj)
                else -> null
            }
        }

        fun encodeState(state: VoiceLiveState): String {
            val payload = when (state) {
                VoiceLiveState.Idle -> buildJsonObject {
                    put("type", "state")
                    put("state", "idle")
                    put("agentId", JsonNull)
                    put("agentLabel", JsonNull)
                    put("harness", JsonNull)
                    put("muted", false)
                    put("error", JsonNull)
                    put("hint", JsonNull)
                }

                is VoiceLiveState.Connecting -> buildJsonObject {
                    put("type", "state")
                    put("state", "connecting")
                    put("agentId", state.agent.agentId)
                    put("agentLabel", state.agent.title)
                    put("harness", state.agent.harness)
                    put("muted", false)
                    put("error", JsonNull)
                    put("hint", JsonNull)
                }

                is VoiceLiveState.Reconnecting -> buildJsonObject {
                    put("type", "state")
                    put("state", "reconnecting")
                    put("agentId", state.agent.agentId)
                    put("agentLabel", state.agent.title)
                    put("harness", state.agent.harness)
                    put("muted", state.muted)
                    put("error", JsonNull)
                    put("hint", JsonNull)
                }

                is VoiceLiveState.Live -> buildJsonObject {
                    put("type", "state")
                    put("state", "live")
                    put("agentId", state.agent.agentId)
                    put("agentLabel", state.agent.title)
                    put("harness", state.agent.harness)
                    put("muted", state.muted)
                    put("error", JsonNull)
                    val hint = state.hint
                    if (hint != null) put("hint", hint) else put("hint", JsonNull)
                }

                is VoiceLiveState.Error -> buildJsonObject {
                    put("type", "state")
                    put("state", "error")
                    val agent = state.agent
                    if (agent != null) {
                        put("agentId", agent.agentId)
                        put("agentLabel", agent.title)
                        put("harness", agent.harness)
                    } else {
                        put("agentId", JsonNull)
                        put("agentLabel", JsonNull)
                        put("harness", JsonNull)
                    }
                    put("muted", false)
                    put("error", state.message)
                    put("hint", JsonNull)
                }
            }
            return payload.toString()
        }

        private fun parseStart(obj: JsonObject): Command.Start? {
            val agentId = obj.stringOrNull("agentId")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val rawLabel = obj["agentLabel"]
            val title = when {
                rawLabel == null || rawLabel is JsonNull -> agentId.take(8)
                rawLabel is JsonPrimitive && rawLabel.isString ->
                    rawLabel.content.trim().takeIf { it.isNotEmpty() } ?: agentId.take(8)
                else -> return null
            }

            val rawHarness = obj["harness"]
            val harness = when {
                rawHarness == null || rawHarness is JsonNull -> AgentSummary.HARNESS_AGY
                rawHarness is JsonPrimitive && rawHarness.isString -> {
                    val normalized = rawHarness.content.trim().uppercase(Locale.ROOT)
                    when {
                        normalized.isEmpty() -> AgentSummary.HARNESS_AGY
                        AgentSummary.isVoiceLiveHarness(normalized) -> normalized
                        else -> return null
                    }
                }
                else -> return null
            }
            return Command.Start(VoiceAgentRef(agentId = agentId, title = title, harness = harness))
        }

        private fun parseStop(obj: JsonObject): Command.Stop? {
            val raw = obj["sendStopCommand"]
            val sendStop = when {
                raw == null || raw is JsonNull -> true
                raw is JsonPrimitive && !raw.isString -> raw.booleanOrNull ?: return null
                else -> return null
            }
            return Command.Stop(sendStopCommand = sendStop)
        }

        private fun parseSetMuted(obj: JsonObject): Command.SetMuted? {
            val raw = obj["muted"] as? JsonPrimitive ?: return null
            if (raw.isString) return null
            val muted = raw.booleanOrNull ?: return null
            return Command.SetMuted(muted = muted)
        }

        private fun JsonObject.stringOrNull(key: String): String? {
            val prim = this[key] as? JsonPrimitive ?: return null
            return if (prim.isString) prim.content else null
        }
    }
}
