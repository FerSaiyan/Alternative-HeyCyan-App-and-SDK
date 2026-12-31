package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.bridge.core.AiPhotoCapture
import com.fersaiyan.cyanbridge.bridge.core.CameraCapture
import com.fersaiyan.cyanbridge.bridge.core.DeviceInfoReporting
import com.fersaiyan.cyanbridge.bridge.core.GlassesCapability
import com.fersaiyan.cyanbridge.bridge.core.GlassesConnectionControl
import com.fersaiyan.cyanbridge.bridge.core.MediaSyncTransport
import com.fersaiyan.cyanbridge.bridge.core.OnboardRecording
import com.fersaiyan.cyanbridge.bridge.core.VolumeReporting
import com.fersaiyan.cyanbridge.bridge.core.WearingDetectionControl
import com.fersaiyan.cyanbridge.shared.ai.AgentProviderAvailability
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.devices.GlassesManagerGating
import com.fersaiyan.cyanbridge.shared.devices.GlassesManagerGating.Action
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import kotlin.test.Test
import kotlin.test.assertEquals

/** The dashboard state each device class produces, derived from the pinned gating matrix. */
class GlassesDashboardGatingTest {
    private val sample = GlassesDashboardUiState(
        storageLabel = "12 photos",
        deviceInfoLabel = "Model: X",
        showMediaSync = false,
        firmwarePatchRequest = FirmwarePatchRequestUiState(
            source = OtaFirmwareSource.STEALTH_CATALOG,
            target = OtaTargetSelection.V821_WIFI,
            targetHardwareVersion = "h",
            targetFirmwareVersion = "f",
            wifiHardwareVersion = "wh",
            wifiFirmwareVersion = "wf",
            bleHardwareVersion = "bh",
            bleFirmwareVersion = "bf",
            relayMessage = "m",
        ),
        wifiAdbDebug = WifiAdbDebugUiState(isAvailable = true, stateLabel = "Idle"),
        livePreview = LivePreviewUiState(isAvailable = true, stateLabel = "stale"),
    )
    private val live = LivePreviewUiState(isAvailable = true, stateLabel = "Playing", isPlaying = true)

    private fun gate(deviceClass: DeviceClass, debug: Boolean = true) = sample.withFamilyGating(
        family = GlassesFamilyProfiles.forClass(deviceClass),
        aiWakeWordRoute = AiWakeWordRoute.IMAGE_QUESTION,
        isDebugBuild = debug,
        livePreview = live,
    )

    @Test
    fun everyDeviceClassMapsTheGatingMatrixOntoTheDashboardState() {
        DeviceClass.entries.forEach { deviceClass ->
            val visible = GlassesManagerGating.visibleActions(deviceClass)
            val state = gate(deviceClass)
            val expected = sample.copy(
                showHeyCyanControls = Action.HEY_CYAN_EXTRAS in visible,
                showEyevueControls = Action.EYEVUE_CONTROLS in visible,
                showTuneBudsControls = Action.TUNEBUDS_CONTROLS in visible,
                showSdkCameraControls = deviceClass == DeviceClass.MOYOUNG_W620,
                showCaptureSettings = Action.CAPTURE_SETTINGS in visible,
                showMediaSync = true,
                showAudioRecording = GlassesFamilyProfiles.forClass(deviceClass).supports(GlassesCapability.ONBOARD_AUDIO_RECORDING),
                showAiWakeWordRouting = Action.AI_WAKE_WORD_ROUTING in visible,
                showAdvancedControls = Action.ADVANCED_CONTROLS in visible,
                showAdvancedLocalAgent = false,
                showAdvancedDeviceInfo = Action.ADVANCED_DEVICE_INFO in visible,
                showAdvancedDeviceVolume = Action.ADVANCED_DEVICE_VOLUME in visible,
                showAdvancedImageQuality = Action.ADVANCED_IMAGE_QUALITY in visible,
                showAdvancedDeveloperTools = Action.ADVANCED_DEVELOPER_TOOLS in visible,
                showPullOtaTest = Action.ADVANCED_DEVELOPER_TOOLS in visible,
                showAdvancedOta = Action.ADVANCED_OTA in visible,
                showSdkFirmwareUpdate = Action.ADVANCED_SDK_FIRMWARE_UPDATE in visible,
                deviceInfoLabel = sample.deviceInfoLabel.takeIf {
                    deviceClass == DeviceClass.TUNEBUDS || deviceClass == DeviceClass.MOYOUNG_W620
                },
                firmwarePatchRequest = sample.firmwarePatchRequest.takeIf { Action.ADVANCED_OTA in visible },
                familyOta = FamilyOtaUiState.familyOf(deviceClass)
                    ?.takeIf { Action.ADVANCED_OTA in visible }
                    ?.let { FamilyOtaUiState(it) },
                aiWakeWordRoute = AiWakeWordRoute.IMAGE_QUESTION,
                showMetaRaybanControls = deviceClass == DeviceClass.META_RAYBAN,
                showMeizuMyvuControls = deviceClass == DeviceClass.MEIZU_MYVU,
                showMemoMindControls = deviceClass == DeviceClass.MEMOMIND,
                showMentraDisplayControls = Action.MENTRA_DISPLAY_CONTROLS in visible,
                showBattery = Action.STATUS_BATTERY in visible,
                showStorage = Action.STATUS_STORAGE in visible,
                storageLabel = if (Action.STATUS_STORAGE in visible) sample.storageLabel else "--",
                wifiAdbDebug = sample.wifiAdbDebug.copy(isAvailable = deviceClass == DeviceClass.HEY_CYAN),
                livePreview = if (
                    deviceClass == DeviceClass.HEY_CYAN ||
                    deviceClass == DeviceClass.EYEVUE ||
                    deviceClass == DeviceClass.TUNEBUDS ||
                    deviceClass == DeviceClass.MOYOUNG_W620 ||
                    deviceClass == DeviceClass.MENTRA_LIVE
                ) {
                    live
                } else {
                    LivePreviewUiState()
                },
            )
            assertEquals(expected, state, "dashboard state for $deviceClass")
        }
    }

