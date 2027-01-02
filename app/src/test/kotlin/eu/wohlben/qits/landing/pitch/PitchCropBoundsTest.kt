package eu.wohlben.qits.landing.pitch

import androidx.compose.ui.geometry.Rect
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PitchCropBoundsTest {

    @Test
    fun `rounds fractional bounds outward and preserves in-window coordinates`() {
        val crop = calculateCropRect(
            boundsInWindow = Rect(12.7f, 40.2f, 210.1f, 300.9f),
            windowWidth = 1080,
            windowHeight = 2400,
        )

        assertEquals(PixelRect(left = 12, top = 40, right = 211, bottom = 301), crop)
        assertEquals(199, crop?.width)
        assertEquals(261, crop?.height)
    }

    @Test
    fun `clamps partially off-screen targets to window bounds`() {
        val crop = calculateCropRect(
            boundsInWindow = Rect(-25.5f, -10f, 400.2f, 2500.4f),
            windowWidth = 1080,
            windowHeight = 2400,
        )

        assertEquals(PixelRect(left = 0, top = 0, right = 401, bottom = 2400), crop)
    }

    @Test
    fun `returns null for completely off-screen, zero-size, invalid window, or NaN bounds`() {
        assertNull(calculateCropRect(Rect(-200f, 0f, -5f, 100f), 1080, 2400))
        assertNull(calculateCropRect(Rect(1080f, 0f, 1200f, 100f), 1080, 2400))
        assertNull(calculateCropRect(Rect(10f, 10f, 10f, 100f), 1080, 2400))
        assertNull(calculateCropRect(Rect(10f, 10f, 100f, 100f), 0, 2400))
        assertNull(calculateCropRect(Rect(10f, 10f, 100f, 100f), 1080, -1))
        assertNull(calculateCropRect(Rect(Float.NaN, 0f, 100f, 100f), 1080, 2400))
        assertNull(calculateCropRect(Rect(0f, Float.POSITIVE_INFINITY, 100f, 100f), 1080, 2400))
    }

    @Test
    fun `fullScreenCropRect returns full window or null for non-positive sizes`() {
        assertEquals(PixelRect(0, 0, 1080, 2400), fullScreenCropRect(1080, 2400))
        assertNull(fullScreenCropRect(0, 2400))
        assertNull(fullScreenCropRect(1080, 0))
    }

    @Test
    fun `converts pixels to dp and formats density cleanly`() {
        assertEquals(360, pixelsToDp(1080, 3.0f))
        assertEquals(1, pixelsToDp(1, 3.0f))
        assertEquals(0, pixelsToDp(0, 3.0f))
        assertEquals(120, pixelsToDp(120, 0f))

        assertEquals("3.0", formatDensity(3.0f))
        assertEquals("2.75", formatDensity(2.75f))
        assertEquals("1.5", formatDensity(1.5f))
        assertEquals("1.0", formatDensity(0f))
    }
}
