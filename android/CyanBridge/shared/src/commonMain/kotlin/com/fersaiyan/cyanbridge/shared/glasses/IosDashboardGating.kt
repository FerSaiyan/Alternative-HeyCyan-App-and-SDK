package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.bridge.core.GlassesCapability
import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesControlPanel
import com.fersaiyan.cyanbridge.shared.ota.IosFirmwareUpdates

/*
 * The iOS host's dashboard gating. It lives in common code so every build compiles and tests it;
 * only the iOS host (IosAppController) applies it.
 */

/**
 * The shared family gating ([withFamilyGating]) narrowed to what [device] really does on the iPhone, so a control
 * appears by itself once the family implements it:
 * - glasses sections show while disconnected too, as on Android (their actions say the glasses are not connected);
 * - media sync, count, storage, volume, wearing detection, image quality and developer tools follow the device's
 *   capabilities; the firmware section is the one of EyeVue and TuneBuds, for HeyCyan too, and offers to install only
 *   where [canInstallFirmware] allows it;
 * - the Local Agent never shows: it runs through Tasker, which iOS does not have;
 * - the device-info label is kept: iOS fills it for HeyCyan and the SDK glasses too;
 * - iOS has no Wi-Fi ADB debugging and no SDK firmware update screen yet.
 */
internal fun GlassesDashboardUiState.withIosFamilyGating(
    device: GlassesDevice,
    livePreview: LivePreviewUiState? = null,
    canInstallFirmware: (CustomizationFamily) -> Boolean = { it in IosFirmwareUpdates.VERIFIED },
): GlassesDashboardUiState {
    val family = device.profile
    val gated = withFamilyGating(
        family = family,
        aiWakeWordRoute = aiWakeWordRoute,
        isDebugBuild = false,
        livePreview = livePreview,
    )
    val heyCyan = family.controlPanel == GlassesControlPanel.HEY_CYAN
    val deviceInfo = gated.showAdvancedDeviceInfo && device.deviceInfo != null
    val volume = gated.showAdvancedDeviceVolume && device.volume != null
    val imageQuality = gated.showAdvancedImageQuality && device.imageQualityChoices.size > 1
    val developerTools = gated.showAdvancedDeveloperTools && device.diagnostics != null
    val firmwareFamily = FamilyOtaUiState.familyOf(family.deviceClass)
        ?: CustomizationFamily.HEYCYAN.takeIf { family.deviceClass == DeviceClass.HEY_CYAN }
    val firmwareSection = firmwareFamily?.takeIf { gated.showAdvancedOta }?.let { wanted ->
        (familyOta?.takeIf { it.family == wanted } ?: FamilyOtaUiState(wanted)).copy(
            installsHere = canInstallFirmware(wanted),
            installsOffer = canInstallFirmware(wanted) || IosFirmwareUpdates.canInstallOffer(wanted),
        )
    }
    val firmware = firmwareSection != null
    return gated.copy(
        deviceInfoLabel = deviceInfoLabel,
        // "Live images": without the glasses' video, live video means a photo every 30 s.
        geminiLivePeriodicPhotos = device.liveVideo == null,
        showHeyCyanControls = heyCyan,
        // The iPhone does not hear MoYoung glasses yet.
        showAiWakeWordRouting = gated.showAiWakeWordRouting && family.deviceClass != DeviceClass.MOYOUNG_W620,
        // Only for models the iOS SDK drives; without notifications, which iOS keeps from apps.
        showMentraDisplayControls = gated.showMentraDisplayControls && device.showsDisplayPanel,
        showSdkCameraControls = device.showsCameraControls && device.camera != null && device.recording != null,
        showSyncTime = device.canSyncTime,
        // The iPhone's SDK glasses do not record sound yet.
        showSdkAudioRecording = false,
        showSdkLivePreview = false,
        // The switch needs the state the glasses report; without it, it could not be used.
        showCaptureSettings = gated.showCaptureSettings && device.wearingDetection != null && wearingDetectionEnabled != null,
        showMediaSync = device.canSyncMedia && family.supports(GlassesCapability.MEDIA_SYNC),
        showMediaCount = device.mediaSync != null && family.supports(GlassesCapability.MEDIA_COUNT),
        showStorage = gated.showStorage && device.mediaSync != null,
        // Unclassified glasses keep it, as on Android: their type may still be chosen.
        imageQueryEnabled = device.aiPhoto != null && (family.hasCamera || family.deviceClass == DeviceClass.UNKNOWN),
        showAdvancedLocalAgent = false,
        showAdvancedDeviceInfo = deviceInfo,
        showAdvancedDeviceVolume = volume,
        showAdvancedImageQuality = imageQuality,
        showAdvancedDeveloperTools = developerTools,
        showAdvancedOta = firmware,
        familyOta = firmwareSection,
        showSdkFirmwareUpdate = false,
        showAdvancedControls = heyCyan || deviceInfo || volume || imageQuality || developerTools || firmware,
        // Android's dashboard (DeviceConnectionCoordinator) always offers "Tutorial: glasses features".
        controlsGuideAvailable = true,
    )
}
