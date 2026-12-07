package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs

/**
 * AQC mode per device (Android: DeviceProfileStore.isAqcMode / setAqcMode / onHeyCyanFirmwareVersion): HeyCyan-protocol
 * glasses with AQC firmware (Prism Pro app) whose transfer mode needs the 4-byte hotspot command. Stored in the same
 * preference family as Android ([AppPrefs.DeviceProfile.aqcMode]), keyed by the CoreBluetooth peripheral identifier,
 * which is what the iOS device profile keeps in place of the MAC.
 */
internal object IosAqcMode {
    private const val TAG = "IosAqcMode"

    fun isEnabled(identifier: String?): Boolean {
        val id = identifier?.takeIf { it.isNotBlank() } ?: return false
        return AppPrefs.DeviceProfile.aqcMode[key(id)].get()
    }

    /** The AQC choice in device bind, or the firmware check below. */
    fun setEnabled(identifier: String, enabled: Boolean) {
        if (identifier.isBlank()) return
        val pref = AppPrefs.DeviceProfile.aqcMode[key(identifier)]
        if (enabled) pref.set(true) else pref.remove(AppPrefs.DeviceProfile.store())
    }

    /**
     * The connected HeyCyan-protocol glasses reported [firmwareVersions]: AQC firmware turns AQC mode on for them,
     * whichever protocol was picked when pairing. True when this call turned it on.
     */
    fun onFirmwareVersion(identifier: String?, vararg firmwareVersions: String?): Boolean {
        val id = identifier?.takeIf { it.isNotBlank() } ?: return false
        val aqc = firmwareVersions.firstOrNull(AqcHotspotProtocol::isAqcFirmware) ?: return false
        if (isEnabled(id)) return false
        setEnabled(id, true)
        PlatformLogger.i(TAG, "AQC firmware detected (${aqc.trim()}); AQC mode on for this device")
        return true
    }

    /** Android's key normalization (uppercase, ':' to '_'); a CoreBluetooth UUID only changes case. */
    private fun key(identifier: String): String = identifier.trim().uppercase().replace(':', '_')
}
