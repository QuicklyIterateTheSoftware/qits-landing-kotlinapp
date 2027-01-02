package eu.wohlben.qits.landing.pitch

import eu.wohlben.qits.landing.agents.AgentSummary
import eu.wohlben.qits.landing.api.ApiResult
import eu.wohlben.qits.landing.auth.NotSignedInException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AgentImageClientTest {

    private val samplePng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    private val sampleMetadata = PitchCaptureMetadata(
        targetId = "voice.live_bar",
        screen = "agents",
        widthPx = 1080,
        heightPx = 216,
        widthDp = 360,
        heightDp = 72,
        density = 3.0f,
        colorScheme = PitchColorScheme.DARK,
        label = "Voice Live bar",
    )

    @Test
    fun `uploads PNG to agent images endpoint then sends prompt with structured metadata and note`(): Unit = runBlocking {
        val server = MockWebServer().apply {
            enqueue(
                MockResponse.Builder()
                    .code(201)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"path":"/workspace/.qits-images/0193a1b2.png"}""")
                    .build(),
            )
            enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"agentId":"agent-1","delivered":true,"launched":false,"resumed":false,"detail":"Queued"}""")
                    .build(),
            )
            start()
        }
        try {
            val client = AgentImageClient(OkHttpClient(), "${server.url("/")}".toHttpUrl())
            val capture = CapturedPitchImage(samplePng, sampleMetadata)

            val result = client.submit("agent-1", capture, "Make the mute button larger")
            assertInstanceOf(ApiResult.Ok::class.java, result)
            val receipt = (result as ApiResult.Ok).value
            assertEquals("agent-1", receipt.agentId)
            assertEquals("/workspace/.qits-images/0193a1b2.png", receipt.imagePath)
            assertTrue(receipt.delivered)

            val uploadReq = server.takeRequest()
            assertEquals("POST", uploadReq.method)
            assertEquals("/workspaces/agent/agent-1/images", uploadReq.url.encodedPath)
            assertTrue(uploadReq.headers["Content-Type"].orEmpty().startsWith("image/png"))
            assertEquals("application/json", uploadReq.headers["Accept"])
            assertArrayEquals(samplePng, uploadReq.body?.toByteArray())

            val promptReq = server.takeRequest()
            assertEquals("POST", promptReq.method)
            assertEquals("/workspaces/api/agents/agent-1/prompt", promptReq.url.encodedPath)
            assertTrue(promptReq.headers["Content-Type"].orEmpty().startsWith("application/json"))
            val payload = Json.parseToJsonElement(promptReq.body!!.utf8()).jsonObject
            assertFalse(payload["compactFirst"]!!.jsonPrimitive.boolean)
            val text = payload["text"]!!.jsonPrimitive.content
            assertTrue(text.startsWith("Make the mute button larger\n\n"))
            assertTrue(text.contains("Native Android UI element screenshot: /workspace/.qits-images/0193a1b2.png"))
            assertTrue(text.contains("targetId: voice.live_bar"))
            assertTrue(text.contains("screen: agents"))
            assertTrue(text.contains("dimensions: 360x72dp (1080x216px, density 3.0)"))
            assertTrue(text.contains("theme: dark"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `formats prompt cleanly without note and supports light color scheme`() {
        val lightMeta = sampleMetadata.copy(
            targetId = "work.filter_chips",
            screen = "work",
            widthPx = 800,
            heightPx = 110,
            widthDp = 291,
            heightDp = 40,
            density = 2.75f,
            colorScheme = PitchColorScheme.LIGHT,
        )
        val formatted = formatPitchSubmissionPrompt(lightMeta, "/workspace/.qits-images/0194.png", "   ")
        assertTrue(formatted.startsWith("Native Android UI element screenshot: /workspace/.qits-images/0194.png"))
        assertTrue(formatted.contains("targetId: work.filter_chips"))
        assertTrue(formatted.contains("screen: work"))
        assertTrue(formatted.contains("dimensions: 291x40dp (800x110px, density 2.75)"))
        assertTrue(formatted.contains("theme: light"))
        assertTrue(formatted.endsWith("Please inspect this image."))
    }

    @Test
    fun `handles old-daemon 404, 413 limit, and prompt failure cleanly`(): Unit = runBlocking {
        val server = MockWebServer().apply {
            // Old daemon 404 without error code.
            enqueue(
                MockResponse.Builder()
                    .code(404)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"message":"No such endpoint"}""")
                    .build(),
            )
            // Upload succeeds, prompt refused with 409 AGENT_REMOVED.
            enqueue(
                MockResponse.Builder()
                    .code(201)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"path":"/workspace/.qits-images/0195.png"}""")
                    .build(),
            )
            enqueue(
                MockResponse.Builder()
                    .code(409)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"code":"AGENT_REMOVED","message":"Agent was removed"}""")
                    .build(),
            )
            start()
        }
        try {
            val client = AgentImageClient(OkHttpClient(), "${server.url("/")}".toHttpUrl())
            val capture = CapturedPitchImage(samplePng, sampleMetadata)

            // 1. Old-daemon 404 returns a descriptive refusal and never sends prompt.
            val oldDaemon = client.submit("agent-old", capture, "")
            assertInstanceOf(ApiResult.Refused::class.java, oldDaemon)
            val oldRefused = oldDaemon as ApiResult.Refused
            assertEquals(404, oldRefused.code)
            assertTrue(oldRefused.message.orEmpty().contains("does not support image uploads"))

            // 2. Prompt 409 surfaces server message.
            val promptFailed = client.submit("agent-gone", capture, "check padding")
            assertInstanceOf(ApiResult.Refused::class.java, promptFailed)
            assertEquals(409, (promptFailed as ApiResult.Refused).code)
            assertEquals("Agent was removed", promptFailed.message)

            // 3. Oversized image is rejected locally before any HTTP call.
            val oversized = ByteArray(AgentImageClient.MAX_IMAGE_BYTES + 1)
            val tooBig = client.uploadImage("agent-1", oversized)
            assertInstanceOf(ApiResult.Refused::class.java, tooBig)
            assertEquals(413, (tooBig as ApiResult.Refused).code)

            // 4. Empty image fails locally.
            val empty = client.uploadImage("agent-1", ByteArray(0))
            assertInstanceOf(ApiResult.Failed::class.java, empty)
        } finally {
            server.close()
        }
    }

    @Test
    fun `maps NotSignedInException to ApiResult SignedOut`(): Unit = runBlocking {
        val signedOutClient = OkHttpClient.Builder()
            .addInterceptor { throw NotSignedInException() }
            .build()
        val client = AgentImageClient(signedOutClient, "https://workspaces.qits.example.test/".toHttpUrl())

        val result = client.submit("agent-1", CapturedPitchImage(samplePng, sampleMetadata), "")
        assertEquals(ApiResult.SignedOut, result)
    }

    @Test
    fun `filters shareable running agents and applies target selection priority`() {
        val runningA = AgentSummary(
            agentId = "a-1",
            state = "ACTIVE",
            runState = "RUNNING",
            harness = "AGY",
            workspaceRowId = 1,
        )
        val runningB = AgentSummary(
            agentId = "a-2",
            state = "ACTIVE",
            runState = "RUNNING",
            harness = "CLAUDE",
            workspaceRowId = 2,
        )
        val stopped = AgentSummary(
            agentId = "a-3",
            state = "ACTIVE",
            runState = "STOPPED",
            harness = "AGY",
            workspaceRowId = 3,
        )
        val waitingSlot = AgentSummary(
            agentId = "a-4",
            state = "ACTIVE",
            runState = "RUNNING",
            harness = "AGY",
            workspaceRowId = null,
        )
        val all = listOf(stopped, waitingSlot, runningA, runningB)

        assertEquals(listOf("a-1", "a-2"), shareableAgents(all).map { it.agentId })

        // Voice Live wins over last selected and terminal.
        assertEquals(
            "a-2",
            preferredTargetAgentId(
                agents = all,
                activeVoiceAgentId = "a-2",
                lastSelectedAgentId = "a-1",
                activeTerminalAgentId = "a-1",
            ),
        )
        // Last selected wins over terminal when no voice agent.
        assertEquals(
            "a-2",
            preferredTargetAgentId(
                agents = all,
                activeVoiceAgentId = null,
                lastSelectedAgentId = "a-2",
                activeTerminalAgentId = "a-1",
            ),
        )
        // Falls back to active terminal, then first shareable agent.
        assertEquals(
            "a-2",
            preferredTargetAgentId(
                agents = all,
                activeVoiceAgentId = "a-3", // stopped -> ignored
                lastSelectedAgentId = "missing",
                activeTerminalAgentId = "a-2",
            ),
        )
        assertEquals("a-1", preferredTargetAgentId(agents = all))
        assertNull(preferredTargetAgentId(agents = listOf(stopped, waitingSlot)))
    }
}
