package eu.wohlben.qits.landing.terminal

/**
 * One read-only streaming terminal WebSocket connection.
 *
 * Intentionally exposes NO `send` method: native mobile viewing must never transmit `resize` or
 * `data` frames so desktop browser/CLI PTY sizing (`CommandSockets.leaderLocked`) stays untouched.
 */
interface TerminalStreamSocket {
    fun close(code: Int, reason: String?)
}

/** Callbacks delivered from [TerminalStreamSocket]. */
interface TerminalStreamSocketListener {
    fun onOpen()
    fun onText(text: String)
    fun onBinary(bytes: ByteArray)
    fun onClosing(code: Int, reason: String)
    fun onClosed(code: Int, reason: String)
    fun onFailure(httpCode: Int?, message: String)
}

/** Opens read-only `/workspaces/agent/{agentId}/terminal` WebSockets. */
interface TerminalStreamSocketFactory {
    fun connect(agentId: String, listener: TerminalStreamSocketListener): TerminalStreamSocket
}
