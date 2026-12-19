package eu.wohlben.qits.landing.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.security.MessageDigest

/** The app's name in the platform's apk store. */
const val APK_NAME = "qits-landing-kotlinapp"

/**
 * The apk store's answer at `latest.json`: the newest released APK, served anonymously by
 * qits-public. Fields the app does not read are ignored.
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
    data class Failed(val reason: String) : UpdateCheck
}

/** The downloaded file is not the APK latest.json described. */
class ApkVerificationException(message: String) : IOException(message)

/**
 * The public apk store. It is read directly, never through the tunnel: the update must reach a
 * phone that is not enrolled, or whose tunnel is broken.
 */
object ApkStore {
    fun latestJsonUrl(domain: String): HttpUrl =
        "https://public.qits.$domain/artifacts/public/apk/$APK_NAME/latest.json".toHttpUrl()

    /** The client for the store: no proxy of any kind, not even the system's. */
    fun directClient(base: OkHttpClient = OkHttpClient()): OkHttpClient =
        base.newBuilder().proxy(Proxy.NO_PROXY).build()
}

/** Reads latest.json and compares its versionCode with the installed one. */
class UpdateChecker(
    private val client: OkHttpClient,
    private val latestJson: HttpUrl,
    private val installedVersionCode: Int,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun check(): UpdateCheck = withContext(Dispatchers.IO) {
        val body = try {
            client.newCall(Request.Builder().url(latestJson).build()).execute().use { response ->
                if (!response.isSuccessful) return@withContext UpdateCheck.Failed("$latestJson answered HTTP ${response.code}")
                response.body.string()
            }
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
            release.versionCode > installedVersionCode -> UpdateCheck.Available(release)
            else -> UpdateCheck.UpToDate(release)
        }
    }
}

/** Downloads a release's APK and accepts it only when its size and sha256 are latest.json's. */
class ApkDownloader(private val client: OkHttpClient) {
    /**
     * Writes the APK to [target] and answers it. On any mismatch the file is deleted and an
     * [ApkVerificationException] thrown; [progress] gets the bytes read so far.
     */
    suspend fun download(release: ApkRelease, target: File, progress: (Long) -> Unit = {}): File =
        withContext(Dispatchers.IO) {
            target.parentFile?.mkdirs()
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            try {
                client.newCall(Request.Builder().url(release.url).build()).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("${release.url} answered HTTP ${response.code}")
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
