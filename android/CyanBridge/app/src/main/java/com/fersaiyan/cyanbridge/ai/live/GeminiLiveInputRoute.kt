package com.fersaiyan.cyanbridge.ai.live

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import kotlin.math.sqrt

/** Where Gemini Live takes its microphone from. */
enum class GeminiLiveInput {
    /** Android's communication input on the Bluetooth headset (SCO) route. */
    PHONE_HEADSET,

    /** PCM streamed by the glasses' SDK (Mentra and the other vendor-PCM families). */
    VENDOR_PCM,

    /** The glasses' own BLE Opus microphone (EyeVue, HeyCyan, MoYoung): no SCO, reply audio over A2DP. */
    GLASSES_BLE_MIC,

    /** The phone's own microphone, reply audio over A2DP (MoYoung while they stream live video). */
    PHONE_MIC,
}

object GeminiLiveInputRoute {
    /**
     * Live listens on the Bluetooth headset (SCO) route: Android's echo cancellation keeps Gemini's
     * voice out, so the user can interrupt, and per-turn photos stay fast on the tuned BLE link.
     * The glasses' own BLE Opus mic (no echo cancellation, stops between sentences) is opt-in:
     * [override] (debug builds, `debug.cyanbridge.live_mic`) forces `ble` or `sco` for EyeVue and
     * HeyCyan in every mode. MoYoung glasses use their own stream unless [override] is `sco`: their headset
     * microphone was silent on the tested phone. They refuse that stream while they stream video, so in live
     * video mode Live listens on the phone.
     */
    fun select(deviceClass: DeviceClass, visionMode: Int, vendorPcm: Boolean, override: String = ""): GeminiLiveInput {
        val bleCapable = deviceClass == DeviceClass.EYEVUE || deviceClass == DeviceClass.HEY_CYAN ||
            deviceClass == DeviceClass.TUNEBUDS
        return when {
            vendorPcm -> GeminiLiveInput.VENDOR_PCM
            deviceClass == DeviceClass.MOYOUNG_W620 && override != "sco" ->
                if (visionMode == GeminiLiveVisionPreferences.LIVE_VIDEO) GeminiLiveInput.PHONE_MIC else GeminiLiveInput.GLASSES_BLE_MIC
            bleCapable && override == "sco" -> GeminiLiveInput.PHONE_HEADSET
            bleCapable && override == "ble" -> GeminiLiveInput.GLASSES_BLE_MIC
            else -> GeminiLiveInput.PHONE_HEADSET
        }
    }
}

/**
 * Keeps Gemini's own voice out of a microphone that has no echo canceller (EyeVue's BLE stream
 * while the reply plays over A2DP on the glasses). While the reply plays, and for [tailMs] after
 * (Bluetooth output latency plus room decay), microphone PCM is replaced by silence, so the
 * stream stays continuous for Gemini's VAD. Speech clearly louder than the echo heard so far
 * ([bargeInRatio] times its decaying peak, and at least [minBargeInRms]) passes, and keeps passing
 * for [hangoverMs], so the user can still interrupt.
 */
class PlaybackEchoGate(
    private val clock: () -> Long,
    @Volatile var tailMs: Long = 500,
    private val bargeInRatio: Double = 4.0,
    /** Speech this loud (and [bargeInRatio] times the echo) passes as an interruption; MAX_VALUE = never. */
    @Volatile var minBargeInRms: Double = 2_000.0,
    private val hangoverMs: Long = 600,
) {
    private var playbackEndsAt = Long.MIN_VALUE / 2
    private var echoPeak = 0.0
    private var openUntil = 0L

    /** [durationMs] of reply audio was queued for playback now. */
    @Synchronized
    fun onPlayback(durationMs: Long) {
        val now = clock()
        playbackEndsAt = maxOf(playbackEndsAt, now) + durationMs
    }

    /** Queued reply audio was dropped (interruption). */
    @Synchronized
    fun onPlaybackFlushed() {
        playbackEndsAt = minOf(playbackEndsAt, clock())
    }

    /** When the queued reply audio has played out (the [clock] time base). */
    @Synchronized
    fun playbackEndsAt(): Long = playbackEndsAt

    /** PCM16LE mono in; the same array, or silence of the same length. */
    @Synchronized
    fun filter(pcm: ByteArray): ByteArray {
        val now = clock()
        if (now >= playbackEndsAt + tailMs) {
            echoPeak = 0.0
            return pcm
        }
        if (now < openUntil) return pcm
        val level = rms(pcm)
        if (level >= minBargeInRms && level >= echoPeak * bargeInRatio && echoPeak > 0.0) {
            openUntil = now + hangoverMs
            return pcm
        }
        echoPeak = maxOf(level, echoPeak * ECHO_PEAK_DECAY)
        return ByteArray(pcm.size)
    }

    private fun rms(pcm: ByteArray): Double {
        val samples = pcm.size / 2
        if (samples == 0) return 0.0
        var sum = 0.0
        for (i in 0 until samples) {
            val sample = ((pcm[i * 2 + 1].toInt() shl 8) or (pcm[i * 2].toInt() and 0xFF)).toShort().toDouble()
            sum += sample * sample
        }
        return sqrt(sum / samples)
    }

    private companion object {
        /** Per 20 ms frame: the echo estimate halves in about 0.3 s. */
        const val ECHO_PEAK_DECAY = 0.955
    }
}
