package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanThumbnailFrames

/**
 * The AI thumbnail's packets in order, for a download that resumes instead of starting over (Android 2.6.0
 * HeyCyanThumbnailReceiver with `resume = true`). Unlike [HeyCyanThumbnailFrames.Assembler] it never throws: every
 * packet gets an [Outcome] that tells the download loop what to do next.
 */
internal class HeyCyanThumbnailAssembly(private val maxBytes: Int = MAX_BYTES) {
    enum class Outcome {
        /** Kept; ask for [nextIndex]. */
        NEXT,

        /** The last packet: [bytes] is the whole picture. */
        COMPLETE,

        /** A repeat, a late packet of an earlier transfer, or one ahead of the missing packet: wait for more. */
        IGNORED,

        /**
         * The glasses ended their transfer session (count 0) or switched to another picture: the next attempt starts
         * again from packet 0 ([mustRestart]).
         */
        RESTART,

        /** An inconsistent packet: this attempt stops, the next one resumes at [nextIndex]. */
        FAILED,
    }

    private val parts = mutableListOf<ByteArray>()
    private var size = 0

    /** Packets in the picture, -1 until the first one arrives. */
    var total = -1
        private set

    /** The packet to ask for next (packets 0 until this one are in). */
    val nextIndex: Int get() = parts.size

    /** The next attempt must start from packet 0 (set by [Outcome.RESTART], cleared by [restart]). */
    var mustRestart = false
        private set

    val isComplete: Boolean get() = total > 0 && parts.size == total

    fun accept(packet: HeyCyanThumbnailFrames.Packet): Outcome {
        if (isComplete) return Outcome.IGNORED
        // Late tails of an earlier attempt: only packet 0 can start one.
        if (nextIndex == 0 && packet.index != 0) return Outcome.IGNORED
        if (packet.total == 0) {
            mustRestart = true
            return Outcome.RESTART
        }
        if (packet.index < nextIndex) return Outcome.IGNORED
        if (total != -1 && packet.total != total) {
            mustRestart = true
            return Outcome.RESTART
        }
        if (packet.index >= packet.total) return Outcome.FAILED
        // Ahead of the one we wait for: the missing packet is asked for again on the next attempt.
        if (packet.index > nextIndex) return Outcome.IGNORED
        if (packet.data.isEmpty()) return Outcome.FAILED
        if (size + packet.data.size > maxBytes) {
            mustRestart = true
            return Outcome.RESTART
        }
        total = packet.total
        parts += packet.data
        size += packet.data.size
        return if (parts.size == total) Outcome.COMPLETE else Outcome.NEXT
    }

    /** Drops every packet so the next request is packet 0. */
    fun restart() {
        parts.clear()
        size = 0
        total = -1
        mustRestart = false
    }

    fun bytes(): ByteArray {
        val out = ByteArray(size)
        var offset = 0
        parts.forEach { part ->
            part.copyInto(out, offset)
            offset += part.size
        }
        return out
    }

    companion object {
        const val MAX_BYTES = 4 * 1024 * 1024
    }
}
