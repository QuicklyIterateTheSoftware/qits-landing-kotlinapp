package eu.wohlben.qits.landing.terminal

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalStreamControllerTest {

    private val agent = TerminalAgentRef("agent-1", "demo-4")

    private class FakeSocket : TerminalStreamSocket {
        val closedWith = mutableListOf<Pair<Int, String?>>()
        var listener: TerminalStreamSocketListener? = null

        override fun close(code: Int, reason: String?) {
            closedWith += code to reason
        }
    }

    private class FakeSocketFactory : TerminalStreamSocketFactory {
        val connections = mutableListOf<Pair<String, FakeSocket>>()

        override fun connect(agentId: String, listener: TerminalStreamSocketListener): TerminalStreamSocket {
            val socket = FakeSocket().also { it.listener = listener }
            connections += agentId to socket
            return socket
        }

        val lastSocket: FakeSocket get() = connections.last().second
    }

    @Test
    fun `resets buffer on reconnect so daemon replay is never duplicated and ignores binary frames`() = runTest {
        val factory = FakeSocketFactory()
        val controller = TerminalStreamController(factory, backgroundScope)

        controller.attach(agent)
        assertEquals(TerminalConnectionStatus.Connecting, controller.state.value.status)

        val ws1 = factory.lastSocket
        ws1.listener!!.onOpen()
        assertEquals(TerminalConnectionStatus.Live, controller.state.value.status)

        ws1.listener!!.onText("replay-1\r\nreplay-2\r\n")
        ws1.listener!!.onBinary(byteArrayOf(0x01, 0x02, 0x03))
        advanceTimeBy(TerminalStreamController.DEFAULT_COALESCE_MS)
        runCurrent()
        assertEquals(listOf("replay-1", "replay-2"), controller.state.value.lines.map { it.plainText })

        // Transient drop -> reconnects after 500 ms -> daemon replays the same ring buffer.
        ws1.listener!!.onClosed(1006, "network drop")
        assertEquals(TerminalConnectionStatus.Reconnecting(1), controller.state.value.status)
        // Rendered lines stay visible during reconnect.
        assertEquals(listOf("replay-1", "replay-2"), controller.state.value.lines.map { it.plainText })

        advanceTimeBy(500L)
        runCurrent()
        assertEquals(2, factory.connections.size)

        val ws2 = factory.lastSocket
        ws2.listener!!.onOpen()
        ws2.listener!!.onText("replay-1\r\nreplay-2\r\nlive-3\r\n")
        advanceTimeBy(TerminalStreamController.DEFAULT_COALESCE_MS)
        runCurrent()

        assertEquals(TerminalConnectionStatus.Live, controller.state.value.status)
        assertEquals(listOf("replay-1", "replay-2", "live-3"), controller.state.value.lines.map { it.plainText })
    }

    @Test
    fun `clean close 1000 transitions to Ended keeping output visible without auto-reconnecting`() = runTest {
        val factory = FakeSocketFactory()
        val controller = TerminalStreamController(factory, backgroundScope)

        controller.attach(agent)
        val ws = factory.lastSocket
        ws.listener!!.onOpen()
        // Send TerminalGone right before close 1000 without waiting for coalesce window.
        ws.listener!!.onText("\r\n\u001b[33mThis command is no longer running.\u001b[0m\r\n")
        ws.listener!!.onClosing(1000, "done")
        ws.listener!!.onClosed(1000, "done")

        advanceTimeBy(60_000L)
        runCurrent()

        assertEquals(TerminalConnectionStatus.Ended, controller.state.value.status)
        assertEquals(1, factory.connections.size)
        assertTrue(controller.state.value.lines.any { it.plainText.contains("no longer running") })
    }

    @Test
    fun `terminal HTTP errors 401 403 404 409 410 stop immediately without auto-reconnect`() = runTest {
        for (code in listOf(401, 403, 404, 409, 410)) {
            val factory = FakeSocketFactory()
            val controller = TerminalStreamController(factory, backgroundScope)

            controller.attach(agent)
            factory.lastSocket.listener!!.onFailure(code, "HTTP $code")
            advanceTimeBy(60_000L)
            runCurrent()

            val status = controller.state.value.status
            assertInstanceOf(TerminalConnectionStatus.Error::class.java, status, "HTTP $code must be Error")
            assertEquals(1, factory.connections.size, "HTTP $code must not auto-reconnect")
        }
    }

    @Test
    fun `transient failures follow 5-step backoff to Lost and manual reconnect recovers`() = runTest {
        val factory = FakeSocketFactory()
        val controller = TerminalStreamController(factory, backgroundScope)

        controller.attach(agent)
        assertEquals(1, factory.connections.size)

        val expectedDelays = listOf(500L, 1_000L, 2_000L, 4_000L, 4_000L)
        for ((idx, delayMs) in expectedDelays.withIndex()) {
            factory.lastSocket.listener!!.onFailure(503, "daemon disconnected")
            assertEquals(TerminalConnectionStatus.Reconnecting(idx + 1), controller.state.value.status)

            advanceTimeBy(delayMs - 1L)
            runCurrent()
            assertEquals(idx + 1, factory.connections.size, "must wait full ${delayMs}ms before retry ${idx + 1}")

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(idx + 2, factory.connections.size)
        }

        // 5th retry also fails -> transitions to Lost and stops retrying.
        factory.lastSocket.listener!!.onFailure(502, "bad gateway")
        assertEquals(TerminalConnectionStatus.Lost, controller.state.value.status)
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(6, factory.connections.size)

        // Manual reconnect resets backoff and connects again.
        controller.reconnect()
        assertEquals(TerminalConnectionStatus.Connecting, controller.state.value.status)
        assertEquals(7, factory.connections.size)
        factory.lastSocket.listener!!.onOpen()
        assertEquals(TerminalConnectionStatus.Live, controller.state.value.status)
    }

    @Test
    fun `explicit detach closes cleanly with 1000 and cancels pending backoff timers`() = runTest {
        val factory = FakeSocketFactory()
        val controller = TerminalStreamController(factory, backgroundScope)

        controller.attach(agent)
        val ws1 = factory.lastSocket
        ws1.listener!!.onOpen()

        controller.detach()
        assertEquals(TerminalConnectionStatus.Idle, controller.state.value.status)
        assertNull(controller.state.value.agent)
        assertEquals(listOf(1000 to "detached"), ws1.closedWith)

        // Detach while Reconnecting cancels timer so no future socket opens.
        controller.attach(agent)
        factory.lastSocket.listener!!.onFailure(503, "offline")
        assertEquals(TerminalConnectionStatus.Reconnecting(1), controller.state.value.status)

        controller.detach()
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(2, factory.connections.size)
        assertEquals(TerminalConnectionStatus.Idle, controller.state.value.status)
    }
}
