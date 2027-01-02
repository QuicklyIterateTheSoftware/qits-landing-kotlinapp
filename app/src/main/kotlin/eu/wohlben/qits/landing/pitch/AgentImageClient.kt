package eu.wohlben.qits.landing.pitch

import eu.wohlben.qits.landing.agents.AgentSummary
import eu.wohlben.qits.landing.api.ApiResult
import eu.wohlben.qits.landing.auth.NotSignedInException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** Receipt returned once both image upload and prompt delivery succeed. */
data class PitchSubmissionReceipt(
    val agentId: String,
    val imagePath: String,
    val delivered: Boolean,
    val launched: Boolean,
    val resumed: Boolean,
    val detail: String,
)

/** Submits a captured native UI image and note to an active agent. */
fun interface AgentImageSubmitter {
    suspend fun submit(
        agentId: String,
        image: CapturedPitchImage,
        note: String,
    ): ApiResult<PitchSubmissionReceipt>
}

/**
 * Uploads cropped PNG captures to `qits-workspaces` via `POST /workspaces/agent/{agentId}/images`
 * and delivers structured target metadata + user note via `POST /workspaces/api/agents/{id}/prompt`
 * (matching `qits-landing-app`'s `QITS_ELEMENT_SHARE` workflow and `qits-workspaces-goservice`'s
 * OpenAPI contract).
 */
