package eu.wohlben.qits.landing.pitch

import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import java.util.concurrent.atomic.AtomicLong

/**
 * Live window-space geometry of one selectable native Compose UI element registered via
 * [Modifier.qitsPitchTarget]. Shared between tap-to-capture (qits-6183) and in-place pitch
 * overlays (qits-6184).
 */
data class PitchTarget(
    val targetId: String,
    val screen: String,
    val boundsInWindow: Rect,
    val label: String? = null,
) {
    /** Bounding area in square window pixels. */
    val areaPx: Float
        get() = if (boundsInWindow.width > 0f && boundsInWindow.height > 0f) {
            boundsInWindow.width * boundsInWindow.height
        } else {
            0f
        }
}

/**
 * Observable registry tracking live window bounds of currently composed [Modifier.qitsPitchTarget]
 * elements.
 *
 * Each modifier node registers under a unique monotonic token so transient overlaps during
 * recomposition or transitions never let an exiting node erase a newly mounted node carrying the
 * same [PitchTarget.targetId].
 */
@Stable
class PitchTargetRegistry {
    private val tokenCounter = AtomicLong(1L)
    private val entries = mutableStateMapOf<Long, PitchTarget>()

    /** Allocates a unique registration token for a modifier node instance. */
    fun nextToken(): Long = tokenCounter.getAndIncrement()

    /** Records or updates the live bounds of [target] under [token]. */
    fun register(token: Long, target: PitchTarget) {
        if (target.targetId.isBlank()) return
        if (!target.boundsInWindow.isValidNonEmpty()) {
            entries.remove(token)
            return
        }
        val existing = entries[token]
        if (existing != target) {
            entries[token] = target
        }
    }

    /** Removes the registration associated with [token] on disposal/detach. */
    fun unregister(token: Long) {
        entries.remove(token)
    }

    /**
     * Currently active targets with positive window bounds, deduplicated by [PitchTarget.targetId]
     * (newest registration wins if two nodes briefly share an id during transition).
     */
    val targets: List<PitchTarget>
        get() {
            if (entries.isEmpty()) return emptyList()
            val byId = LinkedHashMap<String, Pair<Long, PitchTarget>>(entries.size)
            for ((token, target) in entries) {
                if (!target.boundsInWindow.isValidNonEmpty()) continue
                val current = byId[target.targetId]
                if (current == null || token > current.first) {
                    byId[target.targetId] = token to target
                }
            }
            return byId.values.map { it.second }
        }

    /** Looks up the active target registered under [targetId], or `null` if not currently visible. */
    fun findTarget(targetId: String): PitchTarget? {
        var bestToken = Long.MIN_VALUE
        var best: PitchTarget? = null
        for ((token, target) in entries) {
            if (target.targetId == targetId && target.boundsInWindow.isValidNonEmpty() && token > bestToken) {
                bestToken = token
                best = target
            }
        }
        return best
    }

    /**
     * Returns the deepest (smallest bounding area) registered target whose [PitchTarget.boundsInWindow]
     * contains [pointInWindow]. Ties in area prefer the most recently registered target (higher z-order).
     */
    fun hitTest(pointInWindow: Offset): PitchTarget? {
        var bestToken = Long.MIN_VALUE
        var bestArea = Float.POSITIVE_INFINITY
        var bestTarget: PitchTarget? = null
        // Deduplicate by targetId first so stale duplicate tokens cannot interfere.
        val deduped = LinkedHashMap<String, Pair<Long, PitchTarget>>(entries.size)
        for ((token, target) in entries) {
            if (!target.boundsInWindow.isValidNonEmpty()) continue
            val current = deduped[target.targetId]
            if (current == null || token > current.first) {
                deduped[target.targetId] = token to target
            }
        }
        for ((token, target) in deduped.values) {
            val rect = target.boundsInWindow
            if (pointInWindow.x < rect.left || pointInWindow.x > rect.right) continue
            if (pointInWindow.y < rect.top || pointInWindow.y > rect.bottom) continue
            val area = target.areaPx
            if (area < bestArea || (area == bestArea && token > bestToken)) {
                bestArea = area
                bestToken = token
                bestTarget = target
            }
        }
        return bestTarget
    }

