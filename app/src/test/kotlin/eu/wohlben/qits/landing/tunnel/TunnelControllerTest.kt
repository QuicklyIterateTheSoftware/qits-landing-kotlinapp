package eu.wohlben.qits.landing.tunnel

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import eu.wohlben.qits.landing.tunnel.TunnelController.State
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class TunnelControllerTest {
    private val credentials = TunnelCredentials(tunnelJson = """{"peerId":"p"}""", privateKey = "k")
    private val core = FakeTunnelCore(port = 41234)
    private var stored: TunnelCredentials? = credentials

    /** A process lifecycle the tests drive by hand, observed by the controller as in the app. */
    private class Process : LifecycleOwner {
        val registry: LifecycleRegistry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
        fun foreground() = registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        fun background() = registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
    }

    private fun TestScope.controller(process: Process = Process()): Pair<TunnelController, Process> {
        val controller = TunnelController(core, { stored }, backgroundScope)
        process.registry.addObserver(controller)
        return controller to process
    }

    @Test
    fun `onStart brings the tunnel up off the calling thread, onStop takes it down`() = runTest {
        val (controller, process) = controller()

        process.foreground()
        assertEquals(0, core.starts.get(), "the start is launched, never run on the lifecycle's thread")
        runCurrent()
        assertEquals(1, core.starts.get())
        assertEquals(credentials, core.lastCredentials)
        assertEquals(State.Up(41234), controller.state.value)
        assertEquals(41234, controller.proxyPort)

        process.background()
        runCurrent()
        assertEquals(1, core.stops.get())
        assertFalse(core.tunnels.single().isRunning)
        assertEquals(State.Stopped, controller.state.value)
        assertNull(controller.proxyPort)
    }

    @Test
    fun `the start runs on the scope's thread, not the caller's`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val controller = TunnelController(core, { stored }, scope)
        val process = Process().also { it.registry.addObserver(controller) }

        process.foreground()
        assertEquals(41234, controller.awaitProxyPortBlocking(5.seconds))
        assertNotSame(Thread.currentThread(), core.startedOn)
        scope.cancel()
    }

    @Test
    fun `repeated starts and stops are idempotent`() = runTest {
        val (controller, _) = controller()

        controller.onStart(Process())
        controller.onStart(Process())
        runCurrent()
        controller.onStart(Process())
        runCurrent()
        assertEquals(1, core.starts.get())

        controller.onStop(Process())
        controller.onStop(Process())
        runCurrent()
        assertEquals(1, core.stops.get())
        assertEquals(State.Stopped, controller.state.value)
    }

    @Test
    fun `a start and a stop before either ran leave the tunnel down`() = runTest {
        val (controller, _) = controller()

        controller.onStart(Process())
        controller.onStop(Process())
        runCurrent()

        assertEquals(State.Stopped, controller.state.value)
        assertEquals(core.starts.get(), core.stops.get())
    }

    @Test
    fun `each return to the front starts the tunnel again and bumps the refresh signal`() = runTest {
        val (controller, process) = controller()
        assertEquals(0L, controller.foregrounds.value)

        process.foreground(); runCurrent()
        process.background(); runCurrent()
        process.foreground(); runCurrent()

        assertEquals(2L, controller.foregrounds.value)
        assertEquals(2, core.starts.get())
        assertEquals(State.Up(41234), controller.state.value)
    }

    @Test
    fun `without credentials the tunnel does not start`() = runTest {
        stored = null
        val (controller, process) = controller()

        process.foreground(); runCurrent()

        assertEquals(0, core.starts.get())
        assertEquals(State.NotEnrolled, controller.state.value)
    }

    @Test
    fun `new credentials restart the tunnel while in front`() = runTest {
        stored = null
        val (controller, process) = controller()
        process.foreground(); runCurrent()

        stored = credentials
        controller.credentialsChanged(); runCurrent()
        assertEquals(State.Up(41234), controller.state.value)

        core.port = 42000
        controller.credentialsChanged(); runCurrent()
        assertEquals(2, core.starts.get())
        assertEquals(1, core.stops.get())
        assertEquals(State.Up(42000), controller.state.value)
    }

    @Test
    fun `a failed start is reported and retried on the next onStart`() = runTest {
        val (controller, process) = controller()
        core.failWith = IllegalStateException("bad tunnel json")

        process.foreground(); runCurrent()
        assertEquals(State.Failed("bad tunnel json"), controller.state.value)

        core.failWith = null
        process.background(); runCurrent()
        process.foreground(); runCurrent()
        assertEquals(State.Up(41234), controller.state.value)
    }

    @Test
    fun `a failed start can be tried again, and a running tunnel stays`() = runTest {
        val (controller, process) = controller()
        core.failWith = IllegalStateException("resolve the edge: no network")
        process.foreground(); runCurrent()

        core.failWith = null
        controller.retry(); runCurrent()
        assertEquals(State.Up(41234), controller.state.value)
        controller.retry(); runCurrent()
        assertEquals(1, core.starts.get())
    }

    @Test
    fun `a restart is done when it returns, and starts nothing in the background`() = runTest {
        val (controller, process) = controller()
        process.foreground(); runCurrent()

        core.port = 42000
        controller.restart()
        assertEquals(State.Up(42000), controller.state.value)

        process.background()
        controller.restart()
        assertEquals(State.Stopped, controller.state.value)
        assertEquals(core.starts.get(), core.stops.get())
    }

    @Test
    fun `an answer that never comes holds the tunnel for seconds, and not at all over a silent edge`() = runTest {
        for (handshake in listOf(1L, 0L)) {
            core.handshakeUnix = { handshake }
            val controller = TunnelController(core, { TunnelCredentials("{}", "k") }, backgroundScope, beforeStop = { awaitCancellation() })
            controller.onStart(Process()); runCurrent()
            val tunnel = core.tunnels.last()

            controller.onStop(Process()); runCurrent()
            assertEquals(handshake != 0L, tunnel.isRunning)
            advanceTimeBy(2.seconds); runCurrent()
            assertEquals(handshake != 0L, tunnel.isRunning)
            advanceTimeBy(1.seconds); runCurrent()
            assertFalse(tunnel.isRunning)
            assertEquals(State.Stopped, controller.state.value)
        }
    }

    @Test
    fun `a core that stopped on its own is started again`() = runTest {
        val (controller, _) = controller()
        controller.onStart(Process()); runCurrent()
        core.tunnels.single().isRunning = false

        controller.onStart(Process()); runCurrent()

        assertEquals(2, core.starts.get())
        assertTrue(core.tunnels.last().isRunning)
    }

    @Test
    fun `a call waits for the tunnel and gets its port once it is up`() = runTest {
        val (controller, process) = controller()

        val call = async { controller.awaitProxyPort() }
        advanceTimeBy(9.seconds)
        assertTrue(call.isActive, "still waiting before the tunnel is up")

        process.foreground(); runCurrent()

        assertEquals(41234, call.await())
    }

    @Test
    fun `a call gives up after 10 s without a tunnel`() = runTest {
        stored = null
        val (controller, process) = controller()
        process.foreground(); runCurrent()

        val call = async { controller.awaitProxyPort() }
        advanceTimeBy(TunnelController.CALL_WAIT - 1.seconds)
        assertTrue(call.isActive)
        advanceTimeBy(2.seconds)

        assertFalse(call.isActive)
        assertNull(call.await())
        assertEquals(10.seconds, TunnelController.CALL_WAIT)
    }

    @Test
    fun `keep-alive hold preserves tunnel across onStop and stops tunnel once released in background`() = runTest {
        val (controller, process) = controller()
        process.foreground(); runCurrent()
        assertEquals(State.Up(41234), controller.state.value)
        assertFalse(controller.keepAlive.value)

        val hold1 = controller.holdKeepAlive()
        val hold2 = controller.holdKeepAlive()
        runCurrent()
        assertTrue(controller.keepAlive.value)

        // Leaving foreground keeps tunnel up while a hold is active.
        process.background(); runCurrent()
        assertFalse(controller.inFront.value)
        assertEquals(State.Up(41234), controller.state.value)
        assertEquals(0, core.stops.get())

        // Closing one overlapping hold (even twice, idempotently) keeps tunnel up.
        hold1.close()
        hold1.close()
        runCurrent()
        assertTrue(controller.keepAlive.value)
        assertEquals(State.Up(41234), controller.state.value)
        assertEquals(0, core.stops.get())

        // Closing the last hold while backgrounded stops the tunnel immediately.
        hold2.close()
        runCurrent()
        assertFalse(controller.keepAlive.value)
        assertEquals(State.Stopped, controller.state.value)
        assertEquals(1, core.stops.get())
    }
}
