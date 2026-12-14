package com.fersaiyan.cyanbridge.shared.devices

/**
 * Accessible mode's glasses search: what to list first, in what order, and what one tap on a found
 * device does. Pure logic, so both platforms (and the tests) share it.
 */
object GlassesFinder {
    /** Families the app recognises as glasses. Earbuds and unrecognised devices go under "Other devices". */
    private val NOT_GLASSES = setOf(DeviceClass.UNKNOWN, DeviceClass.GENERIC_AUDIO)

    fun isGlasses(device: ScannedDevice): Boolean = device.effectiveSelectedClass() !in NOT_GLASSES

    /**
     * Recognised glasses and everything else, each in a fixed order (name, then address). Scan results
     * arrive sorted by signal, which reorders a list while a screen reader is reading it; a stable
     * order keeps the focus on the same device.
     */
    fun split(devices: List<ScannedDevice>): Pair<List<ScannedDevice>, List<ScannedDevice>> {
        val sorted = devices.sortedWith(
            compareBy<ScannedDevice>({ it.advertisedName.isNullOrBlank() }, { it.advertisedName?.lowercase() }, { it.macAddress }),
        )
        return sorted.partition(::isGlasses)
    }

    enum class Signal { STRONG, MEDIUM, WEAK }

    /** Signal strength in words: "-58 dBm" means nothing when read aloud. */
    fun signal(rssi: Int): Signal = when {
        rssi >= -60 -> Signal.STRONG
        rssi >= -75 -> Signal.MEDIUM
        else -> Signal.WEAK
    }

    /** What one tap on a found device does. */
    sealed interface ConnectStep {
        /** HeyCyan-type glasses: connect with this exact protocol, no type questions. */
        data class Protocol(val deviceClass: DeviceClass) : ConnectStep

        /** Families that pair as detected (Mentra, MYVU, display glasses, MemoMind). */
        data class AsDetected(val deviceClass: DeviceClass) : ConnectStep

        /** Meta glasses pair through the Meta AI app. */
        data object MetaPairing : ConnectStep

        /** The app could not tell what this is: ask with a full-screen list (never a small dialog). */
        data object AskType : ConnectStep
    }

    private val HEY_CYAN_PROTOCOLS = setOf(DeviceClass.HEY_CYAN, DeviceClass.EYEVUE, DeviceClass.TUNEBUDS, DeviceClass.MOYOUNG_W620, DeviceClass.NJY)

    fun connectStep(device: ScannedDevice): ConnectStep = when (val type = device.effectiveSelectedClass()) {
        in HEY_CYAN_PROTOCOLS -> ConnectStep.Protocol(type)
        DeviceClass.META_RAYBAN -> ConnectStep.MetaPairing
        DeviceClass.UNKNOWN, DeviceClass.GENERIC_AUDIO -> ConnectStep.AskType
        else -> ConnectStep.AsDetected(type)
    }

    /** The choices of the "What is this device?" screen, most common first. */
    val TYPE_CHOICES: List<DeviceClass> = listOf(
        DeviceClass.HEY_CYAN,
        DeviceClass.EYEVUE,
        DeviceClass.TUNEBUDS,
        DeviceClass.MOYOUNG_W620,
        DeviceClass.NJY,
        DeviceClass.GENERIC_AUDIO,
    )
}
