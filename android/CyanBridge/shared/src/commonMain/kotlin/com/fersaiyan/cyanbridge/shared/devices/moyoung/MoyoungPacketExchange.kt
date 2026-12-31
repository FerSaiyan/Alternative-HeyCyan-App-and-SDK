package com.fersaiyan.cyanbridge.shared.devices.moyoung

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

/**
 * The display's commands over a Bluetooth link of its own, for phones whose MoYoung SDK has no way in for them: one at
 * a time, each until the glasses answer it.
 */
class MoyoungPacketExchange(
    private val answerTimeoutMs: Long = 2_000L,
    /** Every packet that arrives, answers too. */
    private val onPacket: (MoyoungPacket) -> Unit,
    /** Writes bytes in order; false when the link is gone. */
    private val write: suspend (ByteArray) -> Boolean,
) : MoyoungDisplayPort {
    private class Waiting(val packet: MoyoungPacket) {
        val answer = CompletableDeferred<Boolean>()
    }

    private val sending = Mutex()
    private val packets = MoyoungPacketAssembler()
    @Volatile
    private var waiting: Waiting? = null

    override suspend fun send(packet: MoyoungPacket): Boolean = sending.withLock {
        val current = Waiting(packet)
        waiting = current
        try {
            if (!write(packet.encode())) return@withLock false
            withTimeoutOrNull(answerTimeoutMs) { current.answer.await() } ?: false
        } finally {
            waiting = null
        }
    }

    /** Takes what one notification of the glasses carries. */
    fun onBytes(bytes: ByteArray) {
        packets.add(bytes).forEach { packet ->
            onPacket(packet)
            val current = waiting ?: return@forEach
            when {
                packet.isFor(current.packet) -> current.answer.complete(true)
                packet.isResult -> current.answer.complete(packet.payload.isEmpty())
            }
        }
    }

    /** The link is gone: nothing that was asked is answered any more. */
    fun reset() {
        packets.reset()
        waiting?.answer?.complete(false)
    }
}
