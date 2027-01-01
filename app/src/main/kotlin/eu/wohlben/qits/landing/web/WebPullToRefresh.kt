package eu.wohlben.qits.landing.web

import kotlin.math.abs

/**
 * Pure-Kotlin helpers for pull-to-refresh inside the in-app WebView (qits-6129).
 *
 * Uses a read-only `evaluateJavascript` probe (no `addJavascriptInterface` bridge) to avoid
 * hijacking downward drags when an inner scrollable container is scrolled past its top or when
 * the touch starts on an element whose CSS `touch-action` disallows vertical downward panning
 * (such as `touch-action: none` drag handles, sketches, or image diffs).
 */
object WebPullToRefresh {
    /**
     * Returns an immediately invoked JavaScript expression returning `true` when pulling down
     * from physical pixel coordinates ([xPx], [yPx]) inside the WebView should scroll or drag
     * page content instead of triggering pull-to-refresh.
     */
    fun scrollBlockProbeScript(xPx: Float, yPx: Float): String {
        val safeX = if (xPx.isFinite() && xPx >= 0f) xPx else 0f
        val safeY = if (yPx.isFinite() && yPx >= 0f) yPx else 0f
        return "(() => { try { " +
            "const dpr = window.devicePixelRatio || 1; " +
            "const el = document.elementFromPoint($safeX / dpr, $safeY / dpr); " +
            "for (let cur = el; cur && cur !== document.documentElement; cur = cur.parentElement) { " +
            "if (cur.scrollTop > 0 && cur.scrollHeight > cur.clientHeight) return true; " +
            "const ta = (getComputedStyle(cur).touchAction || '').trim(); " +
            "if (ta) { " +
            "const parts = ta.split(/\\s+/); " +
            "if (!parts.some((p) => p === 'auto' || p === 'manipulation' || p === 'pan-y' || p === 'pan-down')) return true; " +
            "} " +
            "} " +
            "const root = document.scrollingElement; " +
            "return (root ? root.scrollTop : window.scrollY) > 0; " +
            "} catch (_) { return false; } })();"
    }

    /** Parses the JSON string returned by `WebView.evaluateJavascript` for [scrollBlockProbeScript]. */
    fun isScrollBlockedResult(raw: String?): Boolean = raw?.trim() == "true"
}

/**
 * Pure-Kotlin gesture gate paired with `SwipeRefreshLayout` so pull-to-refresh only intercepts
 * single-finger vertical downward drags from the top of the page.
 */
class WebPullToRefreshGesture(private val touchSlop: Float) {
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var declined: Boolean = false
    private var innerBlocked: Boolean = false
    private var gestureSeq: Long = 0L

    /** Starts tracking a new touch gesture and returns its sequence number for async probe results. */
    fun onDown(x: Float, y: Float): Long {
        gestureSeq += 1L
        downX = x
        downY = y
        declined = false
        innerBlocked = false
        return gestureSeq
    }

    /** Declines interception for the rest of the gesture when a second pointer goes down (pinch/multi-touch). */
    fun onPointerDown() {
        declined = true
    }

    /** Applies the result of [WebPullToRefresh.scrollBlockProbeScript] if it belongs to the active gesture. */
    fun onProbeResult(seq: Long, raw: String?) {
        if (seq == gestureSeq && WebPullToRefresh.isScrollBlockedResult(raw)) {
            innerBlocked = true
        }
    }

    /**
     * Evaluates a move event and returns `true` while the gesture remains eligible for
     * `SwipeRefreshLayout` interception, or `false` once declined (horizontal swipe, upward scroll,
     * multi-touch, or blocked by an inner scrollable / `touch-action` element).
     */
    fun onMove(x: Float, y: Float): Boolean {
        if (declined || innerBlocked) return false
        val dx = abs(x - downX)
        val dy = y - downY
        if (dx > touchSlop && dx > abs(dy)) {
            declined = true
            return false
        }
        if (dy < -touchSlop) {
            declined = true
            return false
        }
        return true
    }

    /** Resets per-gesture flags when the gesture finishes or is cancelled. */
    fun onUpOrCancel() {
        declined = false
        innerBlocked = false
    }

    /** Returns `true` when the child WebView can scroll up or has claimed the active gesture. */
    fun isBlockedByChild(webViewScrollY: Int, webViewCanScrollUp: Boolean): Boolean =
        webViewScrollY > 0 || webViewCanScrollUp || innerBlocked || declined
}
