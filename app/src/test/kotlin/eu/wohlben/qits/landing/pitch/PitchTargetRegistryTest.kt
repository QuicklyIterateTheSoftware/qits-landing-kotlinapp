package eu.wohlben.qits.landing.pitch

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PitchTargetRegistryTest {

    @Test
    fun `registers, updates live bounds, and unregisters on disposal`() {
        val registry = PitchTargetRegistry()
        val token = registry.nextToken()

        registry.register(
            token,
            PitchTarget("voice.live_bar", "agents", Rect(0f, 1600f, 1080f, 1800f), "Voice Live bar"),
        )
        assertEquals(1, registry.targets.size)
        assertEquals(Rect(0f, 1600f, 1080f, 1800f), registry.findTarget("voice.live_bar")?.boundsInWindow)
        assertEquals("agents", registry.findTarget("voice.live_bar")?.screen)

        // Live layout update moves the bounds.
        registry.register(
            token,
            PitchTarget("voice.live_bar", "agents", Rect(0f, 1500f, 1080f, 1700f), "Voice Live bar"),
        )
        assertEquals(Rect(0f, 1500f, 1080f, 1700f), registry.findTarget("voice.live_bar")?.boundsInWindow)

        // Disposal cleans up the entry.
        registry.unregister(token)
        assertTrue(registry.targets.isEmpty())
        assertNull(registry.findTarget("voice.live_bar"))
    }

    @Test
    fun `exiting old node with same targetId does not erase newly mounted node`() {
        val registry = PitchTargetRegistry()
        val oldToken = registry.nextToken()
        val newToken = registry.nextToken()

        registry.register(oldToken, PitchTarget("work.row.qits-1", "work", Rect(0f, 100f, 500f, 200f)))
        registry.register(newToken, PitchTarget("work.row.qits-1", "work", Rect(0f, 220f, 500f, 320f)))

        // Deduplicated list prefers newest token.
        assertEquals(1, registry.targets.size)
        assertEquals(Rect(0f, 220f, 500f, 320f), registry.findTarget("work.row.qits-1")?.boundsInWindow)

        // Old node detaches after new node mounted: new node remains intact.
        registry.unregister(oldToken)
        assertEquals(1, registry.targets.size)
        assertEquals(Rect(0f, 220f, 500f, 320f), registry.findTarget("work.row.qits-1")?.boundsInWindow)
    }

    @Test
    fun `hitTest chooses deepest smallest target and breaks ties by registration order`() {
        val registry = PitchTargetRegistry()
        val barToken = registry.nextToken()
        val micToken = registry.nextToken()
        val sameSizeOlder = registry.nextToken()
        val sameSizeNewer = registry.nextToken()

        registry.register(barToken, PitchTarget("voice.live_bar", "agents", Rect(0f, 1000f, 1000f, 1200f)))
        registry.register(micToken, PitchTarget("voice.mic_toggle", "agents", Rect(20f, 1020f, 140f, 1140f)))
        registry.register(sameSizeOlder, PitchTarget("card.a", "work", Rect(100f, 100f, 300f, 300f)))
        registry.register(sameSizeNewer, PitchTarget("card.b", "work", Rect(100f, 100f, 300f, 300f)))

        // Point inside both voice.live_bar and voice.mic_toggle selects the smaller inner target.
        assertEquals("voice.mic_toggle", registry.hitTest(Offset(80f, 1080f))?.targetId)

        // Point inside voice.live_bar outside voice.mic_toggle selects voice.live_bar.
        assertEquals("voice.live_bar", registry.hitTest(Offset(500f, 1100f))?.targetId)

        // Identical areas prefer the newer registration token.
        assertEquals("card.b", registry.hitTest(Offset(200f, 200f))?.targetId)

        // Point outside every registered target returns null.
        assertNull(registry.hitTest(Offset(900f, 50f)))
    }

    @Test
    fun `ignores blank ids, zero-size bounds, and non-finite coordinates`() {
        val registry = PitchTargetRegistry()
        val t1 = registry.nextToken()
        val t2 = registry.nextToken()
        val t3 = registry.nextToken()

        registry.register(t1, PitchTarget("   ", "work", Rect(0f, 0f, 100f, 100f)))
        registry.register(t2, PitchTarget("empty.box", "work", Rect(10f, 10f, 10f, 50f)))
        registry.register(t3, PitchTarget("nan.box", "work", Rect(Float.NaN, 0f, 100f, 100f)))

        assertTrue(registry.targets.isEmpty())

        // Shrinking a previously valid target to zero removes it.
        val t4 = registry.nextToken()
        registry.register(t4, PitchTarget("dynamic.card", "work", Rect(0f, 0f, 100f, 80f)))
        assertEquals(1, registry.targets.size)
        registry.register(t4, PitchTarget("dynamic.card", "work", Rect(0f, 0f, 0f, 0f)))
        assertTrue(registry.targets.isEmpty())
    }
}