    @Test
    fun wifiAdbDebugIsHiddenInReleaseBuilds() {
        DeviceClass.entries.forEach { assertEquals(false, gate(it, debug = false).wifiAdbDebug.isAvailable) }
    }

    @Test
    fun theBroadcastButtonShowsOnlyForFamiliesThatBroadcast() {
        val withBroadcast = live.copy(title = "Camera", broadcastLabel = "Broadcast")
        DeviceClass.entries.forEach { deviceClass ->
            val state = sample.withFamilyGating(
                family = GlassesFamilyProfiles.forClass(deviceClass),
                aiWakeWordRoute = AiWakeWordRoute.VOICE_QUESTION,
                isDebugBuild = false,
                livePreview = withBroadcast,
            )
            val expected = if (deviceClass == DeviceClass.MENTRA_LIVE) "Broadcast" else null
            assertEquals(expected, state.livePreview.broadcastLabel, "broadcast button for $deviceClass")
        }
    }

    @Test
    fun missingLivePreviewFallsBackToTheIdleState() {
        val state = sample.withFamilyGating(
            family = GlassesFamilyProfiles.heyCyan,
            aiWakeWordRoute = AiWakeWordRoute.VOICE_QUESTION,
            isDebugBuild = false,
            livePreview = null,
        )
        assertEquals(LivePreviewUiState(), state.livePreview)
        assertEquals(false, state.showPullOtaTest, "the pull-mode OTA test is debug-only")
    }

    /** An iPhone family; the arguments are what its device class implements. */
    private fun iosDevice(
        deviceClass: DeviceClass,
        sync: MediaSyncTransport? = null,
        canSync: Boolean = sync != null,
        camera: Boolean = false,
        version: Boolean = false,
        wearing: Boolean = false,
        qualities: Set<Int> = emptySet(),
    ) = object : GlassesDevice {
        override val profile = GlassesFamilyProfiles.forClass(deviceClass)
        override val connection = object : GlassesConnectionControl {
            override fun scan() = Unit
            override fun reconnect() = Unit
            override fun disconnect() = Unit
        }
        override val mediaSync = sync
        override val canSyncMedia = canSync
        override val imageQualityChoices = qualities
        override val aiPhoto = if (camera) {
            object : AiPhotoCapture {
                override suspend fun requestAiPhoto() = true
            }
        } else {
            null
        }
        override val deviceInfo = if (version) {
            object : DeviceInfoReporting {
                override fun requestVersion() = Unit
                override fun syncTime() = Unit
            }
        } else {
            null
        }
        override val wearingDetection = if (wearing) WearingDetectionControl { } else null
    }

    private val sync = object : MediaSyncTransport {
        override fun requestMediaCount() = Unit
        override fun startSync() = Unit
        override fun stopSync() = Unit
    }

