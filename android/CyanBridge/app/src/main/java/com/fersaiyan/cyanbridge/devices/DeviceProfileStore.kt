package com.fersaiyan.cyanbridge.devices
import com.fersaiyan.cyanbridge.shared.devices.DeviceProfile

import android.content.Context
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs.DeviceProfile as Profile
import com.fersaiyan.cyanbridge.shared.prefs.edit
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.remove
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.prefs.store

/**
 * SharedPreferences-backed storage for device class selection.
 *
 * We persist both:
 * - the last selected device profile (for quick UI restore), and
 * - per-MAC class overrides (so user choices survive later scans).
 */
object DeviceProfileStore {
    fun saveLastSelected(context: Context, profile: DeviceProfile) {
        if (profile.selectedClass != DeviceClass.META_RAYBAN) {
            com.fersaiyan.cyanbridge.devices.metarayban.MetaSelection.onOtherGlassesSelected()
        }
        Profile.edit(context) {
            this[Profile.lastMac] = profile.macAddress
            this[Profile.lastName] = profile.advertisedName
            this[Profile.lastDetectedClass] = profile.detectedClass.name
            this[Profile.lastSelectedClass] = profile.selectedClass.name
            this[Profile.lastUserOverridden] = profile.userOverridden
        }

        // Also persist per-device override so a later scan remembers the user's choice.
        if (profile.userOverridden) {
            setUserOverrideForMac(context, profile.macAddress, profile.selectedClass)
        } else {
            clearUserOverrideForMac(context, profile.macAddress)
        }
    }

    fun loadLastSelected(context: Context): DeviceProfile? {
        val p = Profile.store(context)
        val mac = p[Profile.lastMac] ?: return null
        val name = p[Profile.lastName]
        val detected = p[Profile.lastDetectedClass]?.let { safeClass(it) } ?: DeviceClass.UNKNOWN
        val selected = p[Profile.lastSelectedClass]?.let { safeClass(it) } ?: detected
        val overridden = p[Profile.lastUserOverridden]
        return DeviceProfile(mac, name, detected, selected, overridden)
    }

    fun selectedClass(context: Context): DeviceClass =
        loadLastSelected(context)?.selectedClass ?: DeviceClass.UNKNOWN

    fun isMetaSelected(context: Context): Boolean =
        selectedClass(context) == DeviceClass.META_RAYBAN

    fun isMeizuMyvuSelected(context: Context): Boolean =
        selectedClass(context) == DeviceClass.MEIZU_MYVU

    fun isEyevueSelected(context: Context): Boolean =
        selectedClass(context) == DeviceClass.EYEVUE

    fun isTuneBudsSelected(context: Context): Boolean =
        selectedClass(context) == DeviceClass.TUNEBUDS

    /** AQC mode of [mac]: HeyCyan protocol, media over the glasses' hotspot. */
    fun isAqcMode(context: Context, mac: String?): Boolean =
        mac != null && Profile.aqcMode[macKey(mac)][context]

    fun setAqcMode(context: Context, mac: String, enabled: Boolean) {
        if (enabled) Profile.aqcMode[macKey(mac)][context] = true else Profile.aqcMode[macKey(mac)].remove(context)
    }

    /** The selected HeyCyan-protocol glasses last synced over their hotspot (see AppPrefs.DeviceProfile.hotspotPreferred). */
    fun isHotspotPreferredSelected(context: Context): Boolean {
        val profile = loadLastSelected(context) ?: return false
        return profile.selectedClass == DeviceClass.HEY_CYAN && Profile.hotspotPreferred[macKey(profile.macAddress)][context]
    }

    /** Remembers whether the selected HeyCyan-protocol glasses last synced over their hotspot. */
    fun setHotspotPreferredSelected(context: Context, preferred: Boolean) {
        val profile = loadLastSelected(context) ?: return
        if (profile.selectedClass != DeviceClass.HEY_CYAN) return
        val pref = Profile.hotspotPreferred[macKey(profile.macAddress)]
        if (preferred) pref[context] = true else pref.remove(context)
    }

    /** The phone has joined the selected glasses' hotspot before (see AppPrefs.DeviceProfile.hotspotJoinApproved). */
    fun isHotspotJoinApprovedSelected(context: Context): Boolean {
        val profile = loadLastSelected(context) ?: return false
        return Profile.hotspotJoinApproved[macKey(profile.macAddress)][context]
    }

    /** Remembers that the phone joined the selected glasses' hotspot (Android keeps the user's approval). */
    fun setHotspotJoinApprovedSelected(context: Context) {
        val profile = loadLastSelected(context) ?: return
        Profile.hotspotJoinApproved[macKey(profile.macAddress)][context] = true
    }

    /** The selected glasses are HeyCyan-protocol glasses in AQC mode. */
    fun isAqcModeSelected(context: Context): Boolean {
        val profile = loadLastSelected(context) ?: return false
        return profile.selectedClass == DeviceClass.HEY_CYAN && isAqcMode(context, profile.macAddress)
    }

    /**
     * The connected HeyCyan-protocol glasses reported [firmwareVersion]: AQC firmware turns the AQC
     * mode on for them (hotspot media sync), whichever protocol the user picked when pairing.
     */
    fun onHeyCyanFirmwareVersion(context: Context, firmwareVersion: String?) {
        if (!com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol.isAqcFirmware(firmwareVersion)) return
        val profile = loadLastSelected(context) ?: return
        if (profile.selectedClass != DeviceClass.HEY_CYAN || isAqcMode(context, profile.macAddress)) return
        setAqcMode(context, profile.macAddress, true)
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.BLE,
            "AQC firmware detected; AQC mode on",
            mapOf("firmware" to firmwareVersion.orEmpty().trim()),
        )
    }

    fun getUserOverrideForMac(context: Context, mac: String): DeviceClass? {
        val raw = overrideFor(mac)[context] ?: return null
        return safeClass(raw)
    }

    fun setUserOverrideForMac(context: Context, mac: String, deviceClass: DeviceClass) {
        overrideFor(mac)[context] = deviceClass.name
    }

    fun clearUserOverrideForMac(context: Context, mac: String) {
        overrideFor(mac).remove(context)
    }

    // SharedPreferences keys must be simple strings; normalize ':' to '_'.
    private fun overrideFor(mac: String) = Profile.classOverride[macKey(mac)]

    private fun macKey(mac: String) = mac.uppercase().replace(':', '_')

    private fun safeClass(name: String): DeviceClass {
        return try {
            DeviceClass.valueOf(name)
        } catch (_: Throwable) {
            // Defensive default for corrupted prefs or enum renames.
            DeviceClass.UNKNOWN
        }
    }
}
