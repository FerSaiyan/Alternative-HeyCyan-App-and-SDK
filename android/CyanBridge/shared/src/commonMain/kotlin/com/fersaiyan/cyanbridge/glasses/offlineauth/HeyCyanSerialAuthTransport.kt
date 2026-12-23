package com.fersaiyan.cyanbridge.glasses.offlineauth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/**
 * The activation's exchanges over a host that writes whole serial frames and hands back whole reply frames
 * ([onFrame], on the same thread as [send]). One exchange at a time, as [HeyCyanGateController] runs them.
 */
class HeyCyanSerialAuthTransport(
    private val connected: () -> Boolean,
    private val write: suspend (frame: ByteArray) -> Boolean,
    private val promptFrontButton: () -> Unit,
    private val commandTimeoutMs: Long = 6_000L,
    /** The bind request is only answered when the front button is pressed or the glasses' window ends. */
    private val bindTimeoutMs: Long = HeyCyanAuthProtocol.BIND_BUTTON_WINDOW_MS + 5_000L,
) : GlassesAuthTransport {
    private var waitingFor: Int? = null
    private var reply = CompletableDeferred<ByteArray>()

    override fun isConnected(): Boolean = connected()

    override fun onPromptFrontButton() = promptFrontButton()

    fun onFrame(opcode: Int, payload: ByteArray) {
        if (opcode != waitingFor) return
        waitingFor = null
        reply.complete(payload)
    }

    override suspend fun send(frame: ByteArray): AuthResponse {
        val request = HeyCyanAuthProtocol.parseBcFrame(frame) ?: error("not a serial command frame")
        val waiting = CompletableDeferred<ByteArray>()
        reply = waiting
        waitingFor = request.opcode
        val isBindRequest = request.opcode == HeyCyanAuthProtocol.CMD_BIND &&
            request.payload.firstOrNull()?.toInt() == HeyCyanAuthProtocol.BIND_MODE_BIND
        try {
            check(write(frame)) { "command ${hexByte(request.opcode)} was not written" }
            return AuthResponse(request.opcode, withTimeout(if (isBindRequest) bindTimeoutMs else commandTimeoutMs) { waiting.await() })
        } catch (timeout: TimeoutCancellationException) {
            // Not a cancellation of the caller: the glasses did not answer.
            throw IllegalStateException("no reply to ${hexByte(request.opcode)}", timeout)
        } finally {
            if (reply === waiting) waitingFor = null
        }
    }
}