    /** The vendor panels follow the family; what Android alone has never shows, for any family. */
    @Test
    fun iosShowsTheFamilyPanelAndNothingAndroidOnly() {
        val ios = sample.copy(ota = OtaSectionUiState(canStart = false))
        DeviceClass.entries.forEach { deviceClass ->
            val visible = GlassesManagerGating.visibleActions(deviceClass)
            val state = ios.withIosFamilyGating(iosDevice(deviceClass, sync, camera = true, version = true))
            assertEquals(deviceClass == DeviceClass.HEY_CYAN, state.showHeyCyanControls, "HeyCyan panel for $deviceClass")
            assertEquals(deviceClass == DeviceClass.EYEVUE, state.showEyevueControls, "EyeVue panel for $deviceClass")
            assertEquals(Action.TUNEBUDS_CONTROLS in visible, state.showTuneBudsControls, "TuneBuds panel for $deviceClass")
            assertEquals(Action.META_RAYBAN_CONTROLS in visible, state.showMetaRaybanControls, "Meta panel for $deviceClass")
            assertEquals(deviceClass == DeviceClass.MEMOMIND, state.showMemoMindControls, "MemoMind panel for $deviceClass")
            assertEquals(Action.AI_WAKE_WORD_ROUTING in visible, state.showAiWakeWordRouting, "wake action for $deviceClass")
            assertEquals(Action.ADVANCED_DEVICE_INFO in visible, state.showAdvancedDeviceInfo, "device info for $deviceClass")
            assertEquals(sample.deviceInfoLabel, state.deviceInfoLabel)
            assertEquals(LivePreviewUiState(), state.livePreview)
            // Firmware: every family with updates installs them, with the note that this is new on the iPhone.
            assertEquals(Action.ADVANCED_OTA in visible, state.showAdvancedOta, "firmware section for $deviceClass")
            assertEquals(state.showAdvancedOta, state.familyOta != null, "never the HeyCyan file section for $deviceClass")
            assertEquals(state.showAdvancedOta, state.familyOta?.installsHere ?: false, "install for $deviceClass")
            assertEquals(state.showAdvancedOta, state.familyOta?.experimentalHere ?: false, "note for $deviceClass")
            assertEquals(
                listOf(false, false, false, false, false),
                listOf(
                    state.showAdvancedLocalAgent, state.showAdvancedDeveloperTools,
                    state.showSdkFirmwareUpdate, state.showMentraDisplayControls, state.wifiAdbDebug.isAvailable,
                ),
                "Android-only controls for $deviceClass",
            )
        }
    }

    @Test
    fun iosControlsAppearWithTheDevicesCapabilities() {
        val bare = sample.withIosFamilyGating(iosDevice(DeviceClass.EYEVUE))
        assertEquals(
            listOf(false, false, false, false, false),
            listOf(bare.showMediaSync, bare.showMediaCount, bare.showStorage, bare.imageQueryEnabled, bare.showCaptureSettings),
        )
        val full = sample.withIosFamilyGating(iosDevice(DeviceClass.EYEVUE, sync, camera = true, wearing = true))
        assertEquals(
            listOf(true, true, true, true, false),
            listOf(full.showMediaSync, full.showMediaCount, full.showStorage, full.imageQueryEnabled, full.showCaptureSettings),
            "the wearing switch waits for the state the glasses report",
        )
        assertEquals(
            true,
            sample.copy(wearingDetectionEnabled = false)
                .withIosFamilyGating(iosDevice(DeviceClass.EYEVUE, wearing = true)).showCaptureSettings,
        )
        val countOnly = sample.withIosFamilyGating(iosDevice(DeviceClass.TUNEBUDS, sync, canSync = false))
        assertEquals(listOf(false, true), listOf(countOnly.showMediaSync, countOnly.showMediaCount))
        assertEquals(false, countOnly.showAdvancedImageQuality, "one quality is no choice")
        assertEquals(
            true,
            sample.withIosFamilyGating(iosDevice(DeviceClass.TUNEBUDS, qualities = setOf(4, 5))).showAdvancedImageQuality,
        )
    }

