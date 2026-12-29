package eu.wohlben.qits.landing.web

import android.content.SharedPreferences
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.core.content.edit
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/** Persists whether a web-session wipe is pending across app kills (outside `noBackupFilesDir`). */
interface PendingClearStore {
    var pending: Boolean
}

/** Backed by `SharedPreferences("web_session")` so `noBackupFilesDir` stays untouched. */
class StoredPendingClear(private val preferences: SharedPreferences) : PendingClearStore {
    override var pending: Boolean
        get() = preferences.getBoolean(KEY_PENDING_CLEAR, false)
        set(value) {
            preferences.edit(commit = true) { putBoolean(KEY_PENDING_CLEAR, value) }
        }

    private companion object {
        const val KEY_PENDING_CLEAR = "pending_clear"
    }
}

/**
 * Tears down the WebView's browser session on every exit from signed-in state (qits-5870):
 * - Persists `pendingClear` before starting so a process kill mid-wipe retries on next launch.
 * - Best-effort `POST /idp/api/auth/logout` (3 s timeout, carrying `Cookie` and `Origin` for
 *   `BrowserOriginGate`) ONLY when the tunnel is up and cookies exist; failures or an offline
 *   tunnel are ignored immediately and never delay local deletion.
 * - Mandatory local wipe: destroys live WebViews on the main thread, then deletes all WebView
 *   browsing data (storage, caches, service workers) and cookies.
 * - Clears `pendingClear` only after the local wipe completes.
 */
class WebSession(
    private val logoutUrl: HttpUrl,
    private val http: OkHttpClient,
    private val isTunnelUp: () -> Boolean,
    private val pendingStore: PendingClearStore,
    private val scope: CoroutineScope,
    private val readCookies: (String) -> String? = ::defaultReadCookies,
    private val wipeLocal: suspend () -> Unit = ::defaultWipeLocal,
    private val runOnMain: suspend (() -> Unit) -> Unit = ::defaultRunOnMain,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit = {},
) {
    private val mutex = Mutex()
    private val requested = AtomicLong(0)
    private val completed = MutableStateFlow(0L)
    private val destroyHooks = CopyOnWriteArrayList<() -> Unit>()

    init {
        if (pendingStore.pending) {
            clear()
        }
    }

    /** Registers a hook that destroys an active WebView on the main thread before local data is wiped. */
    fun registerWebView(destroy: () -> Unit): () -> Unit {
        destroyHooks += destroy
        return { destroyHooks -= destroy }
    }

    /**
     * Marks a wipe pending and executes best-effort server logout + mandatory local wipe on [scope].
     * Safe to call repeatedly; concurrent calls are serialized and coalesced.
     */
    fun clear(): Job {
        pendingStore.pending = true
        requested.incrementAndGet()
        return scope.launch { drain() }
    }

    /** Suspends until any in-flight or pending wipe has finished. */
    suspend fun awaitClear() {
        if (pendingStore.pending && completed.value >= requested.get()) {
            requested.incrementAndGet()
            scope.launch { drain() }
        }
        val target = requested.get()
        if (completed.value >= target && !pendingStore.pending) return
        completed.first { it >= target }
    }

    private suspend fun drain() = mutex.withLock {
        while (completed.value < requested.get() || pendingStore.pending) {
            val target = requested.get()
            bestEffortServerLogout()
            destroyActiveWebViews()
            wipeLocal()
            if (requested.get() == target) {
                pendingStore.pending = false
            }
            completed.value = target
        }
    }

    private suspend fun bestEffortServerLogout() {
        if (!isTunnelUp()) return
        val cookies = try {
            readCookies(logoutUrl.toString())?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("web-session: reading cookies failed: ${e.javaClass.simpleName}")
            null
        } ?: return

        val origin = buildString {
            append(logoutUrl.scheme).append("://").append(logoutUrl.host)
            if (logoutUrl.port != HttpUrl.defaultPort(logoutUrl.scheme)) {
                append(':').append(logoutUrl.port)
            }
        }
        val client = http.newBuilder()
            .callTimeout(LOGOUT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url(logoutUrl)
            .post(ByteArray(0).toRequestBody(null))
            .header("Cookie", cookies)
            .header("Origin", origin)
            .build()
        try {
            withContext(ioDispatcher) {
                client.newCall(request).execute().use { response ->
                    log("web-session: server logout answered HTTP ${response.code}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("web-session: server logout skipped (${e.javaClass.simpleName})")
        }
    }

    private suspend fun destroyActiveWebViews() {
        val hooks = destroyHooks.toList()
        if (hooks.isEmpty()) return
        runOnMain {
            hooks.forEach { it() }
        }
    }

    private companion object {
        const val LOGOUT_TIMEOUT_SECONDS = 3L

        fun defaultReadCookies(url: String): String? = runCatching {
            CookieManager.getInstance().getCookie(url)
        }.getOrNull()

        suspend fun defaultRunOnMain(block: () -> Unit) = withContext(Dispatchers.Main) {
            block()
        }

        suspend fun defaultWipeLocal() = withContext(Dispatchers.Main) {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) {
                suspendCancellableCoroutine { cont ->
                    WebStorageCompat.deleteBrowsingData(WebStorage.getInstance()) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            } else {
                WebStorage.getInstance().deleteAllData()
            }
            val cookies = CookieManager.getInstance()
            suspendCancellableCoroutine { cont ->
                cookies.removeAllCookies {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
            cookies.flush()
        }
    }
}
