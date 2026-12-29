package eu.wohlben.qits.landing.web

import eu.wohlben.qits.landing.tunnel.TunnelController
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WebProxyTest {

    @Test
    fun `updates appliedPort only after setProxyOverride completion callback runs`() = runTest {
        val tunnelState = MutableStateFlow<TunnelController.State>(TunnelController.State.Stopped)
        val pending = mutableListOf<Pair<Int, () -> Unit>>()
        val proxy = WebProxy(
            tunnelState = tunnelState,
            scope = backgroundScope,
            supported = true,
            applyProxy = { port, done -> pending += port to done },
        )

        assertTrue(proxy.supported)
        assertNull(proxy.appliedPort.value)

        tunnelState.value = TunnelController.State.Up(41001)
        testScheduler.runCurrent()
        assertEquals(listOf(41001), pending.map { it.first })
        // Not yet confirmed by Chromium: appliedPort must still be null.
        assertNull(proxy.appliedPort.value)

        pending.removeAt(0).second()
        assertEquals(41001, proxy.appliedPort.value)
    }

    @Test
    fun `keeps previous proxy port on stop and replaces it only after next Up applies`() = runTest(UnconfinedTestDispatcher()) {
        val tunnelState = MutableStateFlow<TunnelController.State>(TunnelController.State.Stopped)
        val pending = mutableListOf<Pair<Int, () -> Unit>>()
        val proxy = WebProxy(
            tunnelState = tunnelState,
            scope = backgroundScope,
            supported = true,
            applyProxy = { port, done -> pending += port to done },
        )

        tunnelState.value = TunnelController.State.Up(42001)
        pending.removeAt(0).second()
        assertEquals(42001, proxy.appliedPort.value)

        // Tunnel stops: WebProxy never clears the proxy rule, so 42001 remains in force.
        tunnelState.value = TunnelController.State.Stopped
        assertTrue(pending.isEmpty())
        assertEquals(42001, proxy.appliedPort.value)

        // Tunnel restarts on a new port: appliedPort stays on the old port until the new one applies.
        tunnelState.value = TunnelController.State.Up(42002)
        assertEquals(listOf(42002), pending.map { it.first })
        assertEquals(42001, proxy.appliedPort.value)

        pending.removeAt(0).second()
        assertEquals(42002, proxy.appliedPort.value)
    }

    @Test
    fun `ignores stale completion from an older port when a newer port already applied`() = runTest(UnconfinedTestDispatcher()) {
        val tunnelState = MutableStateFlow<TunnelController.State>(TunnelController.State.Stopped)
        val pending = mutableListOf<Pair<Int, () -> Unit>>()
        val proxy = WebProxy(
            tunnelState = tunnelState,
            scope = backgroundScope,
            supported = true,
            applyProxy = { port, done -> pending += port to done },
        )

        tunnelState.value = TunnelController.State.Up(43001)
        tunnelState.value = TunnelController.State.Up(43002)
        assertEquals(listOf(43001, 43002), pending.map { it.first })

        // Newer port finishes first, then the older callback arrives late.
        pending[1].second()
        assertEquals(43002, proxy.appliedPort.value)

        pending[0].second()
        assertEquals(43002, proxy.appliedPort.value)
    }

    @Test
    fun `does nothing when PROXY_OVERRIDE is not supported`() = runTest(UnconfinedTestDispatcher()) {
        val tunnelState = MutableStateFlow<TunnelController.State>(TunnelController.State.Up(44001))
        var calls = 0
        val proxy = WebProxy(
            tunnelState = tunnelState,
            scope = backgroundScope,
            supported = false,
            applyProxy = { _, _ -> calls++ },
        )

        assertFalse(proxy.supported)
        assertNull(proxy.appliedPort.value)
        assertEquals(0, calls)

        proxy.reapply(44001)
        assertEquals(0, calls)
        assertNull(proxy.appliedPort.value)
    }

    @Test
    fun `reapply clears appliedPort until the re-applied override confirms`() = runTest(UnconfinedTestDispatcher()) {
        val tunnelState = MutableStateFlow<TunnelController.State>(TunnelController.State.Up(45001))
        val pending = mutableListOf<Pair<Int, () -> Unit>>()
        val proxy = WebProxy(
            tunnelState = tunnelState,
            scope = backgroundScope,
            supported = true,
            applyProxy = { port, done -> pending += port to done },
        )

        pending.removeAt(0).second()
        assertEquals(45001, proxy.appliedPort.value)

        var doneCalled = false
        proxy.reapply(45001) { doneCalled = true }
        assertNull(proxy.appliedPort.value)
        assertFalse(doneCalled)

        pending.removeAt(0).second()
        assertEquals(45001, proxy.appliedPort.value)
        assertTrue(doneCalled)
    }
}