class AgentImageClient(
    private val client: OkHttpClient,
    private val base: HttpUrl,
) : AgentImageSubmitter {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    /**
     * Uploads raw PNG bytes to `POST /workspaces/agent/{agentId}/images` and returns the container
     * path (`AgentImage.path`) where the workspace daemon stored the file.
     */
    suspend fun uploadImage(agentId: String, pngBytes: ByteArray): ApiResult<String> {
        val trimmedId = agentId.trim()
        if (trimmedId.isEmpty()) return ApiResult.Failed("No target agent selected.")
        if (pngBytes.isEmpty()) return ApiResult.Failed("Captured image is empty.")
        if (pngBytes.size > MAX_IMAGE_BYTES) {
            return ApiResult.Refused(413, "Image is larger than 20 MB.")
        }
        val url = base.newBuilder()
            .addPathSegments("workspaces/agent")
            .addPathSegment(trimmedId)
            .addPathSegment("images")
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .post(pngBytes.toRequestBody(PNG))
                    .build()
                client.newCall(request).execute().use { response ->
                    val text = response.body.string()
                    if (!response.isSuccessful) {
                        return@withContext ApiResult.Refused(
                            response.code,
                            imageUploadRefusalMessage(response.code, text),
                        )
                    }
                    val parsed = try {
                        json.decodeFromString(AgentImageResponse.serializer(), text)
                    } catch (_: IllegalArgumentException) {
                        return@withContext ApiResult.Failed("The workspaces service returned an unexpected image response.")
                    }
                    val path = parsed.path.trim()
                    if (path.isEmpty()) {
                        ApiResult.Failed("The workspaces service returned no image path.")
                    } else {
                        ApiResult.Ok(path)
                    }
                }
            } catch (_: NotSignedInException) {
                ApiResult.SignedOut
            } catch (e: IOException) {
                ApiResult.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /**
     * Sends [text] to `POST /workspaces/api/agents/{agentId}/prompt` (`promptAgent`,
     * `compactFirst: false`).
     */
    suspend fun promptAgent(agentId: String, text: String): ApiResult<PromptDelivery> {
        val trimmedId = agentId.trim()
        if (trimmedId.isEmpty()) return ApiResult.Failed("No target agent selected.")
        if (text.isBlank()) return ApiResult.Failed("Prompt text is blank.")

        val url = base.newBuilder()
            .addPathSegments("workspaces/api/agents")
            .addPathSegment(trimmedId)
            .addPathSegment("prompt")
            .build()
        val payload = buildJsonObject {
            put("text", text)
            put("compactFirst", false)
        }

        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .post(payload.toString().toRequestBody(JSON))
                    .build()
                client.newCall(request).execute().use { response ->
                    val bodyText = response.body.string()
                    if (!response.isSuccessful) {
                        return@withContext ApiResult.Refused(response.code, parseErrorMessage(bodyText))
                    }
                    val delivery = try {
                        json.decodeFromString(PromptDelivery.serializer(), bodyText)
                    } catch (_: IllegalArgumentException) {
                        return@withContext ApiResult.Failed("The workspaces service returned an unexpected prompt response.")
                    }
                    ApiResult.Ok(delivery)
                }
            } catch (_: NotSignedInException) {
                ApiResult.SignedOut
            } catch (e: IOException) {
                ApiResult.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    override suspend fun submit(
        agentId: String,
        image: CapturedPitchImage,
        note: String,
    ): ApiResult<PitchSubmissionReceipt> {
        val uploadedPath = when (val upload = uploadImage(agentId, image.pngBytes)) {
            is ApiResult.Ok -> upload.value
            is ApiResult.Refused -> return upload
            is ApiResult.Failed -> return upload
            ApiResult.SignedOut -> return ApiResult.SignedOut
        }
        val prompt = formatPitchSubmissionPrompt(
            metadata = image.metadata,
            imagePath = uploadedPath,
            note = note,
        )
        return when (val delivery = promptAgent(agentId, prompt)) {
            is ApiResult.Ok -> ApiResult.Ok(
                PitchSubmissionReceipt(
                    agentId = delivery.value.agentId ?: agentId,
                    imagePath = uploadedPath,
                    delivered = delivery.value.delivered,
                    launched = delivery.value.launched,
                    resumed = delivery.value.resumed,
                    detail = delivery.value.detail,
                ),
            )
            is ApiResult.Refused -> delivery
            is ApiResult.Failed -> delivery
            ApiResult.SignedOut -> ApiResult.SignedOut
        }
    }

    private fun imageUploadRefusalMessage(code: Int, body: String): String? {
        val parsed = parseErrorObject(body)
        val message = parsed?.get("message")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val errorCode = parsed?.get("code")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        return when {
            code == 404 && errorCode == null && message == "No such endpoint" ->
                "This agent's workspace daemon does not support image uploads yet."
            code == 413 -> message ?: "Image is larger than 20 MB."
            code == 409 -> message ?: "This agent is waiting for a workspace slot."
            code == 403 -> message ?: "You are not permitted to send images to this agent."
            code == 502 || code == 503 -> message ?: "The agent's workspace container cannot be reached."
            else -> message
        }
    }

    private fun parseErrorMessage(body: String): String? =
        parseErrorObject(body)?.get("message")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun parseErrorObject(body: String): JsonObject? = try {
        json.parseToJsonElement(body) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }

    @Serializable
    private data class AgentImageResponse(val path: String = "")

    @Serializable
    data class PromptDelivery(
        val agentId: String? = null,
        val delivered: Boolean = false,
        val launched: Boolean = false,
        val resumed: Boolean = false,
        val detail: String = "",
    )

    companion object {
        /** `qits-workspaces` OpenAPI limit for `POST /workspaces/agent/{agentId}/images`. */
        const val MAX_IMAGE_BYTES = 20 * 1024 * 1024

        private val PNG = "image/png".toMediaType()
        private val JSON = "application/json".toMediaType()
    }
}

/**
 * Formats the prompt delivered to the chosen agent, carrying the container PNG path and structured
 * native capture metadata (`targetId`, `screen`, `widthDp`/`heightDp`, `density`, `theme`),
 * prepending [note] when provided.
 */
fun formatPitchSubmissionPrompt(
    metadata: PitchCaptureMetadata,
    imagePath: String,
    note: String,
): String {
    val screenValue = metadata.screen.trim().ifEmpty { "native" }
    val base = buildString {
        append("Native Android UI element screenshot: ")
        append(imagePath.trim())
        append('\n')
        append("targetId: ")
        append(metadata.targetId)
        append('\n')
        append("screen: ")
        append(screenValue)
        append('\n')
        append("dimensions: ")
        append(metadata.widthDp)
        append('x')
        append(metadata.heightDp)
        append("dp (")
        append(metadata.widthPx)
        append('x')
        append(metadata.heightPx)
        append("px, density ")
        append(formatDensity(metadata.density))
        append(")\n")
        append("theme: ")
        append(metadata.colorScheme.wireValue)
        append('\n')
        append("Please inspect this image.")
    }
    val trimmedNote = note.trim()
    return if (trimmedNote.isNotEmpty()) "$trimmedNote\n\n$base" else base
}

/** Active agents running in a workspace container that can receive uploaded images. */
fun shareableAgents(agents: List<AgentSummary>): List<AgentSummary> =
    agents.filter { agent ->
        agent.agentId.isNotBlank() &&
            agent.state == "ACTIVE" &&
            agent.runState == "RUNNING" &&
            agent.workspaceRowId != null
    }

/**
 * Selects the initial target agent in priority order:
 * 1. Currently active Voice Live agent
 * 2. Last agent chosen in this session
 * 3. Currently open native terminal agent
 * 4. First running shareable agent
 */
fun preferredTargetAgentId(
    agents: List<AgentSummary>,
    activeVoiceAgentId: String? = null,
    lastSelectedAgentId: String? = null,
    activeTerminalAgentId: String? = null,
): String? {
    val shareable = shareableAgents(agents)
    if (shareable.isEmpty()) return null
    val ids = shareable.mapTo(HashSet(shareable.size)) { it.agentId }
    val candidates = listOf(activeVoiceAgentId, lastSelectedAgentId, activeTerminalAgentId)
    for (candidate in candidates) {
        val trimmed = candidate?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        if (trimmed in ids) return trimmed
    }
    return shareable.first().agentId
}
