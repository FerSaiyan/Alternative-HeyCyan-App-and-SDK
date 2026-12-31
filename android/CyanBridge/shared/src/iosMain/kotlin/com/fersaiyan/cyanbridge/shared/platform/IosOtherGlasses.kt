package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.bridge.core.AiPhotoCapture
import com.fersaiyan.cyanbridge.bridge.core.BatteryReporting
import com.fersaiyan.cyanbridge.bridge.core.CameraCapture
import com.fersaiyan.cyanbridge.bridge.core.DeviceInfoReporting
import com.fersaiyan.cyanbridge.bridge.core.GlassesConnectionControl
import com.fersaiyan.cyanbridge.bridge.core.MediaSyncTransport
import com.fersaiyan.cyanbridge.bridge.core.OnboardRecording
import com.fersaiyan.cyanbridge.bridge.core.VolumeReporting
import com.fersaiyan.cyanbridge.bridge.core.WearingDetectionControl
import com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks
import com.fersaiyan.cyanbridge.shared.audio.PacketMicrophone
import com.fersaiyan.cyanbridge.shared.ble.IosBleManager
import com.fersaiyan.cyanbridge.shared.ble.IosTuneBudsSession
import com.fersaiyan.cyanbridge.shared.ble.SdkConnectionState
import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesActions
import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesListener
import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesRegistry
import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesStatus
import com.fersaiyan.cyanbridge.shared.ble.awaitAiPhoto
import com.fersaiyan.cyanbridge.shared.ble.awaitConnect
import com.fersaiyan.cyanbridge.shared.ble.awaitPerform
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesControlPanel
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfile
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.devices.GlassesManagerGating
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraDisplayAdapter
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraDisplayInput
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraDisplayPort
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraSdkModel
import com.fersaiyan.cyanbridge.bridge.core.BridgeError
import com.fersaiyan.cyanbridge.bridge.core.DeviceInfo
import com.fersaiyan.cyanbridge.bridge.core.DisplayOnlyAdapter
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridge
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridgeState
import com.fersaiyan.cyanbridge.bridge.core.GlassesCapability
import com.fersaiyan.cyanbridge.bridge.core.GlassesDeviceAdapter
import com.fersaiyan.cyanbridge.bridge.core.InputEvent
import com.fersaiyan.cyanbridge.shared.devices.meta.MetaDisplay
import com.fersaiyan.cyanbridge.shared.display.DisplayContent
import com.fersaiyan.cyanbridge.shared.display.DisplayInput
import com.fersaiyan.cyanbridge.shared.display.DisplayPriority
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardAction
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesMediaCounts
import com.fersaiyan.cyanbridge.shared.glasses.GlassesTransferUiState
import com.fersaiyan.cyanbridge.shared.glasses.MeizuMyvuUiState
import com.fersaiyan.cyanbridge.shared.glasses.MentraDisplayPanelCommand
import com.fersaiyan.cyanbridge.shared.glasses.MentraDisplayPanelLabels
import com.fersaiyan.cyanbridge.shared.glasses.MentraDisplayUiState
import com.fersaiyan.cyanbridge.shared.glasses.MetaRegistrationEvent
import com.fersaiyan.cyanbridge.shared.glasses.MetaRegistrationPhase
import com.fersaiyan.cyanbridge.shared.glasses.MetaRegistrationTracker
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungControlTexts
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungPhotoCheck
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungVersions
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungWake
import com.fersaiyan.cyanbridge.shared.ota.MoyoungCameraEvent
import com.fersaiyan.cyanbridge.shared.glasses.PrefsMetaRegistrationStore
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.action_copy
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_eyevue_command_failed
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_eyevue_not_connected
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_glasses_meizu_unsupported
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_glasses_meta_details
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_glasses_not_supported_ios
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_glasses_sync_stopped
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_other_display_clear
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_other_display_description
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_other_display_show_test
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_other_display_test_text
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_other_photo_not_saved
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_other_photo_saved
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_other_photo_to_gallery
import com.fersaiyan.cyanbridge.shared.generated.resources.meta_setup_dev_mode_lost
import org.jetbrains.compose.resources.getString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.Foundation.NSData

/** What the glasses sessions need from the app controller. */
internal interface IosGlassesHost {
    val dashboard: GlassesDashboardUiState

    /** The shared BLE link is up. */
    val isBleConnected: Boolean

    fun updateDashboard(transform: (GlassesDashboardUiState) -> GlassesDashboardUiState)

    /** A photo from the glasses: answer it as an image question. */
    fun onGlassesPhoto(bytes: ByteArray)

    /** The glasses' AI button or capture gesture; [gesture] is the SDK's press type ("short", "long", "double"). */
    fun onGlassesButton(gesture: String)

    /**
     * The glasses' own assistant woke up (EyeVue's AI wake word, TuneBuds' AI chat) and the phone answers instead
     * (Android GlassesQuestions.handleAiWakeWordActivation); [release] ends what the glasses started.
     */
    fun onGlassesWake(source: String, release: suspend () -> Unit)

    /** An SDK-driven connection (MoYoung, Meta, Mentra) came up or went down. */
    fun onSdkConnectionChanged(connected: Boolean)
}

/**
 * The glasses beyond HeyCyan (QCSDK) and Eyevue on iOS, one [IosGlassesDevice] per family:
 * - TuneBuds: AB Mate over BLE ([IosTuneBudsSession]), [tuneBudsDevice];
 * - MoYoung, Meta Ray-Ban, Mentra Live: their Swift SDKs ([SdkGlassesBridge]), [sdkDevice];
 * - Meizu MYVU: not drivable on iOS (its app relay is RFCOMM-only), so the card explains that and
 *   the assistant runs over the glasses' Bluetooth audio, [meizuDevice].
 * This class keeps the link of the selected class (the SDK listener, the TuneBuds session).
 */