    /** Clears all entries. */
    fun clear() {
        entries.clear()
    }

    private fun Rect.isValidNonEmpty(): Boolean =
        left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
            width > 0f && height > 0f
}

/** CompositionLocal providing the active [PitchTargetRegistry] to [Modifier.qitsPitchTarget] nodes. */
val LocalPitchTargetRegistry = staticCompositionLocalOf<PitchTargetRegistry?> { null }

/** CompositionLocal naming the current native screen/route (e.g. `"work"`, `"agents"`, `"phone"`). */
val LocalPitchScreen = compositionLocalOf { "" }

/**
 * Registers this Compose element in the active [LocalPitchTargetRegistry] under [targetId],
 * tracking its live window bounds via [GlobalPositionAwareModifierNode] and cleaning up
 * automatically when detached.
 *
 * When [screen] is blank, the element inherits [LocalPitchScreen]. When no registry is provided
 * (for example in isolated previews), this modifier is a no-op.
 */
fun Modifier.qitsPitchTarget(
    targetId: String,
    screen: String = "",
    label: String? = null,
): Modifier = this then PitchTargetElement(
    targetId = targetId,
    screen = screen,
    label = label,
)

private data class PitchTargetElement(
    val targetId: String,
    val screen: String,
    val label: String?,
) : ModifierNodeElement<PitchTargetNode>() {
    override fun create(): PitchTargetNode = PitchTargetNode(
        targetId = targetId,
        explicitScreen = screen,
        label = label,
    )

    override fun update(node: PitchTargetNode) {
        node.updateMetadata(
            targetId = targetId,
            explicitScreen = screen,
            label = label,
        )
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "qitsPitchTarget"
        properties["targetId"] = targetId
        properties["screen"] = screen
        properties["label"] = label
    }
}

private class PitchTargetNode(
    var targetId: String,
    var explicitScreen: String,
    var label: String?,
) : Modifier.Node(), GlobalPositionAwareModifierNode, CompositionLocalConsumerModifierNode {
    private var registeredIn: PitchTargetRegistry? = null
    private var token: Long = 0L
    private var lastBounds: Rect? = null

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (!isAttached) return
        val registry = currentValueOf(LocalPitchTargetRegistry)
        if (registry !== registeredIn) {
            unregisterCurrent()
            registeredIn = registry
            token = registry?.nextToken() ?: 0L
        }
        val activeRegistry = registeredIn ?: return
        if (!coordinates.isAttached) {
            activeRegistry.unregister(token)
            lastBounds = null
            return
        }
        val bounds = coordinates.boundsInWindow()
        lastBounds = bounds
        val resolvedScreen = explicitScreen.ifBlank { currentValueOf(LocalPitchScreen) }
        activeRegistry.register(
            token = token,
            target = PitchTarget(
                targetId = targetId,
                screen = resolvedScreen,
                boundsInWindow = bounds,
                label = label,
            ),
        )
    }

    fun updateMetadata(targetId: String, explicitScreen: String, label: String?) {
        val changed = this.targetId != targetId || this.explicitScreen != explicitScreen || this.label != label
        this.targetId = targetId
        this.explicitScreen = explicitScreen
        this.label = label
        if (changed && isAttached) {
            val bounds = lastBounds ?: return
            val registry = registeredIn ?: return
            val resolvedScreen = explicitScreen.ifBlank { currentValueOf(LocalPitchScreen) }
            registry.register(
                token = token,
                target = PitchTarget(
                    targetId = targetId,
                    screen = resolvedScreen,
                    boundsInWindow = bounds,
                    label = label,
                ),
            )
        }
    }

    override fun onReset() {
        unregisterCurrent()
    }

    override fun onDetach() {
        unregisterCurrent()
    }

    private fun unregisterCurrent() {
        val registry = registeredIn
        if (registry != null && token != 0L) {
            registry.unregister(token)
        }
        registeredIn = null
        token = 0L
        lastBounds = null
    }
}
