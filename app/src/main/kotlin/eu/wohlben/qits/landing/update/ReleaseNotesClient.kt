package eu.wohlben.qits.landing.update

import eu.wohlben.qits.landing.auth.NotSignedInException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Numeric dot-segment CalVer parser and comparator. Platform CalVer versions omit leading zeros on
 * segments (e.g. `2026.919.80759` < `2026.1102.235059`, `2027.101.905` < `2027.101.1532`), so
 * lexicographical string ordering is wrong.
 */
data class CalVer(val segments: List<Long>) : Comparable<CalVer> {
    override fun compareTo(other: CalVer): Int {
        val count = minOf(segments.size, other.segments.size)
        for (i in 0 until count) {
            val cmp = segments[i].compareTo(other.segments[i])
            if (cmp != 0) return cmp
        }
        return segments.size.compareTo(other.segments.size)
    }

    companion object {
        fun parse(raw: String): CalVer? {
            if (raw.isEmpty()) return null
            val parts = raw.split('.')
            if (parts.size < 2) return null
            val numbers = ArrayList<Long>(parts.size)
            for (part in parts) {
                if (part.isEmpty() || !part.all(Char::isDigit)) return null
                val value = part.toLongOrNull() ?: return null
                numbers.add(value)
            }
            return CalVer(numbers)
        }
    }
}

/** One published release's cleaned release notes markdown. */
data class VersionReleaseNotes(
    val version: String,
    val publishedAt: String?,
    val markdown: String,
    val releaseRequestQualifiedId: String? = null,
)

/** Summary of one published release version listed by qits-artifacts. */
data class ReleaseVersionSummary(
    val version: String,
    val publishedAt: String?,
    val releaseRequestQualifiedId: String? = null,
)

/** Outcome of loading multi-version delta release notes from qits-artifacts. */
sealed interface ReleaseNotesResult {
    data class Loaded(val entries: List<VersionReleaseNotes>) : ReleaseNotesResult
    data object Empty : ReleaseNotesResult
    data object NeedsSignIn : ReleaseNotesResult
    data class Failed(val reason: String) : ReleaseNotesResult
}

/** Outcome of listing all published changelog versions from qits-artifacts. */
sealed interface ReleaseVersionsResult {
    data class Loaded(val versions: List<ReleaseVersionSummary>) : ReleaseVersionsResult
    data object Empty : ReleaseVersionsResult
    data object NeedsSignIn : ReleaseVersionsResult
    data class Failed(val reason: String) : ReleaseVersionsResult
}

/** Outcome of loading a single version's changelog from qits-artifacts. */
sealed interface SingleVersionNotesResult {
    data class Loaded(val entry: VersionReleaseNotes) : SingleVersionNotesResult
    data object Empty : SingleVersionNotesResult
    data object NeedsSignIn : SingleVersionNotesResult
    data class Failed(val reason: String) : SingleVersionNotesResult
}

/** Loading state of the all-releases version index. */
sealed interface OlderVersionsState {
    data object Loading : OlderVersionsState
    data object Empty : OlderVersionsState
    data object NeedsSignIn : OlderVersionsState
    data class Failed(val reason: String) : OlderVersionsState
    data class Loaded(val versions: List<ReleaseVersionSummary>) : OlderVersionsState
}

/** Loading state of one version's changelog inside the Older releases list. */
sealed interface VersionNotesState {
    data object Idle : VersionNotesState
    data object Loading : VersionNotesState
    data class Loaded(val entry: VersionReleaseNotes) : VersionNotesState
    data object Empty : VersionNotesState
    data object NeedsSignIn : VersionNotesState
    data class Failed(val reason: String) : VersionNotesState
}

/** Immutable snapshot observed by the UI for the Older releases view. */
data class OlderReleasesUiState(
    val versions: OlderVersionsState = OlderVersionsState.Loading,
    val notesByVersion: Map<String, VersionNotesState> = emptyMap(),
)

/**
 * Deduplicates [versions] by version string and orders numeric [CalVer] entries newest-first,
 * placing any non-CalVer versions after CalVer entries in their original order.
 */
internal fun sortVersionsNewestFirst(
    versions: List<ReleaseVersionSummary>,
): List<ReleaseVersionSummary> {
    val unique = versions.distinctBy { it.version }
    val (calVer, other) = unique.partition { CalVer.parse(it.version) != null }
    val sortedCalVer = calVer.sortedByDescending { CalVer.parse(it.version)!! }
    return sortedCalVer + other
}

