package com.fersaiyan.cyanbridge.shared.media.rtsp

import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Measures how far behind the glasses' video arrives: each RTP packet's arrival time minus its
 * RTP timestamp (90 kHz, the glasses' own clock), compared with the best packet seen so far.
 * A steady value near zero means packets arrive as fast as they are produced; a growing value is
 * a backlog building up on the link. The fixed encoder delay before the timestamp is not visible
 * here, so this separates link/socket queuing from encoder and player delay.
 */
class RtpArrivalStats(
    private val transport: String,
    private val log: (String) -> Unit,
    private val clockMs: () -> Long = ::platformElapsedRealtimeMillis,
    private val windowMs: Long = 5_000L,
    private val clockRateHz: Long = 90_000L,
    private val onBitrate: (kbps: Int) -> Unit = {},
) {
    private val lock = SynchronizedObject()
    private var lastTimestamp = -1L
    private var extendedTicks = 0L
    private var bestOffsetMs = Long.MAX_VALUE
    private var lastSequence = -1
    private var windowStartMs = -1L
    private var packets = 0
    private var bytes = 0L
    private var lost = 0
    private var backlogSumMs = 0L
    private var backlogMaxMs = 0L

    /** Backlog of the latest packet in milliseconds, or null before the first valid packet. */
    val lastBacklogMs: Long? get() = synchronized(lock) { backlogOfLastPacketMs }
    private var backlogOfLastPacketMs: Long? = null

    fun onPacket(payload: ByteArray) = synchronized(lock) { measure(payload) }

    private fun measure(payload: ByteArray) {
        if (payload.size < 12 || (payload[0].toInt() and 0xC0) != 0x80) return
        val now = clockMs()
        val sequence = ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
        val timestamp = ((payload[4].toLong() and 0xFF) shl 24) or ((payload[5].toLong() and 0xFF) shl 16) or
            ((payload[6].toLong() and 0xFF) shl 8) or (payload[7].toLong() and 0xFF)
        // Unwrap the 32-bit timestamp with a signed difference.
        extendedTicks += if (lastTimestamp < 0) timestamp else (timestamp - lastTimestamp).toInt().toLong()
        lastTimestamp = timestamp
        if (lastSequence >= 0) {
            val gap = (sequence - lastSequence - 1) and 0xFFFF
            if (gap in 1..1_000) lost += gap
        }
        lastSequence = sequence

        val offsetMs = now - extendedTicks * 1_000L / clockRateHz
        if (offsetMs < bestOffsetMs) bestOffsetMs = offsetMs
        val backlogMs = offsetMs - bestOffsetMs
        backlogOfLastPacketMs = backlogMs

        if (windowStartMs < 0) windowStartMs = now
        packets++
        bytes += payload.size
        backlogSumMs += backlogMs
        if (backlogMs > backlogMaxMs) backlogMaxMs = backlogMs
        val elapsed = now - windowStartMs
        if (elapsed >= windowMs) {
            onBitrate((bytes * 8 / elapsed).toInt())
            log(
                "video RTP over $transport: $packets packets, ${bytes * 8 / elapsed} kbit/s, " +
                    "backlog avg ${backlogSumMs / packets} ms, max $backlogMaxMs ms (vs best arrival), lost $lost",
            )
            windowStartMs = now
            packets = 0
            bytes = 0
            lost = 0
            backlogSumMs = 0
            backlogMaxMs = 0
        }
    }
}
