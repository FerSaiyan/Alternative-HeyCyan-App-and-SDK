package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily

/**
 * Which firmware updates the iPhone installs. All of them are written from what works on Android or in the vendors' own
 * apps, but none was seen on real glasses from an iPhone yet (2026-12): the app says so ([EXPERIMENTAL]) and asks the user to
 * accept the risk, and the checks of battery, model, version and checksum stay. Remove a family here to go back to only
 * looking its updates up.
 */
object IosFirmwareUpdates {
    /** Families whose main (Bluetooth) firmware the iPhone installs: found updates and, where the family has them, files. */
    val ENABLED: Set<CustomizationFamily> =
        setOf(CustomizationFamily.HEYCYAN, CustomizationFamily.EYEVUE, CustomizationFamily.TUNEBUDS, CustomizationFamily.MOYOUNG)

    /**
     * Families whose custom builds may also change the Wi-Fi (camera) chip. The iPhone joins the glasses' own hotspot for
     * it, because it has no Wi-Fi Direct, which Android uses. MoYoung's camera firmware is an update of its own, not part of
     * a build, and belongs to [ENABLED].
     */
    val ENABLED_WIFI: Set<CustomizationFamily> = setOf(CustomizationFamily.HEYCYAN, CustomizationFamily.EYEVUE)

    /** Families whose update from CyanBridge's server stays available, offered by itself, even without [ENABLED]. */
    val OFFERED: Set<CustomizationFamily> = setOf(CustomizationFamily.HEYCYAN)

    /** Families not proven from an iPhone yet; the firmware section warns about them. */
    val EXPERIMENTAL: Set<CustomizationFamily> = CustomizationFamily.entries.toSet()

    fun canInstall(family: CustomizationFamily): Boolean = family in ENABLED

    fun canInstallWifi(family: CustomizationFamily): Boolean = family in ENABLED_WIFI

    fun canInstallOffer(family: CustomizationFamily): Boolean = family in OFFERED
}