@Serializable
internal data class DocsVersionList(
    val versions: List<DocsVersionSummary> = emptyList(),
)

@Serializable
internal data class DocsVersionSummary(
    val version: String,
    val publishedAt: String? = null,
    val metadata: Map<String, String?>? = null,
) {
    val releaseRequestQualifiedId: String?
        get() = metadata?.get(ReleaseNotesClient.RELEASE_REQUEST_QUALIFIED_ID_KEY)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
}

/**
 * Selects published versions in `(previousVersion, newVersion]` ordered newest-first by numeric
 * [CalVer], capped at [maxVersions]. Falls back to [newVersion] alone when [previousVersion] is
 * null, non-CalVer, or `>= newVersion` (or when [newVersion] itself is non-CalVer).
 */
internal fun selectDeltaVersions(
    listed: List<String>,
    previousVersion: String?,
    newVersion: String,
    maxVersions: Int = ReleaseNotesClient.MAX_VERSIONS,
): List<String> {
    val from = previousVersion?.let(CalVer::parse)
    val to = CalVer.parse(newVersion)
    if (from != null && to != null && from < to) {
        return listed
            .mapNotNull { raw -> CalVer.parse(raw)?.let { parsed -> raw to parsed } }
            .filter { (_, parsed) -> parsed > from && parsed <= to }
            .sortedByDescending { (_, parsed) -> parsed }
            .distinctBy { (raw, _) -> raw }
            .take(maxVersions)
            .map { (raw, _) -> raw }
    }
    return if (newVersion in listed) listOf(newVersion) else emptyList()
}

/**
 * Strips the trailing `associated tickets: ...` machine footer that qits-release-service appends to
 * generated `CHANGELOG.md` files.
 */
internal fun stripMachineFooter(markdown: String): String {
    val lines = markdown.replace("\r\n", "\n").lines().toMutableList()
    while (lines.isNotEmpty() && lines.last().isBlank()) {
        lines.removeAt(lines.lastIndex)
    }
    if (lines.isNotEmpty() && lines.last().trimStart().startsWith("associated tickets:")) {
        lines.removeAt(lines.lastIndex)
        while (lines.isNotEmpty() && lines.last().isBlank()) {
            lines.removeAt(lines.lastIndex)
        }
    }
    return lines.joinToString("\n")
}

/**
 * Reads multi-version delta release notes from qits-artifacts (`@changelog/<repo>`). Uses the
 * authenticated client through the tunnel to `https://registry.qits.<domain>`.
 */
