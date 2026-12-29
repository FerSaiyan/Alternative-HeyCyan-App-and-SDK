package com.jieli.jl_audio_decode.opus

import android.os.SystemClock
import com.jieli.jl_audio_decode.callback.OnDecodeStreamCallback

/**
 * Not JieLi's decoder: CyanBridge does not contain it. The MoYoung SDK hands the glasses' microphone audio to this
 * class by name; this stand-in passes the Opus blocks through undecoded, and CyanBridge decodes them with Android's
 * decoder ([com.fersaiyan.cyanbridge.devices.moyoung.MoyoungMicrophone]).
 */
@Suppress("unused")
class OpusManager(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private var callback: OnDecodeStreamCallback? = null
    private var lastBlockAt = 0L

    /**
     * False again after [IDLE_MS] without audio: the SDK reports a new dialogue only then, and a dropped link ends one
     * without telling.
     */
    @Synchronized
    fun isDecodeStream(): Boolean = callback != null && now() - lastBlockAt < IDLE_MS

    @Synchronized
    fun startDecodeStream(callback: OnDecodeStreamCallback) {
        this.callback = callback
        lastBlockAt = now()
    }

    @Synchronized
    fun writeAudioStream(block: ByteArray) {
        lastBlockAt = now()
        callback?.onDecodeStream(block)
    }

    @Synchronized
    fun stopDecodeStream() {
        callback = null
    }

    private companion object {
        /** A BV300 sends a block every 80 ms (at most 134 ms apart in 1715 captured blocks). */
        const val IDLE_MS = 5_000L
    }
}
