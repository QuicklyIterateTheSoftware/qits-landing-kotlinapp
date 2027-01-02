package eu.wohlben.qits.landing.pitch

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import eu.wohlben.qits.landing.api.ApiResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Decodes raw PNG bytes into a Compose [ImageBitmap] off the main thread. */
fun interface PitchBitmapDecoder {
    suspend fun decode(pngBytes: ByteArray): ImageBitmap?
}

/** Production [PitchBitmapDecoder] using Android [BitmapFactory] on [Dispatchers.Default]. */
object AndroidPitchBitmapDecoder : PitchBitmapDecoder {
    override suspend fun decode(pngBytes: ByteArray): ImageBitmap? = withContext(Dispatchers.Default) {
        if (pngBytes.isEmpty()) return@withContext null
        try {
            BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)?.asImageBitmap()
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }
}

/** Tracks a submitted native UI capture so incoming agent pitches map back to its [targetId]. */
data class TrackedPitchCapture(
    val agentId: String,
    val imageId: String,
    val targetId: String,
    val screen: String = "",
    val label: String? = null,
    val submittedOrder: Long = 0L,
)

/** Resolved target metadata matched from either a tracked capture or a pitch note annotation. */
data class ResolvedPitchTarget(
    val targetId: String,
    val screen: String = "",
    val label: String? = null,
    val submittedOrder: Long = 0L,
)

/** Display mode for a target that has one or more agent-pitched PNG revisions. */
sealed interface PitchViewMode {
    /** Show the untouched native Compose composable. */
    data object Original : PitchViewMode

    /** Superimpose the pitch PNG for [version] (`1..N`) over the composable's bounds. */
    data class Pitch(val version: Int) : PitchViewMode
}

/** Active pitch preview state for one Compose [targetId]. */
data class TargetPitchOverlay(
    val targetId: String,
    val agentId: String,
    val imageId: String,
    val screen: String = "",
    val label: String? = null,
    /** Available pitch versions ordered ascending (`v1..vN`). */
    val pitches: List<AgentImagePitch>,
    /** Whether Original or a specific Pitch version is currently selected. */
    val mode: PitchViewMode,
    /** Decoded PNG bitmaps cached by pitch version number. */
    val bitmapsByVersion: Map<Int, ImageBitmap> = emptyMap(),
    /** True while the currently selected pitch version's PNG is being fetched or decoded. */
    val loadingBitmap: Boolean = false,
    /** Last non-fatal fetch/decode error for the currently selected pitch version, if any. */
    val error: String? = null,
    /** True after the user dismissed this overlay (cleared if a newer pitch version arrives). */
    val dismissed: Boolean = false,
    /** Highest pitch version already observed for `(agentId, imageId)`. */
    val lastSeenVersion: Int = 0,
) {
    /** The currently selected [AgentImagePitch] metadata, or `null` when showing Original. */
    val selectedPitch: AgentImagePitch?
        get() = when (val m = mode) {
            PitchViewMode.Original -> null
            is PitchViewMode.Pitch -> pitches.firstOrNull { it.version == m.version }
        }

    /** Active [ImageBitmap] to superimpose inside [Modifier.qitsPitchTarget], or `null`. */
    val activeBitmap: ImageBitmap?
        get() = if (dismissed) {
            null
        } else {
            when (val m = mode) {
                PitchViewMode.Original -> null
                is PitchViewMode.Pitch -> bitmapsByVersion[m.version]
            }
        }

    /** True when the overlay is available and not dismissed (so the floating preview pill shows). */
    val isOverlayVisible: Boolean
        get() = !dismissed && pitches.isNotEmpty()
}

