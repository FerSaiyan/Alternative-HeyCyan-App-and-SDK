package com.fersaiyan.cyanbridge.ai.live

/**
 * Microphone packets captured before Gemini's `setupComplete` (while the token and the socket are
 * being set up, or while a window rotates), kept in order and capped at [maxBytes] (the oldest
 * packets are dropped). Not thread-safe: the client guards it with its PCM lock.
 */
internal class GeminiLivePreSetupAudio(private val maxBytes: Int = MAX_BYTES) {
    private val packets = ArrayDeque<ByteArray>()
    private var bytes = 0

    val isEmpty: Boolean get() = packets.isEmpty()

    /** Copies [packet] (capture buffers are reused) and drops the oldest packets over the cap. */
    fun add(packet: ByteArray) {
        if (packet.isEmpty()) return
        packets.addLast(packet.copyOf())
        bytes += packet.size
        while (bytes > maxBytes && packets.isNotEmpty()) bytes -= packets.removeFirst().size
    }

    /** Hands every packet to [send] in capture order and empties the buffer. */
    fun drain(send: (ByteArray) -> Unit) {
        while (packets.isNotEmpty()) {
            val packet = packets.removeFirst()
            bytes -= packet.size
            send(packet)
        }
    }

    fun clear() {
        packets.clear()
        bytes = 0
    }

    companion object {
        /** About 5 s of 16 kHz mono PCM16. */
        const val MAX_BYTES = 5 * GeminiLiveProtocol.INPUT_SAMPLE_RATE_HZ * 2
    }
}
