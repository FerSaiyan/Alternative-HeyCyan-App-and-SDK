package com.fersaiyan.cyanbridge.shared.recordings

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass

/**
 * The Media card's details in plain words: how long, which microphone and why it stopped, with the capture's internal
 * codes (PHONE_MIC, UNKNOWN, "user", ...) mapped or hidden. The screen turns these into localized text.
 */
object RecordingDetails {
    sealed interface Duration {
        data class Seconds(val seconds: Long) : Duration
        data class Minutes(val minutes: Long) : Duration
        data class Hours(val hours: Long, val minutes: Long) : Duration
    }

    /** Seconds under a minute ("36 s"), else minutes rounded to the nearest one, with hours from 60 min. */
    fun duration(seconds: Long): Duration {
        val s = seconds.coerceAtLeast(0)
        if (s < 60) return Duration.Seconds(s)
        val minutes = (s + 30) / 60
        return if (minutes < 60) Duration.Minutes(minutes) else Duration.Hours(minutes / 60, minutes % 60)
    }

    /** GLASSES: recorded on the glasses and synced; GLASSES_MIC: the glasses' microphone stream, recorded by the phone. */
    enum class Source { PHONE_MIC, BLUETOOTH_MIC, GLASSES, GLASSES_MIC }

    /** A known capture source (Android's CaptureSource names, glasses sync), else null. */
    fun source(captureSource: String): Source? = when (captureSource.trim().uppercase()) {
        "PHONE_MIC" -> Source.PHONE_MIC
        "BLUETOOTH_MIC" -> Source.BLUETOOTH_MIC
        "GLASSES_MIC" -> Source.GLASSES_MIC
        "GLASSES_SYNC_P2P" -> Source.GLASSES
        else -> null
    }

    /**
     * A source that is already words (iOS stores the microphone's name, e.g. "iPhone Microphone"); null for known
     * codes ([source]) and for other internal codes (upper case with underscores).
     */
    fun sourceText(captureSource: String): String? {
        val text = captureSource.trim()
        if (text.isEmpty() || source(text) != null || INTERNAL_CODE.matches(text)) return null
        return text
    }

    /** The glasses' name when the audio came from them; null for the phone's microphone and unknown devices. */
    fun deviceName(deviceClass: String, captureSource: String): String? {
        if (source(captureSource) == Source.PHONE_MIC) return null
        val known = DeviceClass.entries.firstOrNull { it.name == deviceClass.trim() } ?: return null
        if (known == DeviceClass.UNKNOWN || known == DeviceClass.GENERIC_AUDIO) return null
        return known.displayName()
    }

    enum class StopReason { TIMER, INTERRUPTED }

    /** Stop reasons worth telling the user; the usual ones (stopped by the user, glasses sync) give null. */
    fun stopReason(raw: String?): StopReason? = when (raw?.trim()?.lowercase()) {
        "timer" -> StopReason.TIMER
        // The app was stopped, or the glasses' stream and then the phone's microphone stopped recording.
        "service_destroy", "microphone_lost" -> StopReason.INTERRUPTED
        else -> null
    }

    private val INTERNAL_CODE = Regex("[A-Z0-9_]+")
}
