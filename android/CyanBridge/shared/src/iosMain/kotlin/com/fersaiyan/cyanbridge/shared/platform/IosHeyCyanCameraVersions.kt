package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs

/**
 * The camera chip version of each pair of HeyCyan glasses, remembered between connections, so a video that starts right
 * after connecting knows it without asking (Android: glasses/HeyCyanCameraVersions). Every version read updates it.
 */
internal object IosHeyCyanCameraVersions {
    /** What the glasses reported before a camera update; they may repeat it until they connect again. */
    private var replaced: String? = null

    fun onConnected() {
        replaced = null
    }

    fun onRead(identifier: String?, version: String?) {
        val read = version?.trim().orEmpty()
        if (identifier == null || read.isEmpty() || read.equals(replaced, ignoreCase = true)) return
        AppPrefs.DeviceProfile.cameraFirmware[identifier].set(read)
    }

    /** Null: not known, or a camera update ran since. */
    fun known(identifier: String?): String? = identifier?.let { AppPrefs.DeviceProfile.cameraFirmware[it].get().ifEmpty { null } }

    /** A camera update is about to be sent. */
    fun forget(identifier: String?) {
        if (identifier == null) return
        replaced = known(identifier) ?: replaced
        AppPrefs.DeviceProfile.cameraFirmware[identifier].set("")
    }
}