/** Snapshot of all in-place pitch overlay state observed by Compose UI. */
data class PitchOverlayState(
    val overlaysByTargetId: Map<String, TargetPitchOverlay> = emptyMap(),
    /** Target currently focused in the floating preview pill, if any. */
    val focusedTargetId: String? = null,
    /** True while checking tracked agents for newly pitched images. */
    val refreshing: Boolean = false,
    /** Non-fatal error from the most recent pitch listing poll, if any. */
    val lastError: String? = null,
    /** Temporarily hides all superimposed pitch bitmaps (e.g. during PixelCopy capture). */
    val suppressRendering: Boolean = false,
) {
    /** All non-dismissed overlays with at least one pitch. */
    val activeOverlays: List<TargetPitchOverlay>
        get() = overlaysByTargetId.values.filter { it.isOverlayVisible }

    /**
     * Picks the overlay the floating preview pill should control, preferring [focusedTargetId] when
     * visible on screen, then any active overlay currently mounted in [visibleTargetIds], then
     * falling back to [focusedTargetId] or the first active overlay so scrolling past a target in
     * a lazy list does not cause the pill to flicker away.
     */
    fun activeOverlayFor(visibleTargetIds: Set<String>? = null): TargetPitchOverlay? {
        val active = activeOverlays
        if (active.isEmpty()) return null
        val focused = focusedTargetId?.let { id -> active.firstOrNull { it.targetId == id } }
        if (focused != null && (visibleTargetIds == null || focused.targetId in visibleTargetIds)) {
            return focused
        }
        if (visibleTargetIds != null) {
            active.firstOrNull { it.targetId in visibleTargetIds }?.let { return it }
        }
        return focused ?: active.first()
    }

    /** Returns the [ImageBitmap] that [Modifier.qitsPitchTarget] should draw for [targetId]. */
    fun activeBitmapFor(targetId: String): ImageBitmap? {
        if (suppressRendering) return null
        return overlaysByTargetId[targetId]?.activeBitmap
    }
}

/** UI-facing handle for tracking submitted captures and controlling in-place pitch overlays. */
interface PitchOverlayHandle {
    val state: StateFlow<PitchOverlayState>

    /** Records that [imagePathOrId] uploaded to [agentId] corresponds to Compose [targetId]. */
    fun trackSubmission(
        agentId: String,
        imagePathOrId: String,
        targetId: String,
        screen: String = "",
        label: String? = null,
    )

    /** Switches [targetId] to show the original native Compose UI. */
    fun showOriginal(targetId: String)

    /** Switches [targetId] to superimpose pitch [version], fetching its PNG if not yet cached. */
    fun selectPitchVersion(targetId: String, version: Int)

    /** Dismisses the pitch overlay for [targetId], restoring the original UI and hiding the pill. */
    fun dismiss(targetId: String)

    /** Dismisses every active pitch overlay. */
    fun dismissAll()

    /** Focuses [targetId] in the floating preview pill when multiple targets have active pitches. */
    fun focusTarget(targetId: String)

    /** Triggers an immediate check for new pitches across all tracked agents. */
    fun refresh()

    /** Clears all tracked captures, cached bitmaps, and active overlays (e.g. on sign-out). */
    fun clear()
}

private val TARGET_ID_NOTE_REGEX = Regex("""(?:^|[\s\[])targetId:\s*([A-Za-z0-9._-]+)""")

/**
 * Extracts an explicit `targetId: <id>` annotation from a pitch note when present, returning
 * `null` otherwise.
 */
fun extractTargetIdFromPitchNote(note: String?): String? {
    if (note.isNullOrBlank()) return null
    return TARGET_ID_NOTE_REGEX.find(note)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
}

/**
 * Maps an [AgentImageRecord] from `GET /workspaces/agent/{agentId}/images` back to its Compose
 * `targetId`, first checking exact capture ids tracked in [trackedByImageId] and falling back to
 * an explicit `targetId: <id>` marker in the pitch notes if present.
 */
fun resolvePitchTarget(
    record: AgentImageRecord,
    trackedByImageId: Map<String, TrackedPitchCapture>,
): ResolvedPitchTarget? {
    val direct = trackedByImageId[record.id.trim()]
        ?: imageIdFromPath(record.path).takeIf { it.isNotEmpty() }?.let { trackedByImageId[it] }
    if (direct != null) {
        return ResolvedPitchTarget(
            targetId = direct.targetId,
            screen = direct.screen,
            label = direct.label,
            submittedOrder = direct.submittedOrder,
        )
    }
    for (pitch in record.pitches.asReversed()) {
        val annotated = extractTargetIdFromPitchNote(pitch.note)
        if (annotated != null) {
            return ResolvedPitchTarget(targetId = annotated)
        }
    }
    return null
}

/**
 * Application-scoped coordinator that maps submitted native UI captures (`imageId` -> `targetId`),
 * polls tracked agents via [AgentPitchFetcher], decodes versioned pitch PNGs off the main thread
 * via [PitchBitmapDecoder], caches them by `(agentId, imageId, version)`, and exposes reactive
 * [PitchOverlayState] for [Modifier.qitsPitchTarget] and [PitchPreviewPill] (qits-6184).
 */
