package com.fersaiyan.cyanbridge.ui.main.glasses

import com.oudmon.ble.base.communication.bigData.resp.VolumeControlResponse
import kotlin.math.roundToInt

internal data class HeyCyanVolume(
    val musicMin: Int, val musicMax: Int, val music: Int,
    val callMin: Int, val callMax: Int, val call: Int,
    val systemMin: Int, val systemMax: Int, val system: Int,
    val mode: Int,
) {
    fun valid(): Boolean = listOf(musicMin, musicMax, music, callMin, callMax, call,
        systemMin, systemMax, system).all { it in 0..255 } &&
        music in musicMin..musicMax && call in callMin..callMax && system in systemMin..systemMax

    // The SDK defines active modes 1 (music), 2 (call) and 3 (system).
    val adjustable: Boolean get() = systemMin < systemMax && mode in 1..3

    // SKY A1 accepts call-level writes over BLE (verified on-device), unlike the fixed system field.
    val callAdjustable: Boolean get() = callMin < callMax && mode in 1..3

    fun appliedSystemLevel(requested: Int): Boolean = valid() && system == requested

    fun appliedCallLevel(requested: Int): Boolean = valid() && call == requested

    fun withSystemLevel(level: Int): HeyCyanVolume? =
        if (valid() && adjustable && level in systemMin..systemMax && level != system) {
            copy(system = level)
        } else null

    /** Combined write frame, or null when nothing changed or a changed channel is not writable. */
    fun withLevels(systemLevel: Int, callLevel: Int): HeyCyanVolume? {
        if (!valid()) return null
        val systemChanged = systemLevel != system
        val callChanged = callLevel != call
        if (!systemChanged && !callChanged) return null
        if (systemChanged && !(adjustable && systemLevel in systemMin..systemMax)) return null
        if (callChanged && !(callAdjustable && callLevel in callMin..callMax)) return null
        return copy(system = systemLevel, call = callLevel)
    }
}

internal sealed interface VolumeCommandResult<out T> {
    data class Success<T>(val value: T) : VolumeCommandResult<T>
    data object Disconnected : VolumeCommandResult<Nothing>
    data object Busy : VolumeCommandResult<Nothing>
    data object ReadFailed : VolumeCommandResult<Nothing>
}

internal fun shouldOfferPromptOnlyDialog(
    readFailed: Boolean,
    connected: Boolean,
    gateBlocked: Boolean,
    gatePopupOpen: Boolean,
): Boolean = readFailed && connected && !gateBlocked && !gatePopupOpen

internal fun isGlassesA2dpOutput(
    devices: Iterable<Pair<Int, String?>>,
    a2dpType: Int,
    glassesAddress: String,
): Boolean = devices.any { (type, devAddress) ->
    type == a2dpType && devAddress.equals(glassesAddress, ignoreCase = true)
}

internal fun unsignedSdkVolume(value: Int): Int = value and 0xff

internal fun scaleGlassesLevelToPhone(
    chosen: Int,
    glassesMin: Int,
    glassesMax: Int,
    phoneMax: Int,
): Int {
    if (phoneMax <= 0 || glassesMax <= glassesMin) return 0
    val clamped = chosen.coerceIn(glassesMin, glassesMax)
    val fraction = (clamped - glassesMin).toFloat() / (glassesMax - glassesMin).toFloat()
    return (fraction * phoneMax).roundToInt().coerceIn(0, phoneMax)
}

internal fun VolumeControlResponse.volumeSnapshot() = HeyCyanVolume(
    unsignedSdkVolume(minVolumeMusic), unsignedSdkVolume(maxVolumeMusic), unsignedSdkVolume(currVolumeMusic),
    unsignedSdkVolume(minVolumeCall), unsignedSdkVolume(maxVolumeCall), unsignedSdkVolume(currVolumeCall),
    unsignedSdkVolume(minVolumeSystem), unsignedSdkVolume(maxVolumeSystem),
    unsignedSdkVolume(currVolumeSystem), unsignedSdkVolume(currVolumeType),
)
