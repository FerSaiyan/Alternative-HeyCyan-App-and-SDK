package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily

/**
 * Which firmware updates the iPhone may start. A failed update can break the glasses for good, so a family is added to
 * [VERIFIED] only after its update was proven from an iPhone on real glasses, including an interrupted one. Until then
 * the app shows the installed version and whether an update exists, and points to CyanBridge on an Android phone.
 *
 * [OFFERED] is apart from that: CyanBridge's own update, which Android installs in the field, after the user accepted the
 * risk. Files and Wi-Fi chip images of those families stay behind [VERIFIED] and [VERIFIED_WIFI].
 */
object IosFirmwareUpdates {
    /** Empty: nothing is proven yet (2026-12). */
    val VERIFIED: Set<CustomizationFamily> = emptySet()

    /** Families whose update from CyanBridge's server the iPhone may install once the user accepted the risk. */
    val OFFERED: Set<CustomizationFamily> = setOf(CustomizationFamily.HEYCYAN)

    fun canInstallOffer(family: CustomizationFamily): Boolean = family in OFFERED

    /** Launch argument of a debug build that allows one family for the hardware test: `-CBFirmwareUpdateTest eyevue`. */
    const val TEST_ARGUMENT = "-CBFirmwareUpdateTest"

    /** The family [arguments] allow for a test; always null in a release build. */
    fun testFamily(isDebugBuild: Boolean, arguments: List<String>): CustomizationFamily? {
        if (!isDebugBuild) return null
        val index = arguments.indexOf(TEST_ARGUMENT)
        return if (index < 0) null else CustomizationFamily.fromWire(arguments.getOrNull(index + 1))
    }

    /**
     * The Wi-Fi (camera) chip's part over the glasses' own hotspot, gated apart from the Bluetooth part: Android only ever
     * sent it over Wi-Fi Direct, so nobody has seen any glasses take it this way. Empty: nothing is proven.
     */
    val VERIFIED_WIFI: Set<CustomizationFamily> = emptySet()

    /** As [TEST_ARGUMENT], for a build that also changes the Wi-Fi chip: `-CBFirmwareWifiUpdateTest eyevue`. */
    const val WIFI_TEST_ARGUMENT = "-CBFirmwareWifiUpdateTest"

    /** The family [arguments] allow a Wi-Fi chip test for; always null in a release build. */
    fun wifiTestFamily(isDebugBuild: Boolean, arguments: List<String>): CustomizationFamily? {
        if (!isDebugBuild) return null
        val index = arguments.indexOf(WIFI_TEST_ARGUMENT)
        return if (index < 0) null else CustomizationFamily.fromWire(arguments.getOrNull(index + 1))
    }

    fun canInstallWifi(family: CustomizationFamily, wifiTestFamily: CustomizationFamily?): Boolean =
        family in VERIFIED_WIFI || family == wifiTestFamily

    fun canInstall(family: CustomizationFamily, testFamily: CustomizationFamily?): Boolean =
        family in VERIFIED || family == testFamily
}
