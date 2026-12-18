package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.shared.devices.GlassesControlPanel
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfile

/*
 * The iOS host's dashboard gating. It lives in common code so every build compiles and tests it;
 * only the iOS host (IosAppController) applies it.
 */

/**
 * The shared family gating ([withFamilyGating]) with the iOS differences:
 * - glasses sections show while disconnected too, as on Android (their actions say the glasses are not connected);
 * - capture settings, volume, developer tools and firmware only show for HeyCyan: on iOS only its QCSDK path
 *   implements them; wake-word routing shows where Android shows it (HeyCyan and EyeVue, whose wake word the
 *   iPhone answers too);
 * - the Local Agent never shows: it runs through Tasker, which iOS does not have;
 * - the device-info label is kept: iOS fills it for HeyCyan and the SDK glasses too;
 * - iOS has no Wi-Fi ADB debugging, no live preview and no SDK firmware update screen yet.
 */
internal fun GlassesDashboardUiState.withIosFamilyGating(
    family: GlassesFamilyProfile,
): GlassesDashboardUiState {
    val gated = withFamilyGating(
        family = family,
        aiWakeWordRoute = aiWakeWordRoute,
        isDebugBuild = false,
        livePreview = null,
    )
    val heyCyan = family.controlPanel == GlassesControlPanel.HEY_CYAN
    val deviceInfo = gated.showAdvancedDeviceInfo
    val volume = heyCyan && gated.showAdvancedDeviceVolume
    val imageQuality = gated.showAdvancedImageQuality
    val developerTools = heyCyan && gated.showAdvancedDeveloperTools
    val ota = heyCyan && gated.showAdvancedOta
    return gated.copy(
        deviceInfoLabel = deviceInfoLabel,
        showHeyCyanControls = heyCyan,
        showEyevueControls = gated.showEyevueControls,
        showTuneBudsControls = gated.showTuneBudsControls,
        showMetaRaybanControls = gated.showMetaRaybanControls,
        showMeizuMyvuControls = gated.showMeizuMyvuControls,
        showMemoMindControls = gated.showMemoMindControls,
        // The Microwear W AI adapter is Android-only so far.
        showNjyControls = false,
        // The iOS host does not implement the Mentra display panel's actions (and has no notification listener).
        showMentraDisplayControls = false,
        showCaptureSettings = heyCyan && gated.showCaptureSettings,
        showAiWakeWordRouting = gated.showAiWakeWordRouting,
        showAdvancedLocalAgent = false,
        showAdvancedDeviceInfo = deviceInfo,
        showAdvancedDeviceVolume = volume,
        showAdvancedImageQuality = imageQuality,
        showAdvancedDeveloperTools = developerTools,
        showAdvancedOta = ota,
        // EyeVue/TuneBuds updates run through Android's Bluetooth managers only.
        familyOta = null,
        showSdkFirmwareUpdate = false,
        showAdvancedControls = heyCyan || deviceInfo || volume || imageQuality || developerTools || ota,
        // Android's dashboard (DeviceConnectionCoordinator) always offers "Tutorial: glasses features".
        controlsGuideAvailable = true,
    )
}
