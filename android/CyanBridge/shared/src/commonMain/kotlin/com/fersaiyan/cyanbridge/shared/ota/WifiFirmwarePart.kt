package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraImageSpec
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyGlassesFirmware
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaEvent

/** The image for the Wi-Fi (camera) chip from a customer's build, already matched to its description. */
class WifiFirmwarePart(
    val family: CustomizationFamily,
    val fileName: String,
    val image: ByteArray,
    val sha256: String,
    /** EyeVue: what the build says about the camera it is for. */
    val cameraSpec: EyevueCameraImageSpec? = null,
    /** EyeVue: the camera version the glasses store after a success. */
    val versionAfter: String? = null,
)

/** How the Wi-Fi chip's part ended; [Failed.message] says what the glasses run now, as far as it is known. */
sealed interface WifiPartOutcome {
    data object Installed : WifiPartOutcome
    data class Failed(val message: String) : WifiPartOutcome

    /** Stopped before anything could have been written. */
    data object Cancelled : WifiPartOutcome
}

/**
 * Sends the Wi-Fi chip's image over the glasses' own hotspot. Android sends it over Wi-Fi Direct, which iPhones do not
 * have; that the glasses take an update over their hotspot is not proven for any family ([IosFirmwareUpdates]).
 */
interface WifiPartInstaller {
    suspend fun install(
        part: WifiFirmwarePart,
        glasses: FamilyGlassesFirmware,
        cancelRequested: () -> Boolean,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): WifiPartOutcome
}