class PitchOverlayController(
    private val fetcher: AgentPitchFetcher,
    private val scope: CoroutineScope,
    private val bitmapDecoder: PitchBitmapDecoder = AndroidPitchBitmapDecoder,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
) : PitchOverlayHandle {

    private data class CaptureKey(val agentId: String, val imageId: String)
    private data class BitmapKey(val agentId: String, val imageId: String, val version: Int)

    private val lock = Any()
    private val trackedCaptures = LinkedHashMap<CaptureKey, TrackedPitchCapture>()
    private val inFlightBitmaps = HashMap<BitmapKey, Job>()
    private var submissionSeq: Long = 0L
    private var generation: Long = 0L
    private var pollingActive: Boolean = false
    private var pollJob: Job? = null

    private val _state = MutableStateFlow(PitchOverlayState())
    override val state: StateFlow<PitchOverlayState> = _state.asStateFlow()

    /**
     * Enables or pauses background polling (e.g. tied to foreground + signed-in state in `QitsApp`).
     * Zero HTTP traffic happens when no captures are tracked.
     */
    fun setPollingActive(active: Boolean) {
        val shouldStart: Boolean
        synchronized(lock) {
            pollingActive = active
            if (!active) {
                pollJob?.cancel()
                pollJob = null
                shouldStart = false
            } else {
                shouldStart = pollIntervalMs > 0L && trackedCaptures.isNotEmpty() && pollJob?.isActive != true
            }
        }
        if (shouldStart) {
            ensurePollingStarted()
        }
    }

    override fun trackSubmission(
        agentId: String,
        imagePathOrId: String,
        targetId: String,
        screen: String,
        label: String?,
    ) {
        val cleanAgentId = agentId.trim()
        val cleanImageId = imageIdFromPath(imagePathOrId)
        val cleanTargetId = targetId.trim()
        if (cleanAgentId.isEmpty() || cleanImageId.isEmpty() || cleanTargetId.isEmpty()) return

        val gen: Long
        val shouldPoll: Boolean
        synchronized(lock) {
            gen = generation
            submissionSeq += 1L
            trackedCaptures[CaptureKey(cleanAgentId, cleanImageId)] = TrackedPitchCapture(
                agentId = cleanAgentId,
                imageId = cleanImageId,
                targetId = cleanTargetId,
                screen = screen.trim(),
                label = label?.trim()?.takeIf { it.isNotEmpty() },
                submittedOrder = submissionSeq,
            )
            shouldPoll = pollingActive && pollIntervalMs > 0L
        }
        if (shouldPoll) {
            ensurePollingStarted()
        }
        scope.launch {
            refreshAgent(cleanAgentId, expectedGeneration = gen, forceRetry = false)
        }
    }

    override fun showOriginal(targetId: String) {
        _state.update { current ->
            val existing = current.overlaysByTargetId[targetId] ?: return@update current
            val updated = existing.copy(
                mode = PitchViewMode.Original,
                loadingBitmap = false,
                error = null,
            )
            current.copy(overlaysByTargetId = current.overlaysByTargetId + (targetId to updated))
        }
    }

    override fun selectPitchVersion(targetId: String, version: Int) {
        var toLoad: Triple<String, String, Int>? = null
        val gen = synchronized(lock) { generation }
        _state.update { current ->
            toLoad = null
            val existing = current.overlaysByTargetId[targetId] ?: return@update current
            if (existing.pitches.none { it.version == version }) return@update current
            val cached = existing.bitmapsByVersion[version] != null
            if (!cached) {
                toLoad = Triple(existing.agentId, existing.imageId, version)
            }
            val updated = existing.copy(
                mode = PitchViewMode.Pitch(version),
                dismissed = false,
                loadingBitmap = !cached,
                error = null,
            )
            current.copy(
                overlaysByTargetId = current.overlaysByTargetId + (targetId to updated),
                focusedTargetId = targetId,
            )
        }
        toLoad?.let { (agentId, imageId, ver) ->
            scheduleBitmapLoad(
                targetId = targetId,
                agentId = agentId,
                imageId = imageId,
                version = ver,
                expectedGeneration = gen,
            )
        }
    }

    override fun dismiss(targetId: String) {
        _state.update { current ->
            val existing = current.overlaysByTargetId[targetId] ?: return@update current
            val updated = existing.copy(
                dismissed = true,
                loadingBitmap = false,
                error = null,
            )
            val nextMap = current.overlaysByTargetId + (targetId to updated)
            val nextFocused = if (current.focusedTargetId == targetId) {
                nextMap.values.firstOrNull { it.isOverlayVisible }?.targetId
            } else {
                current.focusedTargetId
            }
            current.copy(
                overlaysByTargetId = nextMap,
                focusedTargetId = nextFocused,
            )
        }
    }

    override fun dismissAll() {
        _state.update { current ->
            if (current.overlaysByTargetId.isEmpty()) return@update current
            val nextMap = current.overlaysByTargetId.mapValues { (_, overlay) ->
                overlay.copy(dismissed = true, loadingBitmap = false, error = null)
            }
            current.copy(
                overlaysByTargetId = nextMap,
                focusedTargetId = null,
            )
        }
    }

    override fun focusTarget(targetId: String) {
        _state.update { current ->
            val overlay = current.overlaysByTargetId[targetId]
            if (overlay == null || !overlay.isOverlayVisible) return@update current
            current.copy(focusedTargetId = targetId)
        }
    }

    override fun refresh() {
        scope.launch {
            refreshNow(forceRetry = true)
        }
    }

    /**
     * Suspends until all currently tracked agents have been polled for pitches and any newly
     * needed pitch PNG fetches have completed. Ideal for foreground refreshes and deterministic
     * unit/instrumented tests.
     */
    suspend fun refreshNow(forceRetry: Boolean = false) {
        val (agentIds, gen) = synchronized(lock) {
            val ids = LinkedHashSet<String>()
            trackedCaptures.keys.forEach { ids += it.agentId }
            _state.value.overlaysByTargetId.values.forEach { ids += it.agentId }
            ids.toList() to generation
        }
        if (agentIds.isEmpty()) return

        _state.update { it.copy(refreshing = true) }
        val jobs = mutableListOf<Job>()
        try {
            for (agentId in agentIds) {
                if (!isGenerationCurrent(gen)) return
                jobs += refreshAgent(agentId, expectedGeneration = gen, forceRetry = forceRetry)
            }
            for (job in jobs) {
                job.join()
            }
        } finally {
            if (isGenerationCurrent(gen)) {
                _state.update { it.copy(refreshing = false) }
            }
        }
    }

    override fun clear() {
        val jobsToCancel: List<Job>
        synchronized(lock) {
            generation += 1L
            trackedCaptures.clear()
            pollJob?.cancel()
            pollJob = null
            jobsToCancel = inFlightBitmaps.values.toList()
            inFlightBitmaps.clear()
        }
        for (job in jobsToCancel) {
            job.cancel()
        }
        _state.value = PitchOverlayState()
    }

    private fun ensurePollingStarted() {
        synchronized(lock) {
            if (!pollingActive || pollIntervalMs <= 0L || trackedCaptures.isEmpty()) return
            if (pollJob?.isActive == true) return
            val gen = generation
            pollJob = scope.launch {
                while (isActive) {
                    delay(pollIntervalMs)
                    val stillValid = synchronized(lock) {
                        pollingActive && generation == gen && trackedCaptures.isNotEmpty()
                    }
                    if (!stillValid) break
                    refreshNow(forceRetry = false)
                }
            }
        }
    }

    private suspend fun refreshAgent(
        agentId: String,
        expectedGeneration: Long,
        forceRetry: Boolean,
    ): List<Job> {
        val result = fetcher.listImages(agentId)
        if (!isGenerationCurrent(expectedGeneration)) return emptyList()

        return when (result) {
            is ApiResult.Ok -> {
                reconcileAgentImages(
                    agentId = agentId,
                    records = result.value,
                    expectedGeneration = expectedGeneration,
                    forceRetry = forceRetry,
                )
            }
            ApiResult.SignedOut -> {
                clear()
                emptyList()
            }
            is ApiResult.Refused -> {
                val msg = result.message?.takeIf { it.isNotBlank() } ?: "HTTP ${result.code}"
                _state.update { it.copy(lastError = msg) }
                emptyList()
            }
            is ApiResult.Failed -> {
                _state.update { it.copy(lastError = result.reason) }
                emptyList()
            }
        }
    }

    private fun reconcileAgentImages(
        agentId: String,
        records: List<AgentImageRecord>,
        expectedGeneration: Long,
        forceRetry: Boolean,
    ): List<Job> {
        val trackedForAgent: Map<String, TrackedPitchCapture> = synchronized(lock) {
            if (generation != expectedGeneration) return emptyList()
            val map = HashMap<String, TrackedPitchCapture>()
            for ((key, capture) in trackedCaptures) {
                if (key.agentId == agentId) {
                    map[key.imageId] = capture
                }
            }
            map
        }

        // Match records with pitches to their targetId, keeping the newest capture per targetId.
        val bestByTarget = LinkedHashMap<String, Pair<ResolvedPitchTarget, AgentImageRecord>>()
        for (record in records) {
            val pitches = record.pitches.filter { it.version > 0 }.sortedBy { it.version }
            if (pitches.isEmpty()) continue
            val normalizedRecord = if (pitches == record.pitches) record else record.copy(pitches = pitches)
            val resolved = resolvePitchTarget(normalizedRecord, trackedForAgent) ?: continue
            val existing = bestByTarget[resolved.targetId]
            if (existing == null || isNewerCandidate(resolved, normalizedRecord, existing.first, existing.second)) {
                bestByTarget[resolved.targetId] = resolved to normalizedRecord
            }
        }

        if (bestByTarget.isEmpty()) {
            _state.update { it.copy(lastError = null) }
            return emptyList()
        }

        data class LoadRequest(val targetId: String, val agentId: String, val imageId: String, val version: Int)
        val loadsToSchedule = mutableListOf<LoadRequest>()

        _state.update { current ->
            loadsToSchedule.clear()
            val nextOverlays = LinkedHashMap(current.overlaysByTargetId)
            var nextFocused = current.focusedTargetId

            for ((targetId, pair) in bestByTarget) {
                val (resolved, record) = pair
                val pitches = record.pitches
                val latestVersion = pitches.last().version
                val existing = nextOverlays[targetId]

                if (existing == null || existing.agentId != agentId || existing.imageId != record.id) {
                    val created = TargetPitchOverlay(
                        targetId = targetId,
                        agentId = agentId,
                        imageId = record.id,
                        screen = resolved.screen,
                        label = resolved.label,
                        pitches = pitches,
                        mode = PitchViewMode.Pitch(latestVersion),
                        loadingBitmap = true,
                        dismissed = false,
                        lastSeenVersion = latestVersion,
                    )
                    nextOverlays[targetId] = created
                    nextFocused = targetId
                    loadsToSchedule += LoadRequest(targetId, agentId, record.id, latestVersion)
                } else if (latestVersion > existing.lastSeenVersion) {
                    val alreadyCached = existing.bitmapsByVersion[latestVersion] != null
                    val updated = existing.copy(
                        screen = resolved.screen.ifEmpty { existing.screen },
                        label = resolved.label ?: existing.label,
                        pitches = pitches,
                        mode = PitchViewMode.Pitch(latestVersion),
                        loadingBitmap = !alreadyCached,
                        error = null,
                        dismissed = false,
                        lastSeenVersion = latestVersion,
                    )
                    nextOverlays[targetId] = updated
                    nextFocused = targetId
                    if (!alreadyCached) {
                        loadsToSchedule += LoadRequest(targetId, agentId, record.id, latestVersion)
                    }
                } else {
                    val selectedVer = (existing.mode as? PitchViewMode.Pitch)?.version
                    val validMode = if (selectedVer != null && pitches.none { it.version == selectedVer }) {
                        PitchViewMode.Pitch(latestVersion)
                    } else {
                        existing.mode
                    }
                    val targetVer = (validMode as? PitchViewMode.Pitch)?.version
                    val versionToLoad = if (
                        !existing.dismissed &&
                        targetVer != null &&
                        existing.bitmapsByVersion[targetVer] == null &&
                        !existing.loadingBitmap &&
                        (forceRetry || existing.error == null)
                    ) {
                        targetVer
                    } else {
                        null
                    }

                    val updated = existing.copy(
                        screen = resolved.screen.ifEmpty { existing.screen },
                        label = resolved.label ?: existing.label,
                        pitches = pitches,
                        mode = validMode,
                        loadingBitmap = if (versionToLoad != null) true else existing.loadingBitmap,
                        error = if (versionToLoad != null) null else existing.error,
                    )
                    nextOverlays[targetId] = updated
                    if (versionToLoad != null) {
                        loadsToSchedule += LoadRequest(targetId, agentId, record.id, versionToLoad)
                    }
                }
            }

            current.copy(
                overlaysByTargetId = nextOverlays,
                focusedTargetId = nextFocused,
                lastError = null,
            )
        }

        return loadsToSchedule.mapNotNull { req ->
            scheduleBitmapLoad(
                targetId = req.targetId,
                agentId = req.agentId,
                imageId = req.imageId,
                version = req.version,
                expectedGeneration = expectedGeneration,
            )
        }
    }

    private fun scheduleBitmapLoad(
        targetId: String,
        agentId: String,
        imageId: String,
        version: Int,
        expectedGeneration: Long,
    ): Job? {
        val key = BitmapKey(agentId, imageId, version)
        synchronized(lock) {
            if (generation != expectedGeneration) return null
            val existing = inFlightBitmaps[key]
            if (existing?.isActive == true) return existing
            val job = scope.launch {
                try {
                    val fetched = fetcher.fetchPitchImage(agentId, imageId, version)
                    if (!isGenerationCurrent(expectedGeneration)) return@launch
                    when (fetched) {
                        is ApiResult.Ok -> {
                            val decoded = bitmapDecoder.decode(fetched.value)
                            if (!isGenerationCurrent(expectedGeneration)) return@launch
                            if (decoded != null) {
                                applyDecodedBitmap(targetId, agentId, imageId, version, decoded)
                            } else {
                                applyBitmapError(targetId, agentId, imageId, version, "Could not decode pitch PNG.")
                            }
                        }
                        ApiResult.SignedOut -> clear()
                        is ApiResult.Refused -> {
                            val msg = fetched.message?.takeIf { it.isNotBlank() } ?: "HTTP ${fetched.code}"
                            applyBitmapError(targetId, agentId, imageId, version, msg)
                        }
                        is ApiResult.Failed -> {
                            applyBitmapError(targetId, agentId, imageId, version, fetched.reason)
                        }
                    }
                } finally {
                    synchronized(lock) {
                        if (inFlightBitmaps[key] === coroutineContext[Job]) {
                            inFlightBitmaps.remove(key)
                        }
                    }
                }
            }
            inFlightBitmaps[key] = job
            return job
        }
    }

    private fun applyDecodedBitmap(
        targetId: String,
        agentId: String,
        imageId: String,
        version: Int,
        bitmap: ImageBitmap,
    ) {
        _state.update { current ->
            val existing = current.overlaysByTargetId[targetId] ?: return@update current
            if (existing.agentId != agentId || existing.imageId != imageId) return@update current
            val isSelected = existing.mode == PitchViewMode.Pitch(version)
            val updated = existing.copy(
                bitmapsByVersion = existing.bitmapsByVersion + (version to bitmap),
                loadingBitmap = if (isSelected) false else existing.loadingBitmap,
                error = if (isSelected) null else existing.error,
            )
            current.copy(overlaysByTargetId = current.overlaysByTargetId + (targetId to updated))
        }
    }

    private fun applyBitmapError(
        targetId: String,
        agentId: String,
        imageId: String,
        version: Int,
        message: String,
    ) {
        _state.update { current ->
            val existing = current.overlaysByTargetId[targetId] ?: return@update current
            if (existing.agentId != agentId || existing.imageId != imageId) return@update current
            if (existing.mode != PitchViewMode.Pitch(version)) return@update current
            val updated = existing.copy(
                loadingBitmap = false,
                error = message,
            )
            current.copy(overlaysByTargetId = current.overlaysByTargetId + (targetId to updated))
        }
    }

    private fun isNewerCandidate(
        candidateTarget: ResolvedPitchTarget,
        candidateRecord: AgentImageRecord,
        currentTarget: ResolvedPitchTarget,
        currentRecord: AgentImageRecord,
    ): Boolean {
        if (candidateTarget.submittedOrder != currentTarget.submittedOrder) {
            return candidateTarget.submittedOrder > currentTarget.submittedOrder
        }
        val candidateTime = candidateRecord.latestPitchAt ?: candidateRecord.createdAt
        val currentTime = currentRecord.latestPitchAt ?: currentRecord.createdAt
        if (candidateTime != currentTime) {
            return candidateTime > currentTime
        }
        return candidateRecord.id > currentRecord.id
    }

    private fun isGenerationCurrent(expected: Long): Boolean = synchronized(lock) {
        generation == expected
    }

    companion object {
        /** Default poll interval while active captures are tracked in the foreground. */
        const val DEFAULT_POLL_INTERVAL_MS = 4_000L
    }
}