class ReleaseNotesClient(
    private val client: OkHttpClient,
    private val base: HttpUrl,
    private val repo: String = APK_NAME,
    private val maxVersions: Int = MAX_VERSIONS,
    private val maxMarkdownBytes: Int = MAX_MARKDOWN_BYTES,
) {
    private val json = Json { ignoreUnknownKeys = true }

    internal sealed interface ListOutcome {
        data class Ok(val versions: List<DocsVersionSummary>) : ListOutcome
        data object Empty : ListOutcome
        data object NeedsSignIn : ListOutcome
        data class Failed(val reason: String) : ListOutcome
    }

    internal sealed interface FileOutcome {
        data class Ok(val markdown: String) : FileOutcome
        data object NotFound : FileOutcome
        data object NeedsSignIn : FileOutcome
        data class Failed(val reason: String) : FileOutcome
    }

    suspend fun fetch(previousVersion: String?, newVersion: String): ReleaseNotesResult {
        val listed = when (val result = listVersions()) {
            is ListOutcome.Ok -> result.versions
            ListOutcome.Empty -> return ReleaseNotesResult.Empty
            ListOutcome.NeedsSignIn -> return ReleaseNotesResult.NeedsSignIn
            is ListOutcome.Failed -> return ReleaseNotesResult.Failed(result.reason)
        }

        val selected = selectDeltaVersions(
            listed = listed.map { it.version },
            previousVersion = previousVersion,
            newVersion = newVersion,
            maxVersions = maxVersions,
        )
        if (selected.isEmpty()) return ReleaseNotesResult.Empty

        val summaryByVersion = listed.associateBy { it.version }
        val entries = ArrayList<VersionReleaseNotes>(selected.size)
        for (version in selected) {
            currentCoroutineContext().ensureActive()
            val summary = summaryByVersion[version]
            when (val file = fetchVersion(version)) {
                is FileOutcome.Ok -> entries.add(
                    VersionReleaseNotes(
                        version = version,
                        publishedAt = summary?.publishedAt,
                        markdown = stripMachineFooter(file.markdown),
                        releaseRequestQualifiedId = summary?.releaseRequestQualifiedId,
                    ),
                )
                FileOutcome.NotFound -> continue
                FileOutcome.NeedsSignIn -> return ReleaseNotesResult.NeedsSignIn
                is FileOutcome.Failed -> return ReleaseNotesResult.Failed(file.reason)
            }
        }
        return if (entries.isEmpty()) ReleaseNotesResult.Empty else ReleaseNotesResult.Loaded(entries)
    }

    /** Lists all published changelog versions ordered newest-first by numeric [CalVer]. */
    suspend fun listAllVersions(): ReleaseVersionsResult = when (val result = listVersions()) {
        is ListOutcome.Ok -> {
            val sorted = sortVersionsNewestFirst(
                result.versions.map {
                    ReleaseVersionSummary(
                        version = it.version,
                        publishedAt = it.publishedAt,
                        releaseRequestQualifiedId = it.releaseRequestQualifiedId,
                    )
                },
            )
            if (sorted.isEmpty()) ReleaseVersionsResult.Empty else ReleaseVersionsResult.Loaded(sorted)
        }
        ListOutcome.Empty -> ReleaseVersionsResult.Empty
        ListOutcome.NeedsSignIn -> ReleaseVersionsResult.NeedsSignIn
        is ListOutcome.Failed -> ReleaseVersionsResult.Failed(result.reason)
    }

    /** Fetches and cleans a single version's changelog markdown. */
    suspend fun fetchSingleVersion(
        version: String,
        publishedAt: String? = null,
        releaseRequestQualifiedId: String? = null,
    ): SingleVersionNotesResult = when (val file = fetchVersion(version)) {
        is FileOutcome.Ok -> SingleVersionNotesResult.Loaded(
            VersionReleaseNotes(
                version = version,
                publishedAt = publishedAt,
                markdown = stripMachineFooter(file.markdown),
                releaseRequestQualifiedId = releaseRequestQualifiedId,
            ),
        )
        FileOutcome.NotFound -> SingleVersionNotesResult.Empty
        FileOutcome.NeedsSignIn -> SingleVersionNotesResult.NeedsSignIn
        is FileOutcome.Failed -> SingleVersionNotesResult.Failed(file.reason)
    }

    internal suspend fun listVersions(): ListOutcome {
        val url = versionsUrl(base, repo)
        val body = try {
            client.executeCancellable(Request.Builder().url(url).build()) { response ->
                when (response.code) {
                    401 -> return@executeCancellable ListOutcome.NeedsSignIn
                    404 -> return@executeCancellable ListOutcome.Empty
                }
                if (!response.isSuccessful) {
                    return@executeCancellable ListOutcome.Failed("$url answered HTTP ${response.code}")
                }
                response.readLimitedUtf8(MAX_LIST_BYTES)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotSignedInException) {
            return ListOutcome.NeedsSignIn
        } catch (e: IOException) {
            return ListOutcome.Failed("$url: ${e.message ?: e.javaClass.simpleName}")
        }
        if (body is ListOutcome) return body

        val parsed = try {
            json.decodeFromString<DocsVersionList>(body as String)
        } catch (e: SerializationException) {
            return ListOutcome.Failed("$url is not a changelog version list: ${e.message}")
        } catch (e: IllegalArgumentException) {
            return ListOutcome.Failed("$url is not a changelog version list: ${e.message}")
        }
        return if (parsed.versions.isEmpty()) ListOutcome.Empty else ListOutcome.Ok(parsed.versions)
    }

    internal suspend fun fetchVersion(version: String): FileOutcome {
        val url = changelogUrl(base, version, repo)
        return try {
            client.executeCancellable(Request.Builder().url(url).build()) { response ->
                when (response.code) {
                    401 -> return@executeCancellable FileOutcome.NeedsSignIn
                    404 -> return@executeCancellable FileOutcome.NotFound
                }
                if (!response.isSuccessful) {
                    return@executeCancellable FileOutcome.Failed("$url answered HTTP ${response.code}")
                }
                FileOutcome.Ok(response.readLimitedUtf8(maxMarkdownBytes))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotSignedInException) {
            FileOutcome.NeedsSignIn
        } catch (e: IOException) {
            FileOutcome.Failed("$url: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    companion object {
        const val MAX_VERSIONS = 50
        const val MAX_MARKDOWN_BYTES = 256 * 1024
        const val RELEASE_REQUEST_QUALIFIED_ID_KEY = "release.request.qualified-id"
        private const val MAX_LIST_BYTES = 2 * 1024 * 1024

        fun baseUrl(domain: String): HttpUrl = "https://registry.qits.$domain/".toHttpUrl()

        fun versionsUrl(domain: String, repo: String = APK_NAME): HttpUrl =
            versionsUrl(baseUrl(domain), repo)

        fun versionsUrl(base: HttpUrl, repo: String = APK_NAME): HttpUrl =
            base.newBuilder()
                .addPathSegments("artifacts/docs/docs/@changelog")
                .addPathSegment(repo)
                .build()

        fun changelogUrl(domain: String, version: String, repo: String = APK_NAME): HttpUrl =
            changelogUrl(baseUrl(domain), version, repo)

        fun changelogUrl(base: HttpUrl, version: String, repo: String = APK_NAME): HttpUrl =
            base.newBuilder()
                .addPathSegments("artifacts/docs/docs/@changelog")
                .addPathSegment(repo)
                .addPathSegment("-")
                .addPathSegment(version)
                .addPathSegment("CHANGELOG.md")
                .build()
    }
}

private suspend fun <T> OkHttpClient.executeCancellable(
    request: Request,
    handle: (Response) -> T,
): T = withContext(Dispatchers.IO) {
    val call = newCall(request)
    val job = coroutineContext[Job]
    val registration = job?.invokeOnCompletion { if (it is CancellationException) call.cancel() }
    try {
        call.execute().use(handle)
    } catch (e: IOException) {
        if (job?.isCancelled == true) throw CancellationException("Release notes request cancelled", e)
        throw e
    } finally {
        registration?.dispose()
    }
}

private fun Response.readLimitedUtf8(maxBytes: Int): String {
    val stream = body.byteStream()
    val buffer = ByteArray(8 * 1024)
    val out = ByteArrayOutputStream()
    var total = 0
    var truncated = false
    while (true) {
        val remaining = maxBytes - total
        val toRead = minOf(buffer.size, remaining + 1)
        val n = stream.read(buffer, 0, toRead)
        if (n <= 0) break
        if (total + n > maxBytes) {
            out.write(buffer, 0, maxBytes - total)
            truncated = true
            break
        }
        out.write(buffer, 0, n)
        total += n
    }
    val text = out.toByteArray().toString(Charsets.UTF_8)
    return if (truncated) "$text\n…" else text
}

/**
 * Pure coroutine-driven lazy pagination controller for the Older releases view.
 *
 * Pre-seeds its cache from [initialEntries] (already fetched in Delta mode), lists all published
 * versions newest-first, and fetches changelogs on demand only for the visible range plus
 * [prefetchAhead] approaching items with deduplication and bounded concurrency ([maxConcurrency]).
 * Never auto-retries [VersionNotesState.Failed] items on scroll; callers trigger explicit retries
 * via [retryVersions] and [retryVersion].
 */
class OlderReleasesController(
    private val scope: CoroutineScope,
    private val listVersions: suspend () -> ReleaseVersionsResult,
    private val loadVersion: suspend (version: String, publishedAt: String?) -> SingleVersionNotesResult,
    initialEntries: List<VersionReleaseNotes> = emptyList(),
    private val prefetchAhead: Int = PREFETCH_AHEAD,
    maxConcurrency: Int = MAX_CONCURRENCY,
) {
    private val lock = Any()
    private val semaphore = Semaphore(maxConcurrency)
    private val inFlightVersions = mutableSetOf<String>()
    private var versionsJob: Job? = null

    private val _state = MutableStateFlow(
        OlderReleasesUiState(
            versions = OlderVersionsState.Loading,
            notesByVersion = initialEntries.associate { it.version to VersionNotesState.Loaded(it) },
        ),
    )
    val state: StateFlow<OlderReleasesUiState> = _state.asStateFlow()

    /** Starts loading the published version list once. */
    fun start() {
        synchronized(lock) {
            if (versionsJob != null || _state.value.versions !is OlderVersionsState.Loading) return
            launchVersionsLoadLocked()
        }
    }

    /** Retries loading the published version list after a failure. */
    fun retryVersions() {
        synchronized(lock) {
            if (versionsJob?.isActive == true) return
            _state.update { it.copy(versions = OlderVersionsState.Loading) }
            launchVersionsLoadLocked()
        }
    }

    /**
     * Triggers lazy changelog fetches for [VersionNotesState.Idle] items in
     * `firstVisibleIndex..(lastVisibleIndex + prefetchAhead)`.
     */
    fun onVisibleRangeChanged(firstVisibleIndex: Int, lastVisibleIndex: Int) {
        synchronized(lock) {
            val loaded = _state.value.versions as? OlderVersionsState.Loaded ?: return
            if (loaded.versions.isEmpty() || lastVisibleIndex < firstVisibleIndex) return
            val start = firstVisibleIndex.coerceAtLeast(0)
            val end = (lastVisibleIndex + prefetchAhead).coerceAtMost(loaded.versions.lastIndex)
            if (start > end) return
            for (index in start..end) {
                val summary = loaded.versions[index]
                val current = _state.value.notesByVersion[summary.version] ?: VersionNotesState.Idle
                if (current == VersionNotesState.Idle) {
                    scheduleFetchLocked(summary)
                }
            }
        }
    }

    /** Explicitly retries a single version after a failure (or if still idle / needs sign-in). */
    fun retryVersion(version: String) {
        synchronized(lock) {
            val loaded = _state.value.versions as? OlderVersionsState.Loaded ?: return
            val summary = loaded.versions.find { it.version == version } ?: return
            val current = _state.value.notesByVersion[version] ?: VersionNotesState.Idle
            if (current is VersionNotesState.Loading || current is VersionNotesState.Loaded) return
            scheduleFetchLocked(summary)
        }
    }

    private fun launchVersionsLoadLocked() {
        versionsJob = scope.launch {
            try {
                val result = listVersions()
                val nextVersions = when (result) {
                    is ReleaseVersionsResult.Loaded -> {
                        val sorted = sortVersionsNewestFirst(result.versions)
                        if (sorted.isEmpty()) OlderVersionsState.Empty else OlderVersionsState.Loaded(sorted)
                    }
                    ReleaseVersionsResult.Empty -> OlderVersionsState.Empty
                    ReleaseVersionsResult.NeedsSignIn -> OlderVersionsState.NeedsSignIn
                    is ReleaseVersionsResult.Failed -> OlderVersionsState.Failed(result.reason)
                }
                synchronized(lock) {
                    versionsJob = null
                    _state.update { current ->
                        if (nextVersions is OlderVersionsState.Loaded) {
                            val merged = LinkedHashMap<String, VersionNotesState>(nextVersions.versions.size)
                            for (summary in nextVersions.versions) {
                                val existing = current.notesByVersion[summary.version]
                                merged[summary.version] = when {
                                    existing is VersionNotesState.Loaded &&
                                        existing.entry.releaseRequestQualifiedId == null &&
                                        summary.releaseRequestQualifiedId != null ->
                                        VersionNotesState.Loaded(
                                            existing.entry.copy(
                                                releaseRequestQualifiedId = summary.releaseRequestQualifiedId,
                                            ),
                                        )
                                    existing != null -> existing
                                    else -> VersionNotesState.Idle
                                }
                            }
                            current.copy(versions = nextVersions, notesByVersion = merged)
                        } else {
                            current.copy(versions = nextVersions)
                        }
                    }
                }
            } catch (e: CancellationException) {
                synchronized(lock) { versionsJob = null }
                throw e
            }
        }
    }

    private fun scheduleFetchLocked(summary: ReleaseVersionSummary) {
        val version = summary.version
        if (version in inFlightVersions) return
        inFlightVersions.add(version)
        _state.update { current ->
            current.copy(notesByVersion = current.notesByVersion + (version to VersionNotesState.Loading))
        }
        scope.launch {
            try {
                val result = semaphore.withPermit {
                    loadVersion(version, summary.publishedAt)
                }
                val nextState = when (result) {
                    is SingleVersionNotesResult.Loaded -> VersionNotesState.Loaded(
                        if (result.entry.releaseRequestQualifiedId != null || summary.releaseRequestQualifiedId == null) {
                            result.entry
                        } else {
                            result.entry.copy(releaseRequestQualifiedId = summary.releaseRequestQualifiedId)
                        },
                    )
                    SingleVersionNotesResult.Empty -> VersionNotesState.Empty
                    SingleVersionNotesResult.NeedsSignIn -> VersionNotesState.NeedsSignIn
                    is SingleVersionNotesResult.Failed -> VersionNotesState.Failed(result.reason)
                }
                synchronized(lock) {
                    inFlightVersions.remove(version)
                    _state.update { current ->
                        current.copy(notesByVersion = current.notesByVersion + (version to nextState))
                    }
                }
            } catch (e: CancellationException) {
                synchronized(lock) { inFlightVersions.remove(version) }
                throw e
            }
        }
    }

    companion object {
        const val PREFETCH_AHEAD = 1
        const val MAX_CONCURRENCY = 2
    }
}