    /** Mentra Live has no section of its own: its buttons follow what its device class implements. */
    @Test
    fun iosMentraLiveShowsOnlyTheButtonsItImplements() {
        val bare = iosDevice(DeviceClass.MENTRA_LIVE, sync, canSync = false, version = true)
        fun shown(device: GlassesDevice) = sample.withIosFamilyGating(device)
            .let { listOf(it.showSdkCameraControls, it.showMediaCount, it.showMediaSync, it.showSyncTime, it.showAdvancedDeviceVolume) }
        assertEquals(listOf(false, true, false, true, false), shown(bare))
        val full = object : GlassesDevice by bare {
            override val camera = CameraCapture { }
            override val recording = object : OnboardRecording {
                override fun toggleVideoRecording() = Unit
                override fun toggleAudioRecording() = Unit
            }
            override val volume = VolumeReporting { }
            override val canSyncMedia = true
            override val canSyncTime = false
            override val showsCameraControls = true
        }
        assertEquals(listOf(true, true, true, false, true), shown(full))
        assertEquals(false, sample.withIosFamilyGating(full).showAudioRecording)
        // Without a recorder there is no Video button, so no camera section either.
        val noVideo = object : GlassesDevice by full {
            override val recording: OnboardRecording? = null
        }
        assertEquals(false, sample.withIosFamilyGating(noVideo).showSdkCameraControls)
    }

    /** Android: only MoYoung gets the camera section with Sync; what its SDK cannot do stays hidden. */
    @Test
    fun androidMoyoungShowsTheControlsItsSdkHas() {
        fun android(deviceClass: DeviceClass) = sample.copy(deviceInfoLabel = "Firmware: 1").withFamilyGating(
            family = GlassesFamilyProfiles.forClass(deviceClass),
            aiWakeWordRoute = sample.aiWakeWordRoute,
            isDebugBuild = false,
            livePreview = LivePreviewUiState(isAvailable = true),
        )
        val moyoung = android(DeviceClass.MOYOUNG_W620)
        assertEquals(
            listOf(true, true, true, true, true, true, true, true, true),
            listOf(
                moyoung.livePreview.isAvailable, moyoung.showAdvancedOta, moyoung.showAiWakeWordRouting,
                moyoung.showSdkCameraControls, moyoung.showMediaSync, moyoung.showAdvancedControls, moyoung.showAdvancedDeviceInfo,
                moyoung.showAudioRecording, moyoung.showCaptureSettings,
            ),
        )
        assertEquals("Firmware: 1", moyoung.deviceInfoLabel)
        assertEquals(
            listOf(false, false, false),
            // Only official firmware: MoYoung files name neither their model nor a checksum.
            listOf(moyoung.showAdvancedDeviceVolume, moyoung.showAdvancedImageQuality, moyoung.familyOta?.installsFiles),
        )
        DeviceClass.entries.filter { it != DeviceClass.MOYOUNG_W620 }.forEach {
            assertEquals(false, android(it).showSdkCameraControls, "$it")
        }
    }

    /** The additions for the SDK glasses change nothing for the others. */
    @Test
    fun iosFamiliesWithTheirOwnSectionKeepTheirControls() {
        for (deviceClass in listOf(DeviceClass.HEY_CYAN, DeviceClass.EYEVUE, DeviceClass.TUNEBUDS)) {
            val state = sample.withIosFamilyGating(iosDevice(deviceClass, sync, camera = true, version = true))
            assertEquals(
                listOf(false, true, true, true, false),
                listOf(state.showSdkCameraControls, state.showSyncTime, state.showMediaSync, state.showMediaCount, state.showMentraDisplayControls),
                "$deviceClass",
            )
            assertEquals(null, state.metaRayban.photoToGalleryLabel)
        }
        val display = object : GlassesDevice by iosDevice(DeviceClass.EVEN_G2) {
            override val showsDisplayPanel = true
        }
        assertEquals(true, sample.withIosFamilyGating(display).showMentraDisplayControls)
    }

    /**
     * iOS has no Tasker: no Tasker provider (a saved one runs as Local) and no Local Agent.
     * Android keeps all three providers; its dashboard gating is pinned by the test above.
     */
    @Test
    fun iosHasNoTaskerProviderOrLocalAgent() {
        assertEquals(AgentProviderType.entries, AgentProviderAvailability.available(supportsTasker = true))
        val ios = AgentProviderAvailability.available(supportsTasker = false)
        assertEquals(listOf(AgentProviderType.LOCAL_AGENT, AgentProviderType.PRO_SUBSCRIPTION), ios)
        assertEquals(AgentProviderType.LOCAL_AGENT, AgentProviderAvailability.effective(AgentProviderType.TASKER, ios))
        assertEquals(AgentProviderType.TASKER, AgentProviderAvailability.effective(AgentProviderType.TASKER, AgentProviderType.entries))

        assertEquals(false, sample.withIosFamilyGating(iosDevice(DeviceClass.HEY_CYAN)).showAdvancedLocalAgent)
    }
}