internal class IosOtherGlasses(
    private val bleManager: IosBleManager,
    private val scope: CoroutineScope,
    private val host: IosGlassesHost,
    /** Pairing scan, reconnect and BLE disconnect of the app controller. */
    private val bleConnection: GlassesConnectionControl,
) {
    var deviceClass: DeviceClass = DeviceClass.UNKNOWN
        private set

    private val tuneBudsGlasses =
        IosTuneBudsGlasses(bleManager, scope, host, bleConnection, isSelected = { deviceClass == DeviceClass.TUNEBUDS })
    val tuneBuds: IosTuneBudsSession get() = tuneBudsGlasses.tuneBuds

    /** The SDK bridge of the selected class, when it is an SDK-driven class built into this app. */
    val sdkBridge: SdkGlassesBridge? get() = SdkGlassesRegistry.bridgeFor(deviceClass)

    var isSdkConnected: Boolean = false
        private set

    private val moyoungSync = IosMoyoungMediaSync(scope, host, bridge = { sdkBridge }, isConnected = { isSdkConnected })

    private val mentraLive = IosMentraLiveControls(
        scope, host,
        bridge = { SdkGlassesRegistry.bridgeFor(DeviceClass.MENTRA_LIVE) },
        isConnected = { deviceClass == DeviceClass.MENTRA_LIVE && isSdkConnected },
    )

    private val mentraLiveVideo = IosMentraLiveVideo(
        bridge = { SdkGlassesRegistry.bridgeFor(DeviceClass.MENTRA_LIVE) },
        isConnected = { deviceClass == DeviceClass.MENTRA_LIVE && isSdkConnected },
        isRecording = { mentraLive.isRecording },
        isSyncing = { mentraLive.sync.isRunning },
    )

    private val moyoungLiveVideo = IosMoyoungLiveVideo(
        bridge = { SdkGlassesRegistry.bridgeFor(DeviceClass.MOYOUNG_W620) },
        isConnected = { deviceClass == DeviceClass.MOYOUNG_W620 && isSdkConnected },
        isRecording = { host.dashboard.isVideoRecording || host.dashboard.isAudioRecording },
        isSyncing = { moyoungSync.isRunning },
    )

    private val moyoungWake = MoyoungWake()
    private var onMoyoungAudio: ((ByteArray) -> Unit)? = null

    /** MoYoung's plain microphone, in EyeVue's 40-byte Opus packets. */
    private val moyoungMicrophone = object : PacketMicrophone {
        override val isAvailable: Boolean get() = deviceClass == DeviceClass.MOYOUNG_W620 && isSdkConnected

        override val isPhotoPending: Boolean get() = metaPhotoPending

        override suspend fun startBleMicrophone(onPacket: (ByteArray) -> Unit): Boolean {
            val bridge = sdkBridge?.takeIf { isAvailable } ?: return false
            onMoyoungAudio = onPacket
            return bridge.awaitPerform(SdkGlassesActions.START_MICROPHONE).isSuccess
        }

        override suspend fun stopBleMicrophone() {
            onMoyoungAudio = null
            sdkBridge?.takeIf { isAvailable }?.awaitPerform(SdkGlassesActions.STOP_MICROPHONE)
        }
    }

    private fun attachMoyoungMicrophone() {
        if (moyoungMicrophone.isAvailable) {
            IosGlassesVoiceStream.packetMicrophone = moyoungMicrophone
        } else if (IosGlassesVoiceStream.packetMicrophone === moyoungMicrophone) {
            IosGlassesVoiceStream.packetMicrophone = null
        }
    }

    /** Some MoYoung models have a display, which their SDK does not know. */
    private val moyoungDisplay = IosMoyoungDisplay(scope)

    private fun attachMoyoungDisplay() {
        val bridge = sdkBridge
        if (deviceClass == DeviceClass.MOYOUNG_W620 && isSdkConnected && bridge != null) {
            moyoungDisplay.connect { bridge.awaitPerform(SdkGlassesActions.GLASSES_IDENTIFIER).getOrNull() }
        } else {
            moyoungDisplay.disconnect()
        }
    }

    /** Ray-Ban Display: Swift draws the views; [SdkGlassesStatus.META_DISPLAY_ACTIVE] tells when it can. */
    private val metaDisplayAdapter = DisplayOnlyAdapter(
        MetaDisplay.ADAPTER_ID, "Ray-Ban Display",
        MetaDisplay(
            clearGlasses = { performMeta(SdkGlassesActions.CLEAR_DISPLAY, "") },
            draw = { view -> performMeta(SdkGlassesActions.META_DISPLAY_VIEW, MetaDisplay.json(view)) },
        ),
    )

    private suspend fun performMeta(action: String, argument: String) {
        val bridge = SdkGlassesRegistry.bridgeFor(DeviceClass.META_RAYBAN) ?: throw BridgeError.NotConnected()
        bridge.awaitPerform(action, argument).getOrThrow()
    }

    /** The glasses' own assistant woke up; the phone answers instead. */
    private fun onMoyoungAssistant() {
        if (!moyoungWake.isNew(platformElapsedRealtimeMillis()) || IosGlassesVoiceStream.isCapturing) return
        host.onGlassesWake("moyoung") { sdkBridge?.awaitPerform(SdkGlassesActions.EXIT_ASSISTANT) }
    }

    /** The SDK connection as a bridge state, for the Mentra display adapters. */
    private val sdkBridgeState = MutableStateFlow<GlassesBridgeState>(GlassesBridgeState.Disconnected)

    /**
     * Hybrid Meta registration (see MetaRegistration.kt). iOS DAT does not expose isDevMode,
     * so the path is only known for an app id of "0", where it can only be Developer Mode.
     */
    private var metaAppIdConfigured = false
    private var metaTracker = MetaRegistrationTracker(PrefsMetaRegistrationStore(), metaAppIdConfigured)

    private fun metaPhase(label: String): MetaRegistrationPhase = when (label) {
        "Registered" -> MetaRegistrationPhase.REGISTERED
        "Registering" -> MetaRegistrationPhase.REGISTERING
        else -> MetaRegistrationPhase.NOT_REGISTERED
    }

    private fun onMetaRegistration(label: String) {
        val event = metaTracker.onPhase(metaPhase(label)) { null }
        PlatformLogger.i(TAG, "Meta registration=$label path=${metaTracker.recordedPath} event=$event")
        if (event == MetaRegistrationEvent.DeveloperModeLost) {
            scope.launch { IosAssistantVoice.say(getString(Res.string.meta_setup_dev_mode_lost)) }
        }
    }

    private val sdkListener = object : SdkGlassesListener {
        override fun onConnectionChanged(state: Int, label: String) {
            val connected = state == SdkConnectionState.CONNECTED
            host.updateDashboard {
                it.copy(
                    connectionLabel = when (state) {
                        SdkConnectionState.CONNECTED -> "Connected"
                        SdkConnectionState.CONNECTING -> "Connecting"
                        else -> "Disconnected"
                    },
                    agentStatus = label.ifBlank { it.agentStatus },
                )
            }
            sdkBridgeState.value = when (state) {
                SdkConnectionState.CONNECTED -> GlassesBridgeState.Connected
                SdkConnectionState.CONNECTING -> GlassesBridgeState.Connecting
                else -> GlassesBridgeState.Disconnected
            }
            if (connected != isSdkConnected) {
                isSdkConnected = connected
                if (!connected) mentraLive.onDisconnected()
                if (!connected && deviceClass == DeviceClass.MOYOUNG_W620) host.updateDashboard {
                    it.copy(isVideoRecording = false, isAudioRecording = false, wearingDetectionEnabled = null)
                }
                readMoyoungVersions()
                attachMoyoungMicrophone()
                attachMoyoungDisplay()
                host.onSdkConnectionChanged(connected)
                showPanel()
            }
        }

        override fun onBattery(level: Int, charging: Boolean) {
            host.updateDashboard { it.copy(batteryPercent = level) }
        }

        override fun onMediaCounts(photos: Int, videos: Int, audio: Int) {
            host.updateDashboard {
                it.copy(
                    storageLabel = "$photos photos / $videos videos / $audio audio",
                    mediaCounts = GlassesMediaCounts(photos, videos, audio),
                )
            }
        }

        override fun onAiImage(data: NSData) {
            host.onGlassesPhoto(data.toKotlinBytes())
        }

        override fun onButton(gesture: String) {
            PlatformLogger.i(TAG, "Glasses button: $gesture")
            if (MentraSdkModel.forClass(deviceClass)?.hasDisplay != true) return host.onGlassesButton(gesture)
            // Mentra display glasses: taps and swipes work on what is shown, a long press asks (as on Android).
            val input = MentraDisplayInput.touch(gesture) ?: return
            if (GlassesBridge.onInputEvent(MentraDisplayAdapter.ADAPTER_ID, input) == DisplayInput.Ask) host.onGlassesButton(gesture)
        }

        override fun onMicrophoneAudio(data: NSData) {
            onMoyoungAudio?.invoke(data.toKotlinBytes())
        }

        override fun onStatus(key: String, value: String) {
            if (key == SdkGlassesStatus.ASSISTANT_SPEECH) return onMoyoungAssistant()
            if (key == SdkGlassesStatus.META_DISPLAY_PRESS) {
                MetaDisplay.inputFor(value)?.let(GlassesBridge.display::onInput)
                return
            }
            if (key == SdkGlassesStatus.META_DISPLAY_ACTIVE) metaDisplayAdapter.setReady(value == "true")
            if (key == SdkGlassesStatus.CAMERA_FIRMWARE) {
                PlatformLogger.i(TAG, "Camera firmware: $value")
                MoyoungCameraEvent.parse(value)?.let { moyoungFirmware.onCameraFirmware?.invoke(it) }
                return
            }
            host.updateDashboard { state ->
                val meta = state.metaRayban
                when (key) {
                    SdkGlassesStatus.VIDEO_RECORDING -> state.copy(isVideoRecording = value == "true")
                    SdkGlassesStatus.AUDIO_RECORDING -> state.copy(isAudioRecording = value == "true")
                    SdkGlassesStatus.WEARING_DETECTION -> state.copy(wearingDetectionEnabled = value == "true")
                    SdkGlassesStatus.META_REGISTRATION -> {
                        onMetaRegistration(value)
                        state.copy(
                            metaRayban = meta.copy(
                                registrationLabel = value,
                                canRegister = value != "Registered",
                                canUnregister = value == "Registered",
                                registrationPath = metaTracker.recordedPath,
                                showSetupChoice = true,
                                registrationPhase = metaPhase(value),
                                appIdConfigured = metaAppIdConfigured,
                            ),
                        )
                    }
                    SdkGlassesStatus.META_APP_ID_CONFIGURED -> {
                        val configured = value == "true"
                        // Sent once by the bridge before the registration state.
                        if (configured != metaAppIdConfigured) {
                            metaAppIdConfigured = configured
                            metaTracker = MetaRegistrationTracker(PrefsMetaRegistrationStore(), configured)
                        }
                        state.copy(metaRayban = meta.copy(appIdConfigured = configured))
                    }
                    SdkGlassesStatus.META_DEVICE_NAME -> state.copy(metaRayban = meta.copy(selectedDeviceName = value.ifBlank { null }))
                    SdkGlassesStatus.META_DEVICE_COUNT -> state.copy(
                        metaRayban = meta.copy(availableDeviceCount = value.toIntOrNull() ?: 0),
                    )
                    SdkGlassesStatus.META_AI_INSTALLED -> state.copy(metaRayban = meta.copy(metaAiInstalled = value == "true"))
                    SdkGlassesStatus.META_DISPLAY_CAPABLE -> state.copy(metaRayban = meta.copy(displayCapable = value == "true"))
                    SdkGlassesStatus.META_DISPLAY_ACTIVE -> state.copy(metaRayban = meta.copy(displayActive = value == "true"))
                    SdkGlassesStatus.ERROR -> state.copy(
                        agentLastError = value,
                        metaRayban = if (deviceClass == DeviceClass.META_RAYBAN) meta.copy(lastError = value) else meta,
                    )
                    else -> state
                }
            }
        }
    }

    fun select(deviceClass: DeviceClass) {
        if (this.deviceClass == deviceClass) return
        sdkBridge?.let { previous ->
            if (isSdkConnected) previous.disconnect()
            previous.setListener(null)
        }
        if (isSdkConnected) {
            isSdkConnected = false
            readMoyoungVersions()
            attachMoyoungMicrophone()
            attachMoyoungDisplay()
            metaDisplayAdapter.setReady(false)
            host.onSdkConnectionChanged(false)
        }
        this.deviceClass = deviceClass
        IosPhotoFirst.isPending = if (deviceClass == DeviceClass.META_RAYBAN) metaPhotoIsPending else null
        sdkBridge?.setListener(sdkListener)
        showPanel()
        if (deviceClass == DeviceClass.MEIZU_MYVU) {
            scope.launch {
                val notSupported = getString(Res.string.i18n_ios_glasses_not_supported_ios)
                val unsupported = getString(Res.string.i18n_ios_glasses_meizu_unsupported)
                host.updateDashboard {
                    it.copy(
                        meizuMyvu = MeizuMyvuUiState(
                            connectionLabel = notSupported,
                            protocolState = "UNAVAILABLE",
                            lastError = unsupported,
                            canConnect = false,
                            canDisconnect = false,
                            canSend = false,
                        ),
                    )
                }
            }
        }
    }

    /** Of the connected MoYoung glasses, for the usage census and support reports. */
    private var moyoungVersions: MoyoungVersions? = null
    private var moyoungVersionsJob: Job? = null

    /** The connection came up or went down: forgets the versions, and asks for them again when MoYoung glasses are there. */
    private fun readMoyoungVersions() {
        moyoungVersionsJob?.cancel()
        moyoungVersions = null
        if (!isSdkConnected || deviceClass != DeviceClass.MOYOUNG_W620) return
        val bridge = sdkBridge ?: return
        moyoungVersionsJob = scope.launch {
            delay(MOYOUNG_VERSIONS_DELAY_MS)
            askMoyoungVersions(bridge)
        }
    }

    /** Null without an answer; what was known stays. */
    private suspend fun askMoyoungVersions(bridge: SdkGlassesBridge): MoyoungVersions? =
        bridge.awaitPerform(SdkGlassesActions.VERSION).getOrNull()?.let(MoyoungVersions::parse)?.also { moyoungVersions = it }

    /** For firmware updates ([iosMoyoungOta]). */
    val moyoungFirmware: IosMoyoungConnection = object : IosMoyoungConnection {
        override val bridge: SdkGlassesBridge? get() = sdkBridge.takeIf { deviceClass == DeviceClass.MOYOUNG_W620 }
        override val isConnected: Boolean get() = bridge != null && isSdkConnected
        override val versions: MoyoungVersions? get() = moyoungVersions
        override val batteryPercent: Int? get() = host.dashboard.batteryPercent
        override var onCameraFirmware: ((MoyoungCameraEvent) -> Unit)? = null

        override suspend fun readVersions(): MoyoungVersions? = bridge?.takeIf { isSdkConnected }?.let { askMoyoungVersions(it) }
    }

    /** A photo for a question about it is on its way: Meta's video and the call microphone do not run together. */
    private var metaPhotoPending = false
    private val metaPhotoIsPending = { metaPhotoPending }

    /** The texts and buttons of the selected family's own panel. */
    private fun showPanel() {
        val selected = deviceClass
        scope.launch {
            if (selected == DeviceClass.META_RAYBAN) {
                val label = getString(Res.string.ios_other_photo_to_gallery)
                host.updateDashboard { it.copy(metaRayban = it.metaRayban.copy(photoToGalleryLabel = label)) }
            } else if (MentraSdkModel.forClass(selected)?.hasDisplay == true) {
                val labels = MentraDisplayPanelLabels(
                    description = getString(Res.string.ios_other_display_description),
                    showTestText = getString(Res.string.ios_other_display_show_test),
                    clearDisplay = getString(Res.string.ios_other_display_clear),
                    // iOS apps cannot read other apps' notifications.
                    forwardNotificationsOn = "",
                    forwardNotificationsOff = "",
                )
                host.updateDashboard {
                    it.copy(mentraDisplay = MentraDisplayUiState(title = selected.displayName(), canSend = isSdkConnected, labels = labels))
                }
            }
        }
    }

    /** Selected class whose glasses are driven by a Swift SDK rather than the shared BLE manager. */
    val usesSdk: Boolean get() = deviceClass in SDK_CLASSES

    /** Message for the dashboard when the SDK for the selected class was not built into the app. */
    fun missingSdkMessage(): String? = when {
        !usesSdk || sdkBridge != null -> null
        deviceClass == DeviceClass.MOYOUNG_W620 ->
            "MoYoung glasses need a device build with the MoYoung SDK (run ios/scripts/fetch_moyoung_sdk.sh)"
        MentraSdkModel.forClass(deviceClass)?.onIos == false ->
            "${deviceClass.displayName()} needs the Android app: the Mentra SDK's iOS package leaves out its driver"
        else -> "${deviceClass.displayName()} needs a device build of the iOS app"
    }

    suspend fun connectSdk(identifier: String, name: String): Result<String> {
        val bridge = sdkBridge ?: return Result.failure(IllegalStateException(missingSdkMessage() ?: "SDK unavailable"))
        sdkListener.onConnectionChanged(SdkConnectionState.CONNECTING, "")
        return bridge.awaitConnect(identifier, name).onFailure { error ->
            sdkListener.onConnectionChanged(SdkConnectionState.DISCONNECTED, "")
            host.updateDashboard { it.copy(agentLastError = error.message ?: "Connection failed") }
        }
    }

    fun disconnectSdk() {
        sdkBridge?.disconnect()
        sdkListener.onConnectionChanged(SdkConnectionState.DISCONNECTED, "")
    }

    /** BLE link up for a TuneBuds selection. */
    suspend fun onBleConnected() {
        if (deviceClass == DeviceClass.TUNEBUDS) tuneBudsGlasses.onConnected()
    }

    /** TuneBuds over BLE ([IosTuneBudsGlasses]). */
    val tuneBudsDevice: IosGlassesDevice get() = tuneBudsGlasses

    private val sdkDevices: Map<DeviceClass, IosGlassesDevice> =
        SDK_CLASSES.associateWith { SdkGlasses(GlassesFamilyProfiles.forClass(it)) }

    /** MoYoung, Meta Ray-Ban or Mentra Live over the SDK bridge of the selected class. */
    fun sdkDevice(deviceClass: DeviceClass): IosGlassesDevice = sdkDevices.getValue(deviceClass)

    /** Meizu MYVU: only the panel, which explains why iOS cannot drive the display. */
    val meizuDevice: IosGlassesDevice = MeizuGlasses()

    private inner class SdkGlasses(override val profile: GlassesFamilyProfile) : IosGlassesDevice {
        override val displayAdapter: GlassesDeviceAdapter? = when (profile.deviceClass) {
            DeviceClass.META_RAYBAN -> metaDisplayAdapter
            DeviceClass.MOYOUNG_W620 -> moyoungDisplay.adapter
            // Text through the bridge's display actions (Android: MentraLiveManager).
            else -> MentraSdkModel.forClass(profile.deviceClass)?.takeIf { it.hasDisplay }?.let { MentraDisplayAdapter(BridgeDisplayPort(it)) }
        }

        override val connection = object : GlassesConnectionControl {
            override fun scan() = bleConnection.scan()

            override fun reconnect() = bleConnection.reconnect()

            override fun disconnect() = disconnectSdk()
        }
        override val isLinked: Boolean get() = isSdkConnected
        override val reportedFirmware: String? get() = moyoungVersions?.firmware?.takeIf { isMoyoung }
        override val reportedCameraFirmware: String? get() = moyoungVersions?.camera?.takeIf { isMoyoung }
        override val aiPhotoUnavailableMessage: String
            get() = missingSdkMessage() ?: IMAGE_QUESTION_NEEDS_GLASSES

        private fun withBridge(block: (SdkGlassesBridge) -> Unit) {
            val bridge = sdkBridge ?: return showError(missingSdkMessage() ?: "SDK unavailable")
            block(bridge)
        }

        /** Runs an SDK action and shows its answer. */
        private fun perform(action: GlassesDashboardAction, name: String) = withBridge { bridge ->
            scope.launch {
                bridge.awaitPerform(name, "")
                    .onSuccess { value ->
                        if (value.isBlank()) return@onSuccess
                        if (action == GlassesDashboardAction.RequestVersion) {
                            host.updateDashboard { it.copy(deviceInfoLabel = value, agentLastError = value) }
                        } else if (action == GlassesDashboardAction.MetaSendDiagnostics) {
                            IosMediaPlatform.showCopyAlert(
                                getString(Res.string.i18n_ios_glasses_meta_details),
                                value,
                                getString(Res.string.action_copy),
                                value,
                            )
                        } else {
                            host.updateDashboard { it.copy(agentLastError = value) }
                        }
                    }
                    .onFailure { showError(it.message ?: "Glasses command failed") }
            }
        }

        /** Mentra Live's own controls; null for the other SDK glasses. */
        private val live: IosMentraLiveControls? = mentraLive.takeIf { profile.deviceClass == DeviceClass.MENTRA_LIVE }

        override val camera: CameraCapture = when (profile.deviceClass) {
            DeviceClass.MENTRA_LIVE -> mentraLive.camera
            DeviceClass.META_RAYBAN -> CameraCapture(::photoToGallery)
            DeviceClass.MOYOUNG_W620 -> CameraCapture(::moyoungPhoto)
            else -> CameraCapture { perform(GlassesDashboardAction.CapturePhoto, SdkGlassesActions.CAPTURE_PHOTO) }
        }

        private val isMoyoung = profile.deviceClass == DeviceClass.MOYOUNG_W620

        /** Runs [command] on connected MoYoung glasses; its text, if any, is shown. */
        private fun onMoyoung(command: suspend (SdkGlassesBridge) -> String?) = withBridge { bridge ->
            scope.launch {
                val text = if (isSdkConnected) command(bridge) else MoyoungControlTexts.notConnected()
                text?.let(::showError)
            }
        }

        /** The photo stays on the glasses; the SDK does not say whether they took it ([MoyoungPhotoCheck]). */
        private fun moyoungPhoto() = onMoyoung { bridge ->
            suspend fun count() = bridge.awaitPerform(SdkGlassesActions.MEDIA_COUNT).getOrNull()?.toIntOrNull()
            val before = count()
            bridge.awaitPerform(SdkGlassesActions.CAPTURE_PHOTO)
            val taken = MoyoungPhotoCheck.wasTaken(before, ::count) { delay(MoyoungPhotoCheck.CHECK_EVERY_MS) }
            bridge.requestMediaCounts()
            MoyoungControlTexts.photo(taken)
        }

        private val moyoungRecording = object : OnboardRecording {
            override fun toggleVideoRecording() = onMoyoung { bridge ->
                val action = if (host.dashboard.isVideoRecording) SdkGlassesActions.STOP_VIDEO else SdkGlassesActions.START_VIDEO
                val done = bridge.awaitPerform(action).isSuccess
                if (done) host.updateDashboard { it.copy(isVideoRecording = action == SdkGlassesActions.START_VIDEO) }
                if (done) null else MoyoungControlTexts.commandFailed()
            }

            override fun toggleAudioRecording() = onMoyoung { bridge ->
                val action = if (host.dashboard.isAudioRecording) SdkGlassesActions.STOP_AUDIO else SdkGlassesActions.START_AUDIO
                val done = bridge.awaitPerform(action).isSuccess
                if (done) host.updateDashboard { it.copy(isAudioRecording = action == SdkGlassesActions.START_AUDIO) }
                if (done) null else MoyoungControlTexts.commandFailed()
            }
        }

        private val moyoungWearing = WearingDetectionControl { enabled ->
            onMoyoung { bridge ->
                val done = bridge.awaitPerform(SdkGlassesActions.SET_WEARING_DETECTION, enabled.toString()).isSuccess
                if (done) null else MoyoungControlTexts.commandFailed()
            }
        }

        override val wearingDetection: WearingDetectionControl? get() = moyoungWearing.takeIf { isMoyoung && sdkBridge != null }

        /** A photo Meta glasses take for an app is not in their own gallery, so it is stored here. */
        private fun photoToGallery() = withBridge { bridge ->
            scope.launch {
                bridge.awaitAiPhoto()
                    .onSuccess { photo ->
                        val saved = IosGlassesPhotoSaver.save(photo.toKotlinBytes(), "Meta")
                        showError(getString(if (saved) Res.string.ios_other_photo_saved else Res.string.ios_other_photo_not_saved))
                    }
                    .onFailure { showError("Glasses photo failed: ${it.message}") }
            }
        }

        override val recording: OnboardRecording? get() = if (isMoyoung) moyoungRecording else live?.recording

        override val volume: VolumeReporting? get() = live?.volume

        override val liveVideo: com.fersaiyan.cyanbridge.shared.media.video.GlassesLiveVideoSource?
            get() = when {
                sdkBridge == null -> null
                live != null -> mentraLiveVideo
                isMoyoung -> moyoungLiveVideo
                else -> null
            }

        override val showsCameraControls: Boolean get() = (isMoyoung || live != null) && sdkBridge != null

        /** The Mentra SDK sets the clock itself at every connection and offers no call for it. */
        override val canSyncTime: Boolean get() = live == null

        override val showsDisplayPanel: Boolean get() = displayAdapter is MentraDisplayAdapter && sdkBridge != null

        override val battery = object : BatteryReporting {
            override val pollsPeriodically: Boolean = false

            override fun requestBattery() = withBridge { it.requestBattery() }

            override fun refreshAfterSelection() = Unit
        }

        override val deviceInfo = object : DeviceInfoReporting {
            override fun requestVersion() = perform(GlassesDashboardAction.RequestVersion, SdkGlassesActions.VERSION)

            override fun syncTime() = perform(GlassesDashboardAction.SyncTime, SdkGlassesActions.SYNC_TIME)
        }

        override val canSyncMedia: Boolean
            get() = (profile.deviceClass == DeviceClass.MOYOUNG_W620 || live != null) && sdkBridge != null

        override val mediaSync = object : MediaSyncTransport {
            override fun requestMediaCount() = live?.requestMediaCount() ?: withBridge { it.requestMediaCounts() }

            override fun startSync() = when {
                !canSyncMedia -> showError(IOS_CONTROL_NOT_IMPLEMENTED)
                live != null -> live.sync.start()
                else -> moyoungSync.start()
            }

            override fun stopSync() = when {
                !canSyncMedia -> showSyncStopped()
                live != null -> live.sync.stop()
                else -> moyoungSync.stop()
            }
        }

        /** The photo arrives through [IosGlassesHost.onGlassesPhoto]. */
        override val aiPhoto = object : AiPhotoCapture {
            override suspend fun requestAiPhoto(): Boolean {
                if (sdkBridge == null) return false
                metaPhotoPending = true
                scope.launch {
                    val photo = takePhoto()
                    photo.onSuccess { host.onGlassesPhoto(it) }.onFailure { error ->
                        // Ends the question that waits for this photo.
                        IosPhotoQuestionWait.photoFailed("${profile.deviceClass.name.lowercase()}: ${error.message}")
                        showError("Glasses photo failed: ${error.message}")
                    }
                }
                return true
            }
        }

        override val canTakeAiPhoto: Boolean get() = sdkBridge != null

        private suspend fun takePhoto(): Result<ByteArray> {
            val bridge = sdkBridge ?: return Result.failure(IllegalStateException(missingSdkMessage() ?: "SDK unavailable"))
            metaPhotoPending = true
            try {
                return bridge.awaitAiPhoto().map { it.toKotlinBytes() }
            } finally {
                metaPhotoPending = false
            }
        }

        /**
         * SMART questions about the view take one photo. Meta's is taken after the user spoke, as on Android: its short
         * camera video and the call microphone do not run together. Mentra Live sends its photo over Bluetooth LE; so does
         * MoYoung, whose microphone uses the same link and waits for it, as EyeVue's.
         */
        private val hooks: IosQuestionPhotoHooks? = when (profile.deviceClass) {
            DeviceClass.META_RAYBAN, DeviceClass.MENTRA_LIVE, DeviceClass.MOYOUNG_W620 -> IosQuestionPhotoHooks(
                takePhoto = {
                    takePhoto().onFailure { PlatformLogger.w(TAG, "Question photo failed: ${it.message}") }.getOrNull()
                },
                photoWhileListening = profile.deviceClass == DeviceClass.MENTRA_LIVE,
                timeoutMs = QUESTION_PHOTO_TIMEOUT_MS,
            )
            else -> null
        }

        /** Meta opens its session for the photo, so being registered is enough. */
        override val assistantHooks: AssistantGlassesHooks
            get() {
                val ready = isLinked || profile.deviceClass == DeviceClass.META_RAYBAN &&
                    host.dashboard.metaRayban.registrationPhase == MetaRegistrationPhase.REGISTERED
                return hooks?.takeIf { sdkBridge != null && ready } ?: AssistantGlassesHooks.None
            }

        /** Meta: Live's camera video is open ([captureLiveStill]) / failed to open in this Live session. */
        private var liveVideoOpen = false
        private var liveVideoFailed = false

        /**
         * Meta (Android GeminiLiveVisionController.startMetaLiveFrames): Live opens the glasses' camera video once and
         * takes each turn's still from it, with no photo per turn. Null for the other SDK glasses, or when the video
         * does not open (Live then asks for the AI photo, as before).
         */
        override suspend fun captureLiveStill(): ByteArray? {
            if (profile.deviceClass != DeviceClass.META_RAYBAN || liveVideoFailed) return null
            val bridge = sdkBridge ?: return null
            if (!liveVideoOpen) {
                val opened = bridge.awaitPerform(SdkGlassesActions.META_LIVE_VIDEO_START)
                if (opened.isFailure) {
                    liveVideoFailed = true
                    PlatformLogger.w(TAG, "Meta Live video did not open (${opened.exceptionOrNull()?.message}); Live takes photos")
                    return null
                }
                liveVideoOpen = true
                PlatformLogger.i(TAG, "Meta Live video open: each turn's still is its latest frame")
            }
            return bridge.awaitAiPhoto()
                .onFailure { PlatformLogger.w(TAG, "Meta Live frame failed: ${it.message}") }
                .getOrNull()?.toKotlinBytes()
        }

        override fun endLiveStills() {
            liveVideoFailed = false
            if (!liveVideoOpen) return
            liveVideoOpen = false
            val bridge = sdkBridge ?: return
            scope.launch {
                bridge.awaitPerform(SdkGlassesActions.META_LIVE_VIDEO_STOP)
                PlatformLogger.i(TAG, "Meta Live video closed")
            }
        }

        /** The Mentra display panel's test text and clear, through the adapter the answers use. */
        private fun handleDisplayPanel(command: MentraDisplayPanelCommand): Boolean {
            if (displayAdapter == null) return false
            scope.launch {
                val result = when (command) {
                    MentraDisplayPanelCommand.SHOW_TEST_TEXT -> GlassesBridge.display.show(
                        "test",
                        DisplayContent.Status(getString(Res.string.ios_other_display_test_text, profile.deviceClass.displayName())),
                        DisplayPriority.ALERT,
                    )
                    MentraDisplayPanelCommand.CLEAR_DISPLAY -> Result.success(GlassesBridge.display.clearAll())
                    MentraDisplayPanelCommand.TOGGLE_NOTIFICATION_FORWARDING -> return@launch
                }
                result.onFailure { error ->
                    PlatformLogger.w(TAG, "Display $command failed: ${error.message}")
                    showError(getString(if (isSdkConnected) Res.string.i18n_ios_eyevue_command_failed else Res.string.i18n_ios_eyevue_not_connected))
                }
            }
            return true
        }

        /** The Meta panel: registration through the Meta AI app, the photo button and the diagnostics sheet. */
        override fun handlePanelAction(action: GlassesDashboardAction): Boolean {
            if (action is GlassesDashboardAction.MentraDisplayPanel) return handleDisplayPanel(action.command)
            if (profile.controlPanel != GlassesControlPanel.META_RAYBAN) return false
            if (action == GlassesDashboardAction.MetaCapturePhoto) {
                photoToGallery()
                return true
            }
            if (action == GlassesDashboardAction.MetaRegister || action == GlassesDashboardAction.MetaOpenPairing) {
                // Never register while registered or between states (it resets Meta's dev-mode value).
                val phase = host.dashboard.metaRayban.registrationPhase
                // Registered: the pairing issue's "Update in Meta AI" (Android's pairing screen opens Meta AI's update
                // page). The bridge opens the update the glasses asked for, and does nothing without one.
                if (action == GlassesDashboardAction.MetaOpenPairing && phase == MetaRegistrationPhase.REGISTERED) {
                    perform(action, SdkGlassesActions.META_OPEN_UPDATE)
                    return true
                }
                if (!PrefsMetaRegistrationStore().ageConfirmed) {
                    PlatformLogger.i(TAG, "Not starting Meta registration: the 18+ confirmation is not ticked")
                    return true
                }
                if (!metaTracker.beginRegistration(phase)) {
                    PlatformLogger.i(TAG, "Not starting Meta registration while $phase")
                    return true
                }
                // iOS DAT has no dev-mode value to wait for.
                metaTracker.registrationUiClosed()
            }
            if (action == GlassesDashboardAction.MetaUnregister) {
                metaTracker.beginUnregistration(host.dashboard.metaRayban.registrationPhase)
            }
            val name = when (action) {
                GlassesDashboardAction.MetaRegister, GlassesDashboardAction.MetaOpenPairing -> SdkGlassesActions.META_REGISTER
                GlassesDashboardAction.MetaUnregister -> SdkGlassesActions.META_UNREGISTER
                GlassesDashboardAction.MetaOpenMetaAi -> SdkGlassesActions.META_OPEN_META_AI
                GlassesDashboardAction.MetaSendDiagnostics -> SdkGlassesActions.META_DIAGNOSTICS
                GlassesDashboardAction.MetaStartDisplay -> SdkGlassesActions.META_DISPLAY_START
                GlassesDashboardAction.MetaStopDisplay -> SdkGlassesActions.META_DISPLAY_STOP
                else -> return false
            }
            perform(action, name)
            return true
        }
    }

    /** A Mentra display model over the Swift bridge of the selected class. */
    private inner class BridgeDisplayPort(private val model: MentraSdkModel) : MentraDisplayPort {
        override val displayModel: MentraSdkModel? get() = model.takeIf { deviceClass == it.deviceClass }
        override val bridgeState: StateFlow<GlassesBridgeState> get() = sdkBridgeState
        override val inputEvents: Flow<InputEvent> = emptyFlow()
        override fun batteryLevel(): Int? = host.dashboard.batteryPercent

        override suspend fun displayText(text: String) {
            perform(SdkGlassesActions.DISPLAY_TEXT, text)
        }

        override suspend fun clearDisplay() {
            perform(SdkGlassesActions.CLEAR_DISPLAY, "")
        }

        private suspend fun perform(action: String, argument: String) {
            val bridge = sdkBridge ?: throw BridgeError.NotConnected(missingSdkMessage() ?: "SDK unavailable")
            bridge.awaitPerform(action, argument).getOrThrow()
        }

        override suspend fun connect(device: DeviceInfo) {
            connectSdk(device.address, device.name).getOrThrow()
        }

        override suspend fun disconnect() = disconnectSdk()

        // The iOS bridge does not stream the Mentra microphone; voice questions use the phone's route.
        override fun openMicrophone(owner: String) = throw BridgeError.UnsupportedCapability(GlassesCapability.MICROPHONE_AUDIO)

        override fun closeMicrophone(owner: String) = Unit
    }

    private inner class MeizuGlasses : IosGlassesDevice {
        override val profile: GlassesFamilyProfile = GlassesFamilyProfiles.meizuMyvu
        override val connection: GlassesConnectionControl = bleConnection
        override val isLinked: Boolean get() = host.isBleConnected

        override fun handlePanelAction(action: GlassesDashboardAction): Boolean {
            if (GlassesManagerGating.requiredPanel(action) != GlassesControlPanel.MEIZU_MYVU) return false
            showError(MEIZU_UNSUPPORTED)
            return true
        }
    }

    private fun showError(message: String) {
        host.updateDashboard { it.copy(agentLastError = message) }
    }

    private fun showSyncStopped() {
        scope.launch {
            val stopped = getString(Res.string.i18n_ios_glasses_sync_stopped)
            host.updateDashboard { it.copy(transfer = GlassesTransferUiState(detail = stopped)) }
        }
    }

    companion object {
        private const val TAG = "IosOtherGlasses"

        /** Opening Meta's session, or a photo over Bluetooth LE, can take most of it; the questions wait as long. */
        private const val QUESTION_PHOTO_TIMEOUT_MS = 45_000L
        private const val MOYOUNG_VERSIONS_DELAY_MS = 4_000L // The connect-time reads come first; the census waits 15 s.
        val SDK_CLASSES = setOf(DeviceClass.MOYOUNG_W620, DeviceClass.META_RAYBAN) +
            MentraSdkModel.entries.map { it.deviceClass }
        const val MEIZU_UNSUPPORTED =
            "Meizu MYVU display features need the Android app: after the Bluetooth LE handshake the glasses " +
                "only talk over classic Bluetooth (RFCOMM), which iOS apps cannot open. Pair them in iOS " +
                "Settings ▸ Bluetooth to use voice questions through their microphone and speakers."
    }
}
