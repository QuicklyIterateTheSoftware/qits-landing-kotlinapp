package eu.wohlben.qits.landing.update

import eu.wohlben.qits.landing.auth.NotSignedInException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.security.MessageDigest

/** The app's name in the platform's apk store. */
const val APK_NAME = "qits-landing-kotlinapp"

/**
 * The apk store's answer at `latest.json`: the newest released APK, as qits-artifacts serves it on
 * the inside to a signed-in person. [url] names the newest APK's bytes (`<name>/latest`). Fields the
 * app does not read are ignored.
 */
@Serializable
data class ApkRelease(
    val name: String,
    val version: String,
    val versionCode: Int,
    val sha256: String,
    val sizeBytes: Long,
    val certificateSha256: String? = null,
    val url: String,
)

/** What [UpdateChecker.check] found. */
sealed interface UpdateCheck {
    data class Available(val release: ApkRelease) : UpdateCheck
    data class UpToDate(val release: ApkRelease) : UpdateCheck

    /** Nobody is signed in, or the store refused the session's bearer (401): no update without a sign-in. */
    data object NeedsSignIn : UpdateCheck
    data class Failed(val reason: String) : UpdateCheck
}

/** The downloaded file is not the APK latest.json described. */
class ApkVerificationException(message: String) : IOException(message)

/**
 * The apk store on the inside (qits-5197): qits-artifacts on the private host `registry.qits.<domain>`,
 * read through the tunnel with the signed-in person's bearer, latest.json and the APK alike. A phone
 * that is not signed in gets no update here; one whose sign-in is broken gets the newest app from a
 * new invitation's link (README, "Self-update").
 */
object ApkStore {
    fun latestJsonUrl(domain: String): HttpUrl =
        "https://registry.qits.$domain/artifacts/apk/$APK_NAME/latest.json".toHttpUrl()

    /**
     * A client that uses no proxy of any kind, not even the system's: for the join. It follows no
     * redirect, which would send the token on to another address.
     */
    fun directClient(base: OkHttpClient = OkHttpClient()): OkHttpClient =
        base.newBuilder().proxy(Proxy.NO_PROXY).followRedirects(false).build()
}

/** A 401 of the store: the bearer was refused even after a renewal, so the person must sign in again. */
private fun Response.refusedSignIn(): Boolean = code == 401

/**
 * Reads latest.json and compares its versionCode with the installed one. [client] carries the
 * session's bearer ([eu.wohlben.qits.landing.auth.BearerInterceptor]); it fails with
 * [NotSignedInException] before it leaves the phone when nobody is signed in.
 */
class UpdateChecker(
    private val client: OkHttpClient,
    private val latestJson: HttpUrl,
    private val installedVersionCode: Int,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun check(): UpdateCheck = withContext(Dispatchers.IO) {
        val body = try {
            client.newCall(Request.Builder().url(latestJson).build()).execute().use { response ->
                if (response.refusedSignIn()) return@withContext UpdateCheck.NeedsSignIn
                if (!response.isSuccessful) return@withContext UpdateCheck.Failed("$latestJson answered HTTP ${response.code}")
                response.body.string()
            }
        } catch (e: NotSignedInException) {
            return@withContext UpdateCheck.NeedsSignIn
        } catch (e: IOException) {
            return@withContext UpdateCheck.Failed("$latestJson: ${e.message ?: e.javaClass.simpleName}")
        }
        val release = try {
            json.decodeFromString<ApkRelease>(body)
        } catch (e: SerializationException) {
            return@withContext UpdateCheck.Failed("$latestJson is not an apk release: ${e.message}")
        } catch (e: IllegalArgumentException) {
            return@withContext UpdateCheck.Failed("$latestJson is not an apk release: ${e.message}")
        }
        when {
            release.name != APK_NAME -> UpdateCheck.Failed("$latestJson names ${release.name}, not $APK_NAME")
            // The download carries the bearer: only to the store that answered.
            !sameOrigin(release.url) -> UpdateCheck.Failed("$latestJson names an APK on another host: ${release.url}")
            release.versionCode > installedVersionCode -> UpdateCheck.Available(release)
            else -> UpdateCheck.UpToDate(release)
        }
    }

    private fun sameOrigin(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.scheme == latestJson.scheme && parsed.host == latestJson.host && parsed.port == latestJson.port
    }
}

/**
 * Downloads a release's APK and accepts it only when its size and sha256 are latest.json's. [client]
 * carries the session's bearer, as [UpdateChecker]'s does: the store serves the APK to a signed-in
 * person only.
 */
class ApkDownloader(private val client: OkHttpClient) {
    /**
     * Writes the APK to [target] and answers it. On any mismatch the file is deleted and an
     * [ApkVerificationException] thrown; [progress] gets the bytes read so far. Without a sign-in,
     * or when the store refuses the bearer (401), it throws [NotSignedInException]. `url` names the
     * newest version, which may have moved since latest.json was read: an ETag that is not
     * latest.json's sha256 stops the download before its bytes, and the sha256 is checked in any case.
     */
    suspend fun download(release: ApkRelease, target: File, progress: (Long) -> Unit = {}): File =
        withContext(Dispatchers.IO) {
            target.parentFile?.mkdirs()
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            try {
                client.newCall(Request.Builder().url(release.url).build()).execute().use { response ->
                    if (response.refusedSignIn()) throw NotSignedInException()
                    if (!response.isSuccessful) throw IOException("${release.url} answered HTTP ${response.code}")
                    val etag = response.header("ETag")?.removePrefix("W/")?.trim('"')
                    if (etag != null && !etag.equals(release.sha256, ignoreCase = true)) {
                        throw ApkVerificationException(
                            "the store now serves another version (sha256 $etag, latest.json says ${release.sha256}): check again",
                        )
                    }
                    response.body.byteStream().use { input ->
                        target.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                digest.update(buffer, 0, read)
                                output.write(buffer, 0, read)
                                size += read
                                progress(size)
                            }
                        }
                    }
                }
                if (size != release.sizeBytes) {
                    throw ApkVerificationException("the download is $size bytes, latest.json says ${release.sizeBytes}")
                }
                val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                if (!sha256.equals(release.sha256, ignoreCase = true)) {
                    throw ApkVerificationException("the download's sha256 is $sha256, latest.json says ${release.sha256}")
                }
                target
            } catch (e: Exception) {
                target.delete()
                throw e
            }
        }
}
