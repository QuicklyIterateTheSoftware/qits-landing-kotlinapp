package eu.wohlben.qits.landing.web

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebPullToRefreshTest {

    @Test
    fun `scrollBlockProbeScript formats finite positive coordinates and sanitizes invalid ones`() {
        val normal = WebPullToRefresh.scrollBlockProbeScript(123.5f, 456.25f)
        assertTrue(normal.contains("document.elementFromPoint(123.5 / dpr, 456.25 / dpr)"))
        assertTrue(normal.contains("cur.scrollTop > 0"))
        assertTrue(normal.contains("touchAction"))

        val invalid = WebPullToRefresh.scrollBlockProbeScript(Float.NaN, Float.POSITIVE_INFINITY)
        assertTrue(invalid.contains("document.elementFromPoint(0.0 / dpr, 0.0 / dpr)"))

        val negative = WebPullToRefresh.scrollBlockProbeScript(-12f, -4f)
        assertTrue(negative.contains("document.elementFromPoint(0.0 / dpr, 0.0 / dpr)"))
    }

    @Test
    fun `isScrollBlockedResult returns true only for literal true`() {
        assertTrue(WebPullToRefresh.isScrollBlockedResult("true"))
        assertTrue(WebPullToRefresh.isScrollBlockedResult(" true \n"))
        assertFalse(WebPullToRefresh.isScrollBlockedResult("false"))
        assertFalse(WebPullToRefresh.isScrollBlockedResult("null"))
        assertFalse(WebPullToRefresh.isScrollBlockedResult(""))
        assertFalse(WebPullToRefresh.isScrollBlockedResult(null))
    }

    @Test
    fun `gesture permits downward vertical drag at top of page`() {
        val gesture = WebPullToRefreshGesture(touchSlop = 24f)
        val seq = gesture.onDown(200f, 300f)
        gesture.onProbeResult(seq, "false")

        assertFalse(gesture.isBlockedByChild(webViewScrollY = 0, webViewCanScrollUp = false))
        assertTrue(gesture.onMove(205f, 340f))
        assertTrue(gesture.onMove(210f, 450f))
        assertFalse(gesture.isBlockedByChild(webViewScrollY = 0, webViewCanScrollUp = false))
    }

    @Test
    fun `gesture declines horizontal drags even with slight downward angle`() {
        val gesture = WebPullToRefreshGesture(touchSlop = 24f)
        gesture.onDown(200f, 300f)

        assertFalse(gesture.onMove(260f, 320f))
        assertTrue(gesture.isBlockedByChild(webViewScrollY = 0, webViewCanScrollUp = false))
        // Remains declined for the rest of the gesture even if finger later moves down.
        assertFalse(gesture.onMove(260f, 500f))

        // Next gesture resets cleanly.
        gesture.onUpOrCancel()
        gesture.onDown(200f, 300f)
        assertTrue(gesture.onMove(200f, 360f))
    }

    @Test
    fun `gesture declines upward scroll and stays declined if direction reverses`() {
        val gesture = WebPullToRefreshGesture(touchSlop = 24f)
        gesture.onDown(200f, 300f)

        assertFalse(gesture.onMove(200f, 250f))
        assertFalse(gesture.onMove(200f, 450f))
        assertTrue(gesture.isBlockedByChild(webViewScrollY = 0, webViewCanScrollUp = false))
    }

    @Test
    fun `gesture declines multi-touch pinch gestures`() {
        val gesture = WebPullToRefreshGesture(touchSlop = 24f)
        gesture.onDown(200f, 300f)
        gesture.onPointerDown()

        assertFalse(gesture.onMove(200f, 420f))
        assertTrue(gesture.isBlockedByChild(webViewScrollY = 0, webViewCanScrollUp = false))
    }

    @Test
    fun `gesture honors active probe block and ignores stale probe responses`() {
        val gesture = WebPullToRefreshGesture(touchSlop = 24f)
        val seq1 = gesture.onDown(200f, 300f)
        val seq2 = gesture.onDown(200f, 300f)

        // Late result from previous gesture must not block current gesture.
        gesture.onProbeResult(seq1, "true")
        assertFalse(gesture.isBlockedByChild(webViewScrollY = 0, webViewCanScrollUp = false))
        assertTrue(gesture.onMove(200f, 360f))

        // Result for active gesture blocks pull-to-refresh.
        gesture.onProbeResult(seq2, "true")
        assertTrue(gesture.isBlockedByChild(webViewScrollY = 0, webViewCanScrollUp = false))
        assertFalse(gesture.onMove(200f, 420f))
    }

    @Test
    fun `isBlockedByChild reflects WebView scroll position`() {
        val gesture = WebPullToRefreshGesture(touchSlop = 24f)
        gesture.onDown(200f, 300f)

        assertTrue(gesture.isBlockedByChild(webViewScrollY = 1, webViewCanScrollUp = false))
        assertTrue(gesture.isBlockedByChild(webViewScrollY = 0, webViewCanScrollUp = true))
        assertFalse(gesture.isBlockedByChild(webViewScrollY = 0, webViewCanScrollUp = false))
    }
}
