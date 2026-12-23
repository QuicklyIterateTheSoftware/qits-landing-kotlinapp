package eu.wohlben.qits.landing.api

import eu.wohlben.qits.landing.auth.NotSignedInException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** What a call to one of the estate's services came to. */
sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>

    /** Nobody is signed in any more: the home pane shows sign-in, nothing else is to be said. */
    data object SignedOut : ApiResult<Nothing>

    /** The service answered [code] and, if it said why, its [message]. */
    data class Refused(val code: Int, val message: String?) : ApiResult<Nothing>

    /** No answer (no tunnel, no network), or one the app cannot read. */
    data class Failed(val reason: String) : ApiResult<Nothing>
}

/** [ApiResult.Ok]'s value through [transform]; every other result as it is. */
inline fun <T, R> ApiResult<T>.map(transform: (T) -> R): ApiResult<R> = when (this) {
    is ApiResult.Ok -> ApiResult.Ok(transform(value))
    is ApiResult.Refused -> this
    is ApiResult.Failed -> this
    ApiResult.SignedOut -> ApiResult.SignedOut
}

/**
 * The JSON API of one service at [base] (`https://<app>.qits.<domain>/`). Every service is private,
 * so [client] is the proxied one with the signed-in person's bearer (`QitsApp.authenticated`).
 */
class EstateApi(private val client: OkHttpClient, private val base: HttpUrl) {
    private val json = Json {
        ignoreUnknownKeys = true
        // A null where a model has a default (an older or newer service) is the default.
        coerceInputValues = true
    }

    /** [path] is the fixed part; each of [segments] is encoded as one path segment. */
    fun url(path: String, vararg segments: String, query: Map<String, String> = emptyMap()): HttpUrl =
        base.newBuilder().addPathSegments(path).apply {
            segments.forEach(::addPathSegment)
            query.forEach { (name, value) -> addQueryParameter(name, value) }
        }.build()

    suspend fun <T> get(url: HttpUrl, answer: DeserializationStrategy<T>): ApiResult<T> =
        call(Request.Builder().url(url), answer)

    suspend fun <T> post(url: HttpUrl, body: JsonObject, answer: DeserializationStrategy<T>): ApiResult<T> =
        call(Request.Builder().url(url).post(body.toString().toRequestBody(JSON)), answer)

    private suspend fun <T> call(request: Request.Builder, answer: DeserializationStrategy<T>): ApiResult<T> =
        withContext(Dispatchers.IO) {
            try {
                client.newCall(request.header("Accept", "application/json").build()).execute().use { response ->
                    val text = response.body.string()
                    if (response.isSuccessful) read(text, answer) else ApiResult.Refused(response.code, messageOf(text))
                }
            } catch (e: NotSignedInException) {
                ApiResult.SignedOut
            } catch (e: IOException) {
                ApiResult.Failed(e.message ?: e.javaClass.simpleName)
            }
        }

    private fun <T> read(text: String, answer: DeserializationStrategy<T>): ApiResult<T> = try {
        ApiResult.Ok(json.decodeFromString(answer, text))
    } catch (e: IllegalArgumentException) {
        ApiResult.Failed("the answer is not what the app expects")
    }

    private fun messageOf(text: String): String? = try {
        (json.parseToJsonElement(text) as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    } catch (e: IllegalArgumentException) {
        null
    }

    private companion object {
        val JSON = "application/json".toMediaType()
    }
}
