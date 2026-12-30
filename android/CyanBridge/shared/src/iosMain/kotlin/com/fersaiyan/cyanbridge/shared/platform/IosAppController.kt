package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.glasses.offlineauth.OfflineUnlockResult
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.shared.ble.advertisedServiceUuids
import com.fersaiyan.cyanbridge.shared.ble.manufacturerData
import com.fersaiyan.cyanbridge.bridge.core.DisplayCommand
import com.fersaiyan.cyanbridge.bridge.core.GlassesConnectionControl
import com.fersaiyan.cyanbridge.data.local.iosAppDatabase
import com.fersaiyan.cyanbridge.shared.ai.DEFAULT_RELAY_URL
import com.fersaiyan.cyanbridge.shared.ai.RelayAiModelRegistry
import com.fersaiyan.cyanbridge.shared.ai.RelayChatAiService
import com.fersaiyan.cyanbridge.shared.ai.RelayImageAiService
import com.fersaiyan.cyanbridge.shared.assistant.AssistantEvents
import com.fersaiyan.cyanbridge.shared.assistant.AssistantOutput
import com.fersaiyan.cyanbridge.shared.assistant.GlassesAssistant
import com.fersaiyan.cyanbridge.shared.assistant.GlassesAssistantSettings
import com.fersaiyan.cyanbridge.shared.ble.BleConnectionState
import com.fersaiyan.cyanbridge.shared.ble.IosBleManager
import com.fersaiyan.cyanbridge.shared.voiceprofile.IosVoiceProfile
import com.fersaiyan.cyanbridge.shared.voiceprofile.IosVoiceProfileSettings
import com.fersaiyan.cyanbridge.shared.ble.IosMemoMindBleTransport
import com.fersaiyan.cyanbridge.shared.ble.IosTuneBudsSession
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesMode
import com.fersaiyan.cyanbridge.shared.ble.awaitModeAccepted
import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.devices.GlassesProtocolDetector
import com.fersaiyan.cyanbridge.shared.devices.PairingAction
import com.fersaiyan.cyanbridge.shared.devices.PairingScanCheck
import com.fersaiyan.cyanbridge.shared.devices.ScanCheckAction
import com.fersaiyan.cyanbridge.shared.devices.ScanEvidence
import com.fersaiyan.cyanbridge.shared.devices.ScanEvidenceStrength
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.DeviceProfile
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.devices.ScannedDevice
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueProtocol
import com.fersaiyan.cyanbridge.shared.devices.mentra.Ar99Advertisement
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraLiveButton
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraSdkModel
import com.fersaiyan.cyanbridge.shared.devices.memomind.MemoMindDisplayAdapter
import com.fersaiyan.cyanbridge.shared.devices.memomind.MemoMindSession
import com.fersaiyan.cyanbridge.shared.glasses.AiWakeWordRoute
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardAction
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardController
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.GlassesTransferUiState
import com.fersaiyan.cyanbridge.shared.glasses.withIosFamilyGating
import com.fersaiyan.cyanbridge.shared.live.video.IosGlassesLiveVideo
import com.fersaiyan.cyanbridge.shared.media.IosMediaTransfer
import com.fersaiyan.cyanbridge.shared.persistence.ChatEntity
import com.fersaiyan.cyanbridge.shared.persistence.ChatMessageEntity
import com.fersaiyan.cyanbridge.shared.persistence.DeviceProfileEntity
import com.fersaiyan.cyanbridge.shared.persistence.ChatRepository
import com.fersaiyan.cyanbridge.shared.persistence.IosChatRepository
import com.fersaiyan.cyanbridge.shared.persistence.IosDeviceProfileRepository
import com.fersaiyan.cyanbridge.shared.persistence.IosMediaRecordRepository
import com.fersaiyan.cyanbridge.shared.persistence.IosMemoryVaultRepository
import com.fersaiyan.cyanbridge.shared.persistence.IosNotesRepository
import com.fersaiyan.cyanbridge.shared.persistence.LegacyImportingChatRepository
import com.fersaiyan.cyanbridge.shared.persistence.RoomChatRepository
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.ui.DeviceBindConnection
import com.fersaiyan.cyanbridge.shared.ui.DeviceBindViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreBluetooth.CBAdvertisementDataManufacturerDataKey
import platform.Foundation.NSData
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.getString
import kotlinx.coroutines.flow.collectLatest
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAudioPairing
import com.fersaiyan.cyanbridge.shared.ui.accessible.glassesAudioConnected

/** Glasses whose calls and media use a Classic Bluetooth link next to the app's BLE one. */
private val CLASSIC_AUDIO_FAMILIES = setOf(DeviceClass.HEY_CYAN, DeviceClass.EYEVUE, DeviceClass.TUNEBUDS)
private const val AUDIO_CONNECT_GRACE_MS = 10_000L
private const val AUDIO_CHECK_INTERVAL_MS = 3_000L
private const val IOS_BLE_CONNECT_TIMEOUT_MS = 20_000L

private const val GLASSES_CHAT_ID = "glasses-assistant"

/** Families with a controls guide. */
private val GUIDE_FAMILIES = setOf(DeviceClass.HEY_CYAN, DeviceClass.EYEVUE, DeviceClass.TUNEBUDS)

/** Classes the app does not reconnect at launch (audio-only devices; Meizu's relay is RFCOMM-only). */
private val NO_LINK_CLASSES = setOf(DeviceClass.GENERIC_AUDIO, DeviceClass.MEIZU_MYVU)

/** MemoMind GM GATT service in both representations (BLUETOOTH_DEVELOPER_GUIDE.md). */
private val MEMOMIND_SERVICE_UUIDS = listOf(IosMemoMindBleTransport.SERVICE_UUID, IosMemoMindBleTransport.ALTERNATE_SERVICE_UUID)
// Android ImageThumbnailQuality (sdkValue to label).
private val THUMBNAIL_QUALITY_LABELS = mapOf(
    0 to "Instant", 1 to "Quick", 2 to "Smooth", 3 to "Fine", 4 to "Clearer", 5 to "Detailed",
)
internal const val ASSISTANT_TAG = "IosGlassesAssistant"

/** Photo with every question: how long the question waits for the wake photo's shutter, then the settle after it. */
private const val WAKE_SHOT_TIMEOUT_MS = 4_000L
private const val WAKE_SHOT_SETTLE_MS = 300L

/** After a connection: the family's setup reads the firmware first. */
private const val SNAPSHOT_DELAY_MS = 15_000L

/** HeyCyan's device notify 0x73 of type 3 with 1: "Hey Cyan" or the AI button (IosHeyCyanGlasses.onRawNotify). */
private fun isHeyCyanWake(data: ByteArray): Boolean =
    data.size > 7 && data[0] == 0xBC.toByte() && data[1] == 0x73.toByte() && data[6].toInt() == 3 && data[7].toInt() == 1

/**
 * Small iOS host controller for the shared dashboard. It owns platform jobs so
 * the composable remains a pure renderer, matching the Android callback shape.
 */
internal class IosAppController {
    val bleManager = IosBleManager()
    val wifiP2pManager = IosWifiP2pManager()
    // Chats live in the shared app database (the Android tables). Chats an earlier build kept
    // in NSUserDefaults are imported on first use; that copy stays as a backup.
    val chatRepository: ChatRepository = LegacyImportingChatRepository(
        target = RoomChatRepository(iosAppDatabase),
        legacy = IosChatRepository(),
        legacyPrefs = createPlatformPreferences("cyanbridge_chats"),
    )
    val notesRepository = IosNotesRepository()
    val deviceProfileRepository = IosDeviceProfileRepository()
    val memoryVaultRepository = IosMemoryVaultRepository()
    val mediaRecordRepository = IosMediaRecordRepository()
    private val mediaTransfer = IosMediaTransfer(mediaRecordRepository)
    // The "Local" custom provider (Settings ▸ Custom AI provider) overrides the relay when enabled;
    // Pro (provider Pro + signed-in active account) overrides both. Relay calls carry the Pro token.
    private val chatAiService = IosRoutedChatAiService(RelayChatAiService(settings = IosRelaySettings))
    private val voiceAiService = IosRoutedVoiceAiService()
    private val imageAiService = IosRoutedImageAiService(RelayImageAiService(settings = IosRelaySettings))
    private val meetingRecorder = IosMeetingRecorder(chatAiService, notesRepository)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    init {
        com.fersaiyan.cyanbridge.shared.glasses.guide.GlassesWakePhrase.selected = {
            val session = if (selectedDeviceClass == DeviceClass.EYEVUE) eyevue.firmwareSession.state.value else null
            com.fersaiyan.cyanbridge.shared.glasses.guide.GlassesWakePhrase.of(
                selectedDeviceClass,
                com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity.eyevueModelCode(session?.project, session?.customer),
            )
        }
    }

    private val pluginsRuntime: IosPluginsRuntime = IosPluginsRuntime(
        chatAiService = chatAiService,
        selectedGlassesDevice = { selectedDevice },
        relayBaseUrl = DEFAULT_RELAY_URL,
        onShortcutChanged = { shortcut -> updateState { it.copy(nativePluginShortcut = shortcut) } },
        // Android GlassesAiPhotoCapture: the selected glasses' AI photo (HeyCyan, Meta, Mentra Live, …).
        requestGlassesPhoto = { selectedDevice.takeIf { it.canTakeAiPhoto }?.requestAiPhoto() ?: false },
        selectedClass = { selectedDeviceClass },
        meetingRecorder = meetingRecorder,
        questionBusy = { assistant.isBusy },
        showOnGlasses = { title, text -> showCardOnGlasses(title, text) },
        glassesBattery = { _dashboardState.value.batteryPercent },
    )

    /** The plugins' voice tags in both question paths (Android PluginVoiceCommands in the SMART decision). */
    private val pluginVoice: PluginVoiceHooks = object : PluginVoiceHooks {
        override fun offered(): Set<com.fersaiyan.cyanbridge.shared.plugins.PluginVoiceRoute> = pluginsRuntime.offeredRoutes()

        override fun running(): Set<com.fersaiyan.cyanbridge.shared.plugins.PluginVoiceRoute> = pluginsRuntime.runningRoutes()

        override fun transcriptNote(): String? =
            com.fersaiyan.cyanbridge.shared.plugins.PluginVoiceRoutes.transcriptNote(offered(), running())

        override suspend fun run(
            route: com.fersaiyan.cyanbridge.shared.assistant.SpokenRoute,
            command: com.fersaiyan.cyanbridge.shared.assistant.PluginCommand?,
        ): String? = pluginsRuntime.runVoiceCommand(route, command)
    }

    /** Plugin cards on glasses with a display (Android GlassesBridge.showCard). */
    private fun showCardOnGlasses(title: String, text: String) {
        val display = selectedDevice.answerDisplay ?: return
        scope.launch {
            display.showCard(DisplayCommand.Card(title, text))
                .onFailure { PlatformLogger.w(ASSISTANT_TAG, "Plugin card not shown on the glasses display: ${it.message}") }
        }
    }

    /** Scan and reconnect go through the app's pairing flow; [onDisconnect] drops the family's link. */
    private fun glassesConnection(onDisconnect: () -> Unit) = object : GlassesConnectionControl {
        override fun scan() = openDeviceBind()

        override fun reconnect() = this@IosAppController.reconnect()

        override fun disconnect() = onDisconnect()
    }

    private val bleConnection = glassesConnection {
        scope.launch {
            IosGlassesLiveVideo.stopBeforeDisconnect()
            bleManager.disconnect()
        }
    }

    private val glassesHost: IosGlassesHost = object : IosGlassesHost {
        override val dashboard: GlassesDashboardUiState get() = _dashboardState.value
        override val isBleConnected: Boolean get() = this@IosAppController.isBleConnected

        override fun updateDashboard(transform: (GlassesDashboardUiState) -> GlassesDashboardUiState) {
            updateState(transform)
            // Families that report their link only through the dashboard (MemoMind's bring-up): Keep AI ready.
            IosModelResidency.onGlassesLink(selectedDevice.isLinked, "dashboard")
        }

        override fun onGlassesPhoto(bytes: ByteArray) = answerGlassesPhoto(bytes)

        override fun onGlassesButton(gesture: String) {
            if (assistant.isBusy) return
            if (selectedDeviceClass != DeviceClass.MENTRA_LIVE) {
                scope.launch { onGlassesAiVoice() }
                return
            }
            // Mentra Live (Android MentraLiveGlasses.onButton): press asks about what the glasses see, long press asks
            // by voice, any other press does nothing.
            when (MentraLiveButton.actionFor(gesture)) {
                MentraLiveButton.Action.IMAGE_QUESTION -> handle(GlassesDashboardAction.TestImageQuestion)
                MentraLiveButton.Action.VOICE_QUESTION -> handle(GlassesDashboardAction.TestVoiceQuestion)
                MentraLiveButton.Action.NONE -> PlatformLogger.i(ASSISTANT_TAG, "Mentra Live button $gesture has no assistant action")
            }
        }

        override fun onGlassesWake(source: String, release: suspend () -> Unit) {
            scope.launch { onFamilyWake(source, release) }
        }

        override fun onSdkConnectionChanged(connected: Boolean) {
            updateConnectionCapabilities()
            if (reconnectsSdk) if (connected) sdkReconnect.onConnected() else sdkReconnect.onLost()
            if (connected) {
                otherGlasses.sdkBridge?.requestBattery()
                otherGlasses.sdkBridge?.requestMediaCounts()
            }
        }
    }

    /** Eyevue over BLE GATT. */
    private val eyevue = IosEyevueGlasses(bleManager, scope, glassesHost, bleConnection)

    /** TuneBuds, MoYoung, Meta, Mentra and Meizu (see IosOtherGlasses). */
    private val otherGlasses: IosOtherGlasses = IosOtherGlasses(bleManager, scope, glassesHost, bleConnection)

    private val assistantOutput = object : AssistantOutput {
        override fun status(text: String) {
            dashboardNotices.asAssistant { updateState { it.copy(agentLastError = text) } }
            // Accessible mode says why a question got no answer: otherwise a blind user only hears silence.
            val notice = com.fersaiyan.cyanbridge.shared.ui.accessible.assistantNotice(text)
            when {
                // Nothing heard: the assistant already said "I couldn't hear a voice question" (Android parity).
                notice == com.fersaiyan.cyanbridge.shared.ui.accessible.AssistantNotice.NO_QUESTION -> Unit
                // A missing photo is already said by the assistant (photo failed / battery low).
                notice == com.fersaiyan.cyanbridge.shared.ui.accessible.AssistantNotice.NO_PHOTO -> Unit
                notice != null && com.fersaiyan.cyanbridge.shared.accessibility.AccessibleMode.isOn -> speakNotice(notice)
            }
        }

        override suspend fun saveAnswer(question: String, answer: String, photo: ByteArray?) {
            showAnswerOnGlasses(answer)
            saveGlassesAnswer(question, answer, photo)
        }
    }

    /**
     * Spoken questions straight to a model that hears audio (AUDIO_STRAIGHT_TO_MODEL): Pro with an audio questions
     * model, or an on-device model loaded with audio input; otherwise the transcript path below. The Live
     * integration sets [IosSpokenQuestions.startLive] for `[live]` replies.
     */
    private val assistantBrain = IosAssistantBrain(chatAiService, imageAiService)

    val spokenQuestions = IosSpokenQuestions(
        scope = scope,
        glassesHooks = { pluginsRuntime.questionHooks(selectedDevice.assistantHooks).afterWakeRelease() },
        output = assistantOutput,
        // The Pro audio path applies the same pre-checks to the model's [heard] line.
        localAnswers = IosLocalAnswers.answers,
        shortcuts = IosLocalAnswers.shortcuts,
        answerText = { question -> assistantBrain.answerText(question) {} },
    )

    private val assistant = GlassesAssistant(
        scope = scope,
        voice = IosAssistantVoice,
        brain = assistantBrain,
        output = assistantOutput,
        glassesHooks = { pluginsRuntime.questionHooks(selectedDevice.assistantHooks).afterWakeRelease() },
        // Speech must start within Android's 5 s after the cue, on the transcript path as on the audio path.
        settings = GlassesAssistantSettings(voiceQuestionListeningMs = IOS_QUESTION_ONSET_MS),
        spokenQuestions = spokenQuestions::flowForTurn,
        runSpokenQuestion = spokenQuestions::runTurn,
        // "Hey Cyan, modo live" on the transcript path; the audio path routes `[live]` through spokenQuestions.startLive.
        // "Hey Cyan, Live mode": the photo the wake took (photo with every question) opens the session.
        liveCommand = { text -> com.fersaiyan.cyanbridge.shared.live.LiveVoiceCommand.isStartLive(text) && startGeminiLive(useWakePhoto = true) },
        // SMART pre-checks before any model: voice shortcuts, photo keywords, time / notifications / weather.
        localAnswers = IosLocalAnswers.answers,
        shortcuts = IosLocalAnswers.shortcuts,
        // A model's [live] reply on the transcript path.
        startLive = { startGeminiLive() },
        events = AssistantEvents { event, detail ->
            when (event) {
                "smart" -> {
                    PlatformLogger.i(ASSISTANT_TAG, "SMART: $detail")
                    IosQuestionLatency.step("SMART: ${detail.take(60)}")
                }
                "route" -> {
                    PlatformLogger.i(ASSISTANT_TAG, "SMART route: $detail")
                    IosQuestionLatency.route(detail)
                }
                else -> PlatformLogger.i(ASSISTANT_TAG, "Assistant $event: $detail")
            }
        },
        // The follow-up window: the shared setting (Settings, or "ligar/desligar continuação").
        followUps = com.fersaiyan.cyanbridge.shared.assistant.SpokenFollowUps::enabled,
        setFollowUps = com.fersaiyan.cyanbridge.shared.assistant.SpokenFollowUps::setEnabled,
        // SMART photo questions (Android ImageQuestionFlow): the decision flow with the photo when a model hears audio.
        photoQuestions = spokenQuestions,
        plugins = pluginVoice,
    )

    init {
        spokenQuestions.startLive = { prompt, photo -> startGeminiLive(openingPrompt = prompt.ifBlank { null }, photo = photo) }
        spokenQuestions.plugins = pluginVoice
        // Keep AI ready primes the spoken decision with the same plugin tags the question will offer.
        IosModelResidency.spokenPlugins = pluginVoice
    }

    /** Gemini Live with the selected glasses' AI photo as its camera (HeyCyan: QCSDK AI-photo mode). */
    fun startGeminiLive(
        openingPrompt: String? = null,
        photo: com.fersaiyan.cyanbridge.shared.assistant.LivePhoto? = null,
        useWakePhoto: Boolean = false,
    ): Boolean {
        // Android GeminiLiveQuestions: Live stays off while the walking aid runs (both want the camera and the voice).
        if (pluginsRuntime.isWalkingAidActive) {
            PlatformLogger.i(ASSISTANT_TAG, "Gemini Live not started: the walking aid is running")
            return false
        }
        val wakeShot = if (useWakePhoto && photo == null) IosQuestionPhotoPrefetch.takeEarly() else null
        if (wakeShot != null) PlatformLogger.i(ASSISTANT_TAG, "Gemini Live opens with the wake word's photo")
        // A running live preview has the camera only for now: Live may still need photos after it.
        val camera = selectedDevice.takeIf { it.canTakeAiPhoto || IosGlassesLiveVideo.state.value.holdsGlasses }
        return com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.start(
            scope,
            imageProvider = camera?.let { device -> suspend { device.requestAiPhoto() } },
            openingPrompt = openingPrompt,
            // Android 2.6.0: a photo question routed to Live opens it with that photo when it arrives in time.
            openingPhoto = photo,
            deviceClass = selectedDeviceClass.takeIf { it != DeviceClass.UNKNOWN },
            openingShot = wakeShot,
            stillProvider = camera?.let { device -> suspend { device.captureLiveStill() } },
            onStillsEnded = selectedDevice.let { device -> { device.endLiveStills() } },
            liveVideo = selectedDevice.liveVideo,
        )
    }

    /** Glasses with a display (MemoMind) also show the answer, as on Android. */
    private fun showAnswerOnGlasses(answer: String) {
        val device = selectedDevice
        if (!device.profile.showsAssistantAnswers) return
        val display = device.answerDisplay ?: return
        scope.launch {
            display.showText(DisplayCommand.Text(answer))
                .onFailure { PlatformLogger.w(ASSISTANT_TAG, "Answer not shown on the glasses display: ${it.message}") }
        }
    }

    /** HeyCyan glasses: QCSDK on device builds, raw BLE commands otherwise. */
    private val heyCyan: IosHeyCyanGlasses = IosHeyCyanGlasses(
        bleManager = bleManager,
        wifiP2pManager = wifiP2pManager,
        mediaTransfer = mediaTransfer,
        scope = scope,
        host = object : IosHeyCyanHost {
            override val dashboard: GlassesDashboardUiState get() = _dashboardState.value
            override val isBleConnected: Boolean get() = this@IosAppController.isBleConnected

            override fun updateDashboard(transform: (GlassesDashboardUiState) -> GlassesDashboardUiState) =
                updateState(transform)

            override suspend fun onAiVoice() = onGlassesAiVoice()

            override fun onPhoto(bytes: ByteArray) = answerGlassesPhoto(bytes)

            override suspend fun switchFamily(family: DeviceClass) {
                val identifier = bleManager.connectedDeviceMac.value ?: return
                val glasses = ScannedDevice(identifier, bleManager.connectedDeviceName ?: selectedName, 0, family, family, userOverridden = true)
                reconnectAs(DeviceBindConnection(glasses, family))
            }

            override fun onActivationSettled(result: OfflineUnlockResult) = familyOta.offer.onActivationSettled(result)

            override fun onVendorDisconnected() = familyOta.offer.onDisconnected()
        },
        connection = bleConnection,
    )

    // Like Android, unclassified and audio-only glasses use the HeyCyan path.
    private val genericAudioGlasses = IosProfiledGlasses(GlassesFamilyProfiles.genericAudio, heyCyan)

    /** MemoMind over BLE GATT or iAP2; voice questions use its Bluetooth (HFP) microphone. */
    private val memoMindGlasses = IosMemoMindGlasses(
        bleManager = bleManager,
        scope = scope,
        host = glassesHost,
        bleConnection = bleConnection,
        onVoiceQuestion = { if (!assistant.isBusy) assistant.askByVoice() },
    )

    /** The MemoMind session (HUD, plugin messages, input events) for a web plugin host to attach to. */
    val memoMindSession: MemoMindSession get() = memoMindGlasses.session

    /** MemoMind as a display adapter (text, cards, notifications, button events). */
    val memoMindDisplay: MemoMindDisplayAdapter get() = memoMindGlasses.displayAdapter

    private val unknownGlasses = IosProfiledGlasses(GlassesFamilyProfiles.unknown, heyCyan)

    /** The selected family's implementation (Android: AndroidGlassesDevices). */
    private val selectedDevice: IosGlassesDevice
        get() = when (selectedDeviceClass) {
            DeviceClass.HEY_CYAN -> heyCyan
            DeviceClass.EYEVUE -> eyevue
            DeviceClass.TUNEBUDS -> otherGlasses.tuneBudsDevice
            DeviceClass.MOYOUNG_W620,
            DeviceClass.META_RAYBAN,
            DeviceClass.MENTRA_LIVE,
            DeviceClass.EVEN_G1,
            DeviceClass.EVEN_G2,
            DeviceClass.MENTRA_DISPLAY,
            DeviceClass.NIMO,
            DeviceClass.XINGYI_AR99,
            -> otherGlasses.sdkDevice(selectedDeviceClass)
            DeviceClass.MEIZU_MYVU -> otherGlasses.meizuDevice
            DeviceClass.MEMOMIND -> memoMindGlasses
            DeviceClass.GENERIC_AUDIO -> genericAudioGlasses
            DeviceClass.UNKNOWN -> unknownGlasses
        }

    fun debugPhotoCycle() {
        scope.launch {
            delay(5_000L)
            val bridge = vendor ?: return@launch PlatformLogger.w(ASSISTANT_TAG, "Photo cycle: glasses not attached")
            heyCyan.pauseCameraButtonQuestions = true
            PlatformLogger.i(ASSISTANT_TAG, "Photo cycle 1: AI photo turn")
            handle(GlassesDashboardAction.TestImageQuestion)
            delay(4_000L)
            withTimeoutOrNull(120_000L) { while (assistant.isBusy) delay(500L) }
            PlatformLogger.i(ASSISTANT_TAG, "Photo cycle 2: turn finished")
            delay(5_000L)
            PlatformLogger.i(ASSISTANT_TAG, "Photo cycle 3: regular photo accepted=${bridge.awaitModeAccepted(VendorGlassesMode.PHOTO)}")
            delay(8_000L)
            heyCyan.pauseCameraButtonQuestions = false
            PlatformLogger.i(ASSISTANT_TAG, "Photo cycle done")
        }
    }

    /** Screenshot harness: runs [block] once the UI had time to appear. */
    fun launchAfterStart(block: () -> Unit) {
        scope.launch {
            delay(1_500L)
            block()
        }
    }
    private val _dashboardState = MutableStateFlow(
        GlassesDashboardUiState(
            connectionLabel = "Bluetooth unavailable",
            agentStatus = "iOS shared host",
            // No firmware updates on iOS yet: the section stays hidden.
            ota = com.fersaiyan.cyanbridge.shared.glasses.OtaSectionUiState(canStart = false),
            showExternalAutomationSetup = false,
            // Live images, as on Android (Glasses ▸ Live images); the third choice is a photo every 30 s here.
            showGeminiLiveImageDelay = true,
            geminiLiveImageDelaySeconds = com.fersaiyan.cyanbridge.shared.live.LiveVisionChoice.stored(),
            geminiLivePeriodicPhotos = true,
            // Android 2.6.0 AssistantModeUiController: "Start Gemini Live now" (questions answer locally; Live on request).
            showStartGeminiLive = true,
        ),
    )
    val dashboardState: StateFlow<GlassesDashboardUiState> = _dashboardState.asStateFlow()

    private val dashboardNotices = IosDashboardNotices(scope) { notice -> updateState { it.copy(hostNotice = notice) } }

    /** The dashboard's firmware section and custom builds; what may be installed: IosFirmwareUpdates. */
    private val familyOta: IosFamilyOta = IosFamilyOta(
        scope = scope,
        bleManager = bleManager,
        app = object : IosFamilyOtaApp {
            override val dashboard: GlassesDashboardUiState get() = _dashboardState.value

            override fun updateDashboard(transform: (GlassesDashboardUiState) -> GlassesDashboardUiState) = updateState(transform)

            override val assistantBusy: Boolean
                get() = assistant.isBusy || com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.isRunning
        },
        eyevue = IosEyevueOta(
            bleManager = bleManager,
            session = { eyevue.firmwareSession },
            isLinked = { isBleConnected && selectedDeviceClass == DeviceClass.EYEVUE },
        ),
        heyCyan = IosHeyCyanOta(
            bleManager = bleManager,
            vendor = { heyCyan.vendor.takeIf { selectedDeviceClass == DeviceClass.HEY_CYAN } },
            bleVersions = { heyCyan.bleVersions },
            batteryPercent = { _dashboardState.value.batteryPercent },
        ),
        tuneBuds = IosTuneBudsOta(
            bleManager = bleManager,
            glasses = otherGlasses.tuneBuds,
            isLinked = { isBleConnected && selectedDeviceClass == DeviceClass.TUNEBUDS },
        ),
    )

    /** Session policy, family gating and device dispatch are shared; [IosDashboardHost] runs the effects. */
    private val dashboardController = GlassesDashboardController(
        IosDashboardHost(
            state = _dashboardState,
            scope = scope,
            selectedGlasses = { selectedDevice },
            assistant = assistant,
            meetingRecorder = meetingRecorder,
            pluginsRuntime = pluginsRuntime,
            launchGeminiLive = { startGeminiLive() },
            familyOta = { familyOta },
            onStateWritten = ::onDashboardWritten,
        ),
    )

    /** The shared DeviceBindScreen's state while it is shown over the dashboard. */
    private val _deviceBindState = MutableStateFlow<DeviceBindViewModel?>(null)
    val deviceBindState: StateFlow<DeviceBindViewModel?> = _deviceBindState.asStateFlow()

    private var scanJob: Job? = null
    private var lastDiscoveredIdentifier: String? = null
    private var selectedDeviceClass: DeviceClass = DeviceClass.UNKNOWN
    private val vendor get() = heyCyan.vendor

    private var isBleConnected = false

    /** The saved Bluetooth name of the selected glasses. */
    private var selectedName: String? = null

    /** MoYoung's SDK does not reconnect by itself; the Mentra and Meta SDKs do (Android AutoPairManager). */
    private val reconnectsSdk: Boolean get() = selectedDeviceClass == DeviceClass.MOYOUNG_W620
    private val sdkReconnect = IosSdkReconnect(scope) { identifier ->
        dashboardNotices.quietly { connectSdk(identifier, selectedName.orEmpty()) }
    }

    init {
        IosSessionLog.start()
        IosMediaPlatform.installSharedMediaHooks()
        IosGlassesLiveVideo.install { live -> updateState { it.copy(livePreview = live) } }
        IosChatPlatform.installSharedChatHooks()
        IosChatPlatform.glassesConnected = { bleManager.isConnected() }
        // Android 2.6.1 ModelResidency: "Keep AI ready while glasses are connected" (the selected family's link). A bench
        // launch owns the model.
        if (!IosPromptCacheBench.isRequested) IosModelResidency.install { selectedDevice.isLinked }
        IosPromptCacheBench.runIfRequested(scope)
        SharedRecordingsHooks.provider = meetingRecorder
        // Siri, Shortcuts and the Action button (CyanBridgeIntents.swift).
        IosIntentActions.register(
            IosAssistantActions(
                askByVoice = { handle(GlassesDashboardAction.TestVoiceQuestion) },
                askAboutView = { handle(GlassesDashboardAction.TestImageQuestion) },
                canTakePhoto = { selectedDevice.canTakeAiPhoto },
                startLive = { startGeminiLive() },
                stopQuestion = assistant::stop,
            ),
        )
        // Which plugins work on iPhone: IOS_READY_PLUGINS.
        SharedPluginsHooks.comingSoon = IOS_PLUGINS_COMING_SOON
        SharedPluginsHooks.platform = pluginsRuntime
        // Firmware flashing needs account auth and hardware validation on iOS (plan tasks 5.7-5.9).
        scope.launch {
            val stateLabel = getString(Res.string.i18n_ios_app_ota_unavailable)
            val detail = getString(Res.string.i18n_ios_app_ota_android_only)
            updateState {
                it.copy(
                    ota = com.fersaiyan.cyanbridge.shared.glasses.OtaSectionUiState(
                        stateLabel = stateLabel,
                        detail = detail,
                        canStart = false,
                    ),
                )
            }
        }
        // The controls guide of the glasses (Settings ▸ Glasses controls, "Tutorial: glasses features").
        IosGlassesGuide.currentIdentifier = { bleManager.connectedDeviceMac.value ?: lastDiscoveredIdentifier }
        IosGlassesGuide.family = { selectedDeviceClass }
        IosGlassesGuide.isConnected = { isBleConnected && selectedDeviceClass in GUIDE_FAMILIES }
        IosGlassesGuide.bleVersions = {
            if (selectedDeviceClass == DeviceClass.EYEVUE) eyevue.guideVersions else heyCyan.bleVersions
        }
        IosGlassesGuide.firmwareOfferActive = { familyOta.offer.isActive }
        IosGlassesGuide.glassesBusy = { _dashboardState.value.transfer.isVisible }
        IosGlassesGuide.otherPopupShowing = {
            IosLocalModels.isOpen || com.fersaiyan.cyanbridge.shared.voiceprofile.IosVoiceEnrollment.isOpen || _deviceBindState.value != null
        }
        // Settings ▸ Voice profile, when the host registered the LiteRT bridge that runs the speaker model.
        SharedSettingsHooks.voiceProfile = IosVoiceProfileSettings.takeIf { IosVoiceProfile.available }
        SharedSettingsHooks.platform = IosSettingsPlatform(
            chatRepository = chatRepository,
            notesRepository = notesRepository,
            mediaRecordRepository = mediaRecordRepository,
            meetingRecorder = meetingRecorder,
            relayBaseUrl = DEFAULT_RELAY_URL,
            glassesReport = ::glassesReport,
        )
        // Chats: the provider/model behind the badge and "Change model", and the local agent memory behind daily
        // review chats and chat memory extraction (Android: chatModelInfo, LocalAgentMemoryStore).
        SharedChatHooks.models = IosChatModels
        SharedChatHooks.plugins = object : SharedChatPlugins {
            override fun offered() = pluginVoice.offered()

            override suspend fun run(
                route: com.fersaiyan.cyanbridge.shared.assistant.SpokenRoute,
                command: com.fersaiyan.cyanbridge.shared.assistant.PluginCommand?,
            ): String? = pluginVoice.run(route, command)
        }
        SharedChatHooks.localAgentMemory = IosLocalAgentMemory.memory
        // Notes ▸ settings: the Obsidian / Markdown vault; its periodic sync runs when it is due.
        SharedKnowledgeHooks.platform = IosKnowledgeIntegration().also { it.syncIfDue() }
        scope.launch {
            meetingRecorder.meetingState.collect { meeting ->
                val bannerLabel = if (meeting.isRecording) {
                    getString(Res.string.i18n_ios_meeting_banner, meeting.sourceLabel.toString())
                } else {
                    ""
                }
                updateState {
                    it.copy(
                        meeting = it.meeting.copy(
                            isRecording = meeting.isRecording,
                            sourceLabel = meeting.sourceLabel ?: "(not recording)",
                            bannerLabel = bannerLabel,
                        ),
                    )
                }
            }
        }
        val thumbnailQuality = AssistantPrefs.ImageQuestions.thumbnailQuality.get()
        updateState {
            it.copy(
                aiWakeWordRoute = AssistantPrefs.WakeWord.route.get(),
                // No phone-assistant hand-off on iOS (it needs Tasker): questions always use the custom AI provider.
                assistantMode = GlassesAssistantMode.CUSTOM_AI_PROVIDER,
                imageThumbnailQualitySdkValue = thumbnailQuality,
                imageThumbnailQualityLabel = THUMBNAIL_QUALITY_LABELS[thumbnailQuality] ?: "Clearer",
            )
        }
        scope.launch {
            val selectedProfile = deviceProfileRepository.getAll()
                .maxByOrNull { it.lastConnectedAt }
            applySelectedClass(
                selectedProfile?.selectedClass
                    ?.let { value -> DeviceClass.entries.firstOrNull { it.name == value } }
                    ?: DeviceClass.UNKNOWN,
            )
            // Android's AutoPair reconnects the last glasses on launch; do the same here.
            val identifier = selectedProfile?.macAddress
            selectedName = selectedProfile?.advertisedName
            if (identifier != null && selectedDeviceClass !in NO_LINK_CLASSES) {
                lastDiscoveredIdentifier = identifier
                val poweredOn = withTimeoutOrNull(10_000L) { bleManager.isBluetoothEnabled.first { it } } ?: false
                // Unless other glasses were chosen meanwhile.
                if (!isBleConnected && lastDiscoveredIdentifier == identifier) {
                    if (poweredOn || otherGlasses.usesSdk) {
                        connectTo(identifier, selectedName, automatic = true)
                    } else {
                        bleManager.keepConnected(identifier)
                    }
                }
            } else {
                // Also drops a link iOS kept for glasses that are no longer selected.
                bleManager.stopReconnecting()
            }
        }
        scope.launch { bleManager.isBluetoothEnabled.collect(sdkReconnect::onBluetooth) }
        NSNotificationCenter.defaultCenter.addObserverForName(
            UIApplicationDidBecomeActiveNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            sdkReconnect.onForeground()
            bleManager.retryNow()
        }
        // iOS started the app again for "Hey Cyan": the event came before QCSDK had the glasses back.
        scope.launch {
            bleManager.isVendorAttached.collect { attached ->
                if (attached && bleManager.takeEarlyNotifications().any { (_, data) -> isHeyCyanWake(data) }) {
                    PlatformLogger.i(ASSISTANT_TAG, "Wake word from before the glasses were set up again")
                    onGlassesAiVoice()
                }
            }
        }
        // The anonymous glasses census, once the family's setup had time to read the firmware.
        scope.launch {
            _dashboardState.map { it.connectionLabel == "Connected" }.distinctUntilChanged().collectLatest { connected ->
                if (!connected) return@collectLatest
                delay(SNAPSHOT_DELAY_MS)
                recordGlassesSnapshot()
            }
        }
        scope.launch {
            bleManager.connectionState.collect { connectionState ->
                val wasBleConnected = isBleConnected
                isBleConnected = connectionState == BleConnectionState.CONNECTED
                if (!wasBleConnected && isBleConnected && selectedDeviceClass == DeviceClass.EYEVUE) {
                    scope.launch { eyevue.onConnected() }
                }
                if (!wasBleConnected && isBleConnected && selectedDeviceClass == DeviceClass.TUNEBUDS) {
                    scope.launch { otherGlasses.onBleConnected() }
                }
                if (!wasBleConnected && isBleConnected && selectedDeviceClass == DeviceClass.MEMOMIND) {
                    memoMindGlasses.onBleConnected()
                }
                if (wasBleConnected && !isBleConnected) memoMindGlasses.onBleDisconnected()
                if (wasBleConnected && connectionState == BleConnectionState.DISCONNECTED) {
                    IosTransferModeConfiguration.clearHotspot()
                }
                // SDK-driven glasses report their own connection (IosOtherGlasses).
                if (!otherGlasses.usesSdk) {
                    updateState { state ->
                        state.copy(
                            connectionLabel = when (connectionState) {
                                BleConnectionState.DISCONNECTED -> "Disconnected"
                                BleConnectionState.CONNECTING -> "Connecting"
                                BleConnectionState.CONNECTED -> "Connected"
                                BleConnectionState.DISCONNECTING -> "Disconnecting"
                            },
                        )
                    }
                }
                updateConnectionCapabilities()
            }
        }
        // The glasses' audio pairs apart from the app's BLE link, and only Settings can do it when iOS did not bring it
        // up itself: say so on the dashboard. The first seconds are left to iOS.
        scope.launch {
            bleManager.connectionState.collectLatest { link ->
                updateState { it.copy(audioPairing = null) }
                if (link != BleConnectionState.CONNECTED) return@collectLatest
                delay(AUDIO_CONNECT_GRACE_MS)
                while (true) {
                    val missing = selectedDeviceClass in CLASSIC_AUDIO_FAMILIES && glassesAudioConnected() == false
                    updateState { it.copy(audioPairing = if (missing) GlassesAudioPairing.PAIR_IN_SETTINGS else null) }
                    delay(AUDIO_CHECK_INTERVAL_MS)
                }
            }
        }
        // iOS counterpart of Android's ongoing glasses notification: the Live Activity, and a notification when the
        // glasses connect or disconnect while the app is in the background (IosStatusPresence). The dashboard label
        // covers every family (BLE, SDK-driven, MemoMind).
        scope.launch {
            _dashboardState
                .map { (it.connectionLabel == "Connected") to it.deviceClassLabel }
                .distinctUntilChanged()
                .collect { (connected, label) -> IosStatusPresence.glassesChanged(connected, label) }
        }
    }

    fun initializeServices() {
        if (CyanBridgeServices.isInitialized()) return
        CyanBridgeServices.initialize(
            bleManager = bleManager,
            wifiP2pManager = wifiP2pManager,
            chatRepository = chatRepository,
            notesRepository = notesRepository,
            deviceProfileRepository = deviceProfileRepository,
            memoryVaultRepository = memoryVaultRepository,
            mediaRecordRepository = mediaRecordRepository,
            chatAiService = chatAiService,
            voiceAiService = voiceAiService,
            imageAiService = imageAiService,
            aiModelRegistry = RelayAiModelRegistry(),
        )
    }

    fun handle(action: GlassesDashboardAction) {
        dashboardNotices.onUserAction()
        // A second try must be answered again, also with the same line.
        updateState { it.copy(agentLastError = "") }
        if (action == GlassesDashboardAction.Disconnect) sdkReconnect.stop()
        dashboardController.handle(action)
    }

    /** Device bind over the dashboard, or over first-run setup ("Find available glasses"). */
    fun openDeviceBind() {
        UsageAnalytics.recorder?.started(UsageFeature.GLASSES_SEARCH)
        _deviceBindState.value = DeviceBindViewModel()
        updateState { it.copy(agentLastError = "") }
        startDeviceScan()
    }

    fun startDeviceScan() {
        scanJob?.cancel()
        _deviceBindState.value?.let { bind ->
            bind.onScanStarted()
            bind.isScanning = true
        }
        scanJob = scope.launch {
            try {
                // MemoMind glasses already connected to iOS (for example by their app) no longer advertise.
                bleManager.connectedPeripherals(MEMOMIND_SERVICE_UUIDS).forEach { found ->
                    _deviceBindState.value?.let { bind ->
                        bind.onDevicesChanged(bind.devices.upsert(found.identifier, found.name, found.rssi, DeviceClass.MEMOMIND))
                    }
                }
                bleManager.startScan(timeoutMs = 15_000L).collect { found ->
                    // G1/G2: the Mentra SDK connects both arms from the left one.
                    if (MentraSdkModel.isSecondaryArm(found.name)) return@collect
                    val detected = if (isAr99Advertisement(found.advertisementData)) {
                        DeviceClass.XINGYI_AR99
                    } else {
                        val manufacturerData = found.manufacturerData
                        BleDeviceClassifier.guessDeviceClass(
                            advertisedName = found.name,
                            serviceUuids = found.advertisedServiceUuids,
                            manufacturerCompanyIds = manufacturerData.keys,
                            heyCyanServiceUuids = heyCyan.serviceUuids,
                            manufacturerData = manufacturerData,
                        )
                    }
                    IosTuneBudsAdvert.onScanned(found.identifier, found.manufacturerData)
                    // What the advert says about the family, for the pairing check (Android PairingScanCheck).
                    scanEvidence[found.identifier] = PairingScanCheck.evidence(
                        name = found.name,
                        serviceUuids = found.advertisedServiceUuids,
                        manufacturerCompanyIds = found.manufacturerData.keys,
                        manufacturerData = found.manufacturerData,
                    )
                    _deviceBindState.value?.let { bind ->
                        bind.onDevicesChanged(bind.devices.upsert(found.identifier, found.name, found.rssi, detected))
                    }
                }
            } finally {
                _deviceBindState.value?.isScanning = false
            }
        }
    }

    fun selectDevice(device: ScannedDevice) {
        _deviceBindState.value?.selectDevice(device)
    }

    /**
     * True for an AR99 with its exact project ID. CoreBluetooth gives the manufacturer data alone
     * (company ID first), so it is wrapped as one advertising structure for the shared parser.
     */
    private fun isAr99Advertisement(advertisementData: Map<String, Any>): Boolean {
        val data = (advertisementData[CBAdvertisementDataManufacturerDataKey] as? NSData)?.toKotlinBytes() ?: return false
        if (data.size > 254) return false
        return Ar99Advertisement.parse(byteArrayOf((data.size + 1).toByte(), 0xFF.toByte()) + data + byteArrayOf(0)) != null
    }

    fun selectDeviceClass(deviceClass: DeviceClass) {
        _deviceBindState.value?.selectDeviceClass(deviceClass)
    }

    fun dismissConnection() {
        _deviceBindState.value?.dismissConnection()
    }

    fun closeDeviceBind(message: String = "") {
        // Closed after a choice: the search has its result already.
        UsageAnalytics.recorder?.ended(
            UsageFeature.GLASSES_SEARCH,
            if (_deviceBindState.value?.devices.isNullOrEmpty()) "none_found" else "none_chosen",
        )
        scanJob?.cancel()
        bleManager.stopScan()
        _deviceBindState.value = null
        if (message.isNotEmpty()) updateState { it.copy(agentLastError = message) }
    }

    fun confirmConnection() {
        _deviceBindState.value?.confirmConnection(canConnect = { true })?.let(::checkThenConnect)
    }

    fun confirmManualProtocol(deviceClass: DeviceClass) {
        _deviceBindState.value?.confirmManualProtocol(deviceClass, canConnect = { true })?.let(::connectChosenProtocol)
    }

    /** The AQC chip: HeyCyan protocol with hotspot media sync (Android DeviceBindDestination, aqcMode = true). */
    fun confirmAqcProtocol() {
        _deviceBindState.value?.confirmManualProtocol(DeviceClass.HEY_CYAN, canConnect = { true }, aqcMode = true)
            ?.let(::connectChosenProtocol)
    }

    /** A protocol the user picked by hand also sets the device's AQC mode, as Android's DeviceProfileStore.setAqcMode. */
    private fun connectChosenProtocol(connection: DeviceBindConnection) {
        if (connection.deviceClass == DeviceClass.HEY_CYAN) IosAqcMode.setEnabled(connection.device.macAddress, connection.aqcMode)
        checkThenConnect(connection)
    }

    // ── Pairing check (Android DeviceBindDestination.connect / checkProtocolThenConnect) ──

    /** Scan-row evidence by identifier, from the current scan. */
    private val scanEvidence = mutableMapOf<String, ScanEvidence>()

    private var protocolCheckRunning = false

    /**
     * The instant scan-row check: glasses that look like another family warn first; families with a protocol check get
     * it before they connect. Meta, MYVU and MemoMind only get the scan-row warning, as on Android.
     */
    private fun checkThenConnect(connection: DeviceBindConnection) {
        if (protocolCheckRunning) return
        val evidence = scanEvidence[connection.device.macAddress] ?: ScanEvidence(null, ScanEvidenceStrength.NONE)
        val check = PairingScanCheck.decide(connection.deviceClass, evidence)
        DiagnosticEvents.info(
            DiagnosticSubsystem.BLE,
            "pairing scan check",
            mapOf(
                "chosen" to connection.deviceClass.name + if (connection.aqcMode) "+AQC" else "",
                "evidence" to "${evidence.family?.name ?: "none"}/${evidence.strength.name}",
                "action" to check.action.name,
            ),
        )
        when (check.action) {
            ScanCheckAction.CONNECT -> connect(connection)
            ScanCheckAction.WARN -> {
                val suggested = check.suggested ?: return connect(connection)
                scope.launch { warnLooksLikeOtherGlasses(connection, suggested) }
            }
            ScanCheckAction.PROBE -> scope.launch { checkProtocolThenConnect(connection) }
        }
    }

    /** The scan row looks like other glasses than the ones chosen (Android warnLooksLikeOtherGlasses). */
    private suspend fun warnLooksLikeOtherGlasses(connection: DeviceBindConnection, suggested: DeviceClass) {
        val chosen = connection.deviceClass
        val name = connection.device.advertisedName?.takeIf { it.isNotBlank() } ?: getString(Res.string.i18n_pairing_these_glasses)
        val suggestedName = if (suggested == DeviceClass.HEY_CYAN) "HeyCyan / AQC" else suggested.displayName()
        val hint = when (chosen) {
            DeviceClass.META_RAYBAN -> getString(Res.string.i18n_pairing_meta_hint)
            DeviceClass.MEIZU_MYVU -> getString(Res.string.i18n_pairing_myvu_hint)
            else -> null
        }
        val choice = AppDialogs.choose3(
            title = getString(Res.string.i18n_pairing_looks_like_title, chosen.displayName()),
            message = getString(Res.string.i18n_pairing_looks_like_message, name, suggestedName) + (hint?.let { " $it" } ?: ""),
            confirmLabel = getString(Res.string.i18n_pairing_connect_as, suggestedName),
            neutralLabel = getString(Res.string.i18n_pairing_keep, chosen.displayName()),
            cancelLabel = getString(Res.string.action_cancel),
        )
        when (choice) {
            0 -> {
                val switched = connection.copy(deviceClass = suggested, aqcMode = false)
                if (suggested == DeviceClass.HEY_CYAN) IosAqcMode.setEnabled(switched.device.macAddress, false)
                if (suggested in DeviceBindViewModel.CONSUMER_PROTOCOLS) checkThenConnect(switched) else connect(switched)
            }
            1 -> connect(connection)
            else -> Unit
        }
    }

    /**
     * Before the pairing connects (Android checkProtocolThenConnect): a short link reads the glasses' GATT services and
     * firmware ([IosBleManager.probe]). Another family's: switch (default) or keep; none we know: connect anyway or
     * cancel; AQC firmware: AQC mode on without asking. A failed check connects as chosen.
     */
    private suspend fun checkProtocolThenConnect(connection: DeviceBindConnection) {
        val chosen = connection.deviceClass
        val address = connection.device.macAddress
        // The check ends a link these glasses already have (or the wait for it); a cancelled pairing gets it back.
        val wasSelected = lastDiscoveredIdentifier == address &&
            (bleManager.connectedDeviceMac.value == address || bleManager.isWaitingForGlasses)
        protocolCheckRunning = true
        AppDialogs.toast(getString(Res.string.i18n_pairing_checking))
        val evidence = try {
            scanJob?.cancel()
            bleManager.stopScan()
            bleManager.probe(address)
        } finally {
            protocolCheckRunning = false
        }
        val detection = evidence?.let(GlassesProtocolDetector::detect)
        val decision = GlassesProtocolDetector.decide(chosen, connection.aqcMode, detection)
        DiagnosticEvents.info(
            DiagnosticSubsystem.BLE,
            "pairing protocol check",
            mapOf(
                "chosen" to chosen.name + if (connection.aqcMode) "+AQC" else "",
                "detected" to (detection?.family?.name ?: if (evidence == null) "check failed" else "none") +
                    if (detection?.aqc == true) "+AQC" else "",
                "source" to detection?.source.orEmpty(),
                "firmware" to detection?.firmware.orEmpty(),
                "action" to decision.action.name,
                "services" to evidence?.gattServices.orEmpty().joinToString(","),
            ),
        )
        val cancelled = { if (wasSelected) bleManager.keepConnected(address) }
        when (decision.action) {
            PairingAction.CONNECT, PairingAction.CONNECT_UNVERIFIED -> connect(connection)
            PairingAction.CONNECT_WITH_AQC_SWITCHED -> {
                IosAqcMode.setEnabled(address, true)
                AppDialogs.toast(getString(Res.string.i18n_pairing_aqc_switched, detection?.firmware.orEmpty()), long = true)
                connect(connection.copy(aqcMode = true))
            }
            PairingAction.ASK_SWITCH_FAMILY -> {
                val detected = decision.family
                val familyName = if (decision.aqc) "AQC" else detected.displayName()
                val firmware = detection?.firmware?.let { " " + getString(Res.string.i18n_pairing_firmware, it) }.orEmpty()
                val choice = AppDialogs.choose3(
                    title = getString(Res.string.i18n_pairing_protocol_title, familyName),
                    message = getString(Res.string.i18n_pairing_protocol_message, chosen.displayName(), familyName, firmware),
                    confirmLabel = getString(Res.string.i18n_pairing_connect_as, familyName),
                    neutralLabel = getString(Res.string.i18n_pairing_keep, chosen.displayName()),
                    cancelLabel = getString(Res.string.action_cancel),
                )
                when (choice) {
                    0 -> {
                        if (detected == DeviceClass.HEY_CYAN) IosAqcMode.setEnabled(address, decision.aqc)
                        connect(connection.copy(deviceClass = detected, aqcMode = decision.aqc))
                    }
                    1 -> connect(connection)
                    else -> cancelled()
                }
            }
            PairingAction.ASK_UNKNOWN -> {
                val keep = AppDialogs.confirm(
                    title = getString(Res.string.i18n_pairing_unknown_title),
                    message = getString(Res.string.i18n_pairing_unknown_message, chosen.displayName()),
                    confirmLabel = getString(Res.string.i18n_pairing_connect_anyway),
                    cancelLabel = getString(Res.string.action_cancel),
                )
                if (keep) connect(connection) else cancelled()
            }
        }
    }

    /** Drops this link, then pairs as another family. */
    private suspend fun reconnectAs(connection: DeviceBindConnection) {
        bleManager.disconnect()
        withTimeoutOrNull(5_000L) { bleManager.connectionState.first { it == BleConnectionState.DISCONNECTED } }
        if (connection.deviceClass == DeviceClass.HEY_CYAN) IosAqcMode.setEnabled(connection.device.macAddress, connection.aqcMode)
        connect(connection)
    }

    /** Runs a pairing chosen in [DeviceBindViewModel] for the classes the iOS host can drive. */
    private fun connect(connection: DeviceBindConnection) {
        val device = connection.device
        UsageAnalytics.recorder?.run {
            succeeded(UsageFeature.GLASSES_SEARCH, connection.deviceClass.name)
            // Audio and MYVU glasses are only selected (nothing reports their link); Meta glasses count in pairMetaGlasses.
            if (connection.deviceClass !in setOf(DeviceClass.GENERIC_AUDIO, DeviceClass.MEIZU_MYVU, DeviceClass.META_RAYBAN)) {
                pairingStarted(connection.deviceClass.name)
            }
        }
        when (connection.deviceClass) {
            DeviceClass.META_RAYBAN -> pairMetaGlasses()
            // The Mentra SDK connects to the chosen glasses (by identifier, then name).
            DeviceClass.MENTRA_LIVE,
            DeviceClass.EVEN_G1,
            DeviceClass.EVEN_G2,
            DeviceClass.MENTRA_DISPLAY,
            DeviceClass.NIMO,
            DeviceClass.XINGYI_AR99,
            -> pairSdkGlasses(
                connection.deviceClass,
                device.advertisedName ?: connection.deviceClass.displayName(),
                identifier = device.macAddress,
            )
            DeviceClass.GENERIC_AUDIO -> saveProfileAndConnect(device, DeviceClass.GENERIC_AUDIO, connect = false)
            // The MYVU app relay is RFCOMM-only; keep the profile for the assistant over Bluetooth audio.
            DeviceClass.MEIZU_MYVU -> saveProfileAndConnect(device, DeviceClass.MEIZU_MYVU, connect = false)
            DeviceClass.UNKNOWN -> closeDeviceBind("Unknown device type.")
            else -> saveProfileAndConnect(device, connection.deviceClass)
        }
    }

    /**
     * Meta glasses pair through the Meta AI app, not a BLE scan (Android: MetaPairingActivity). Other glasses already set
     * up are replaced only once the user confirms (Android DeviceBindDestination.pairMetaGlassesFromButton).
     */
    fun pairMetaGlasses() {
        scope.launch {
            val saved = deviceProfileRepository.getAll().maxByOrNull { it.lastConnectedAt }
            val savedClass = saved?.selectedClass?.let { value -> DeviceClass.entries.firstOrNull { it.name == value } }
            val family = PairingScanCheck.savedGlassesBeforeMetaSetup(
                saved?.let { profile ->
                    DeviceProfile(
                        macAddress = profile.macAddress,
                        advertisedName = profile.advertisedName,
                        detectedClass = DeviceClass.entries.firstOrNull { it.name == profile.detectedClass } ?: DeviceClass.UNKNOWN,
                        selectedClass = savedClass ?: DeviceClass.UNKNOWN,
                        userOverridden = profile.userOverridden,
                    )
                },
                metaProfileId = DeviceClass.META_RAYBAN.name,
            )
            if (family != null) {
                val label = if (family == DeviceClass.HEY_CYAN) "HeyCyan / AQC" else family.displayName()
                val name = saved?.advertisedName?.takeIf { it.isNotBlank() }?.let { " \"$it\"" }.orEmpty()
                PlatformLogger.i(ASSISTANT_TAG, "Meta setup asked while $family glasses are set up; asking first")
                val switch = IosMediaPlatform.confirm(
                    title = getString(Res.string.i18n_meta_switch_title, label),
                    message = getString(Res.string.i18n_meta_switch_message, label, name),
                    confirmTitle = getString(Res.string.i18n_meta_switch_confirm),
                    cancelTitle = getString(Res.string.i18n_meta_switch_keep, label),
                )
                if (!switch) {
                    PlatformLogger.i(ASSISTANT_TAG, "Kept $family glasses instead of Meta setup")
                    return@launch
                }
                PlatformLogger.i(ASSISTANT_TAG, "Switching from $family glasses to Meta setup")
            }
            UsageAnalytics.recorder?.pairingStarted(DeviceClass.META_RAYBAN.name)
            pairSdkGlasses(DeviceClass.META_RAYBAN, "Meta glasses")
        }
    }

    /** [identifier] empty: the SDK connects to the first glasses it finds (Meta pairs in the Meta AI app). */
    private fun pairSdkGlasses(deviceClass: DeviceClass, name: String, identifier: String = "") {
        closeDeviceBind()
        scope.launch { if (bleManager.isConnected()) bleManager.disconnect() }
        applySelectedClass(deviceClass)
        otherGlasses.missingSdkMessage()?.let { message ->
            updateState { it.copy(agentLastError = message) }
            return
        }
        updateState { it.copy(agentLastError = "Connecting to $name…") }
        scope.launch {
            // Meta finishes pairing in the Meta AI app, so keep the choice even if that is still pending.
            if (deviceClass == DeviceClass.META_RAYBAN) saveProfile(deviceClass.name, name, deviceClass)
            connectSdk(identifier, name).onSuccess { connected ->
                lastDiscoveredIdentifier = connected
                saveProfile(connected.ifBlank { deviceClass.name }, name, deviceClass)
                updateState { it.copy(agentLastError = "") }
            }
        }
    }

    private suspend fun saveProfile(identifier: String, name: String?, deviceClass: DeviceClass) {
        selectedName = name
        deviceProfileRepository.upsert(
            DeviceProfileEntity(
                macAddress = identifier,
                advertisedName = name,
                detectedClass = deviceClass.name,
                selectedClass = deviceClass.name,
                userOverridden = true,
                lastConnectedAt = platformCurrentTimeMillis(),
            ),
        )
    }

    private fun saveProfileAndConnect(device: ScannedDevice, deviceClass: DeviceClass, connect: Boolean = true) {
        closeDeviceBind()
        applySelectedClass(deviceClass)
        lastDiscoveredIdentifier = device.macAddress
        if (deviceClass == DeviceClass.MEIZU_MYVU) {
            updateState { it.copy(agentLastError = IosOtherGlasses.MEIZU_UNSUPPORTED) }
        }
        scope.launch {
            if (deviceClass == DeviceClass.TUNEBUDS) IosTuneBudsAdvert.onPaired(device.macAddress)
            saveProfile(device.macAddress, device.advertisedName, deviceClass)
            if (connect) connectTo(device.macAddress, device.advertisedName) else bleManager.disconnect()
        }
    }

    /** [automatic]: nobody asked for it now (app launch), so a failure is not shown. */
    private suspend fun connectTo(identifier: String, name: String? = null, automatic: Boolean = false) {
        // MemoMind prefers iAP2 when this build may open it; otherwise it connects over BLE below.
        if (selectedDeviceClass == DeviceClass.MEMOMIND && memoMindGlasses.connectAccessoryIfAvailable()) return
        if (otherGlasses.usesSdk) {
            val target = identifier.takeIf { it != selectedDeviceClass.name }.orEmpty()
            if (automatic) dashboardNotices.quietly { connectSdk(target, name.orEmpty()) } else connectSdk(target, name.orEmpty())
            return
        }
        runCatching { withTimeout(IOS_BLE_CONNECT_TIMEOUT_MS) { bleManager.connect(identifier) } }
            .onFailure { error ->
                PlatformLogger.i(ASSISTANT_TAG, "Not connected (automatic=$automatic, waiting=${bleManager.isWaitingForGlasses}): ${error.message}")
                if (automatic) return
                val message = when {
                    // The request stays with iOS, so the glasses still connect when they appear.
                    error is TimeoutCancellationException -> getString(Res.string.ios_shell_waiting)
                    // Another choice of the user ended this one.
                    !bleManager.isWaitingForGlasses -> return
                    else -> error.message ?: "Connection failed"
                }
                updateState { it.copy(agentLastError = message) }
            }
    }

    /** Connects through the family's SDK, and keeps trying for SDKs that do not do so themselves. */
    private suspend fun connectSdk(identifier: String, name: String): Result<String> {
        if (!reconnectsSdk) return otherGlasses.connectSdk(identifier, name)
        sdkReconnect.started(identifier)
        return otherGlasses.connectSdk(identifier, name).onFailure { sdkReconnect.onLost() }
    }

    private fun reconnect() {
        scope.launch {
            val identifier = lastDiscoveredIdentifier
                ?: deviceProfileRepository.getAll().maxByOrNull { it.lastConnectedAt }?.macAddress
            if (identifier == null) {
                openDeviceBind()
            } else {
                connectTo(identifier)
            }
        }
    }

    /** Wake word / AI button: run the action chosen in "Wake word action" (Android: AiWakeWordRoute). */
    private suspend fun onGlassesAiVoice() {
        // A voice question would open a second microphone on top of Live.
        if (com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.isRunning) {
            PlatformLogger.i(ASSISTANT_TAG, "Wake word during Gemini Live: ignored")
            return
        }
        if (assistant.isBusy) return
        // Android 2.6.0: the same setup check as the other entry points. A local model that isn't ready makes the
        // glasses say why (after leaving their AI voice mode); the question never goes to the cloud instead.
        val wakeKind = if (AssistantPrefs.WakeWord.route.get() == AiWakeWordRoute.IMAGE_QUESTION) IosQuestionKind.IMAGE else IosQuestionKind.VOICE
        if (announceSetupIssue(wakeKind, "wake word", releaseAiMode = true)) return
        // Latency is measured from here (IosQuestionLatency): the press / "Hey Cyan" event.
        val wakeAt = platformElapsedRealtimeMillis()
        // Background time until the turn ends; 10 s more covers an AI photo still arriving over BLE.
        IosBackgroundExecution.holdTurn("Glasses AI voice", scope, lingerMs = 10_000L) { assistant.isBusy }
        // Android stopGlassesAiAudio: end the glasses' own AI voice mode first, otherwise they
        // stay busy and reject the AI photo.
        // The setting itself (Settings or accessible mode may have changed it): "Image question" = photo with every
        // question (WakePhoto). Both start the voice question; the photo one also starts the photo right away.
        val photoEveryQuestion = AssistantPrefs.WakeWord.route.get() == AiWakeWordRoute.IMAGE_QUESTION
        val screenOffStream = IosBackgroundExecution.isInBackground && IosGlassesVoiceStream.isAvailable
        if (screenOffStream && photoEveryQuestion) {
            // Screen off, photo with every question: the glasses refuse the camera in their AI voice mode, so the photo
            // (IosHeyCyanGlasses' thumbnail) takes them out of it, which also ends the microphone stream "Hey Cyan"
            // opened. The question opens a new one after the shutter (a second beep) and the photo crosses Bluetooth
            // while the user speaks: the screen-off priority is speed.
            PlatformLogger.i(ASSISTANT_TAG, "Wake in the background with photo with every question: photo first, then the glasses' microphone")
        } else if (screenOffStream) {
            // Screen off: the question is heard through the glasses' own microphone stream, which "Hey Cyan" already
            // opened (their AI voice mode is speech-recognition mode 7). Releasing it here and opening it again made a
            // second beep; IosGlassesVoiceStream uses it as is and closes it at the end.
            PlatformLogger.i(ASSISTANT_TAG, "Wake in the background: keeping the glasses' microphone stream (no AI-mode release)")
        } else if (WAKE_RELEASE_IN_BACKGROUND) {
            // A voice question starts listening at once (Android's stopGlassesAiAudio is fire-and-forget); a photo
            // request or the end-of-turn release waits for this one ([afterWakeRelease]).
            vendor?.let { bridge -> releaseAiModeInBackground(bridge, wakeAt) }
        } else {
            vendor?.let { QcsdkAssistantHooks(it).releaseAiMode() }
            delay(WAKE_RELEASE_SETTLE_MS)
        }
        PlatformLogger.i(ASSISTANT_TAG, "Wake word: voice question" + if (photoEveryQuestion) " with a photo (photo with every question)" else "")
        IosQuestionLatency.begin("wake", wakeAt)
        IosQuestionLatency.step("wake word received")
        if (photoEveryQuestion) {
            // The glasses refuse the camera while in their AI voice mode: the photo waits for the wake's release.
            IosQuestionPhotoPrefetch.startOnWake(photoNow = true, closesStream = screenOffStream) { wakeAiModeRelease?.join() }
            // The question starts after the shutter: the beep comes once the photo is taken (~2.5 s), then the photo
            // crosses Bluetooth while the user speaks.
            IosQuestionPhotoPrefetch.awaitWakeShot(timeoutMs = WAKE_SHOT_TIMEOUT_MS, settleMs = WAKE_SHOT_SETTLE_MS)
        } else {
            IosQuestionPhotoPrefetch.voiceWake()
            IosGlassesWakeSound.onWake(wakeAt) { wakeAiModeRelease?.join() }
        }
        assistant.askByVoice()
    }

    /**
     * Android GlassesQuestions.handleAiWakeWordActivation for glasses whose wake arrives in their own protocol (EyeVue's
     * AI wake word, TuneBuds' AI chat): the phone answers. What the glasses started is ended first ([release]: EyeVue
     * stopVoiceRecognition, TuneBuds closeAiChat), then the setup check, then "Wake-word action": a voice question, or
     * a photo question (the family's AI photo while the question is heard).
     */
    private suspend fun onFamilyWake(source: String, release: suspend () -> Unit) {
        if (com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.isRunning) {
            PlatformLogger.i(ASSISTANT_TAG, "$source wake during Gemini Live: ignored")
            return
        }
        if (assistant.isBusy) return
        val wakeAt = platformElapsedRealtimeMillis()
        val image = AssistantPrefs.WakeWord.route.get() == AiWakeWordRoute.IMAGE_QUESTION
        PlatformLogger.i(ASSISTANT_TAG, "AI wake activation source=$source route=${if (image) "image" else "voice"}")
        release()
        if (announceSetupIssue(if (image) IosQuestionKind.IMAGE else IosQuestionKind.VOICE, "$source wake word", releaseAiMode = false)) return
        IosBackgroundExecution.holdTurn("Glasses wake", scope, lingerMs = 10_000L) { assistant.isBusy }
        IosQuestionLatency.begin("wake", wakeAt)
        IosQuestionLatency.step("$source wake received")
        IosQuestionPhotoPrefetch.voiceWake()
        val device = selectedDevice
        when {
            !image -> assistant.askByVoice()
            device.canTakeAiPhoto -> assistant.startPhotoQuestion { device.requestAiPhoto() }
            else -> updateState { it.copy(agentLastError = device.aiPhotoUnavailableMessage) }
        }
    }

    /** The wake's AI-mode release still running while a voice question listens (null once it ended). */
    private var wakeAiModeRelease: Job? = null

    /** Sends SPEECH_RECOGNITION_STOP without waiting; logs how long listening would have waited for it. */
    private fun releaseAiModeInBackground(bridge: com.fersaiyan.cyanbridge.shared.ble.VendorGlassesBridge, wakeAt: Long) {
        PlatformLogger.i(ASSISTANT_TAG, "Wake: glasses AI-mode release sent in the background; listening starts now")
        val job = scope.launch {
            val started = platformElapsedRealtimeMillis()
            QcsdkAssistantHooks(bridge).releaseAiMode()
            val took = platformElapsedRealtimeMillis() - started
            PlatformLogger.i(
                ASSISTANT_TAG,
                "Wake: glasses AI-mode release took $took ms in the background (wake +${platformElapsedRealtimeMillis() - wakeAt} ms); " +
                    "listening started ${took + WAKE_RELEASE_SETTLE_MS} ms sooner (release + $WAKE_RELEASE_SETTLE_MS ms pause)",
            )
        }
        wakeAiModeRelease = job
        job.invokeOnCompletion { if (wakeAiModeRelease === job) wakeAiModeRelease = null }
    }

    /**
     * The turn's glasses hooks, once the wake's background release has ended: the AI photo and the end-of-turn
     * release are QCSDK device-mode commands too, so they never overlap it (it normally ends long before them).
     */
    private fun com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks.afterWakeRelease():
        com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks {
        val pending = wakeAiModeRelease?.takeIf { it.isActive } ?: return this
        val base = this
        suspend fun awaitRelease(what: String) {
            if (!pending.isActive) return
            val started = platformElapsedRealtimeMillis()
            pending.join()
            PlatformLogger.i(ASSISTANT_TAG, "Wake: $what waited ${platformElapsedRealtimeMillis() - started} ms for the AI-mode release")
        }
        return object : com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks by base {
            override suspend fun photoForQuestion(): ByteArray? {
                awaitRelease("the question photo")
                return base.photoForQuestion()
            }

            override suspend fun afterAnswer() {
                awaitRelease("the end-of-turn release")
                base.afterAnswer()
            }

            override suspend fun onNoQuestion() {
                awaitRelease("the no-question release")
                base.onNoQuestion()
            }
        }
    }

    /** A photo from any glasses: the walking aid takes it, otherwise it starts an image question. */
    private fun answerGlassesPhoto(bytes: ByteArray) {
        if (com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.offerGlassesPhoto(bytes)) return
        IosBackgroundExecution.holdTurn("Glasses photo", scope) { assistant.isBusy }
        if (pluginsRuntime.isWalkingAidActive) {
            pluginsRuntime.onGlassesImage(bytes)
        } else if (IosAssistantSetupGate.blockingIssue(IosQuestionKind.IMAGE) != null) {
            // Android onHeyCyanPhotoReady: the glasses' AI photo is a photo question, with the same setup check.
            scope.launch { announceSetupIssue(IosQuestionKind.IMAGE, "glasses photo", releaseAiMode = false) }
        } else {
            // One image question at a time: a new photo replaces the previous turn.
            assistant.askAboutPhoto(bytes)
        }
    }

    /**
     * Android GlassesQuestions.announceSetupIssue at a glasses entry point: when the question can't run (the local model
     * is downloading, being checked, failed or missing, or can't see photos), the glasses say why and true is returned.
     */
    private suspend fun announceSetupIssue(kind: IosQuestionKind, source: String, releaseAiMode: Boolean): Boolean {
        if (IosAssistantSetupGate.blockingIssue(kind) == null) return false
        var speaking = true
        // The cue is spoken in the background too (the mixable speech route); keep the app running until it ends.
        IosBackgroundExecution.holdTurn("Setup cue", scope) { speaking }
        try {
            if (releaseAiMode) vendor?.let { QcsdkAssistantHooks(it).releaseAiMode() }
            IosAssistantSetupGate.announceIfBlocked(kind, source)
        } finally {
            speaking = false
        }
        return true
    }

    /** Accessible mode: says why a question got no answer, once that question has ended. */
    private fun speakNotice(notice: com.fersaiyan.cyanbridge.shared.ui.accessible.AssistantNotice) {
        scope.launch {
            val message = org.jetbrains.compose.resources.getString(notice.message)
            // The failure is reported from inside the question; speak once it has ended.
            kotlinx.coroutines.withTimeoutOrNull(5_000L) { while (assistant.isBusy) kotlinx.coroutines.delay(100L) }
            speakAloud(message)
        }
    }

    /** Reads [text] aloud (through the glasses when connected), unless a question is running. */
    fun speakAloud(text: String) {
        if (assistant.isBusy) return
        IosChatPlatform.stopSpeaking()
        scope.launch {
            IosChatPlatform.speak(text)
            IosRecordingGuard.releaseAudio()
        }
    }

    /** Keeps a spoken answer in the "Glasses" chat, with the photo attached to the first one. */
    private suspend fun saveGlassesAnswer(question: String, answer: String, photo: ByteArray?) {
        // Accessible mode's "Last answer" and "All answers".
        com.fersaiyan.cyanbridge.shared.assistant.AssistantAnswerLog.record(answer, question = question, aboutPhoto = photo != null)
        val now = platformCurrentTimeMillis()
        val photoFile = photo?.let { bytes ->
            "chat-image-$now.jpg".takeIf { IosMediaPlatform.writeFile(PlatformFilePaths.dataDirectory() + "/" + it, bytes) }
        }
        val userContent = photoFile?.let { com.fersaiyan.cyanbridge.shared.chat.ChatImageMarkup.attach(it, question) } ?: question
        if (chatRepository.getChat(GLASSES_CHAT_ID) == null) {
            chatRepository.insertChat(ChatEntity(id = GLASSES_CHAT_ID, title = getString(Res.string.i18n_ios_app_glasses_chat_title), createdAt = now, updatedAt = now))
        }
        chatRepository.insertMessage(ChatMessageEntity("user-$now", GLASSES_CHAT_ID, "user", userContent, now))
        chatRepository.insertMessage(ChatMessageEntity("assistant-$now", GLASSES_CHAT_ID, "assistant", answer, now + 1))
    }

    private fun applySelectedClass(deviceClass: DeviceClass) {
        if (selectedDeviceClass != deviceClass) updateState { it.copy(wearingDetectionEnabled = null) }
        selectedDeviceClass = deviceClass
        sdkReconnect.stop()
        bleManager.commandsAllowed = deviceClass != DeviceClass.UNKNOWN && deviceClass != DeviceClass.GENERIC_AUDIO
        bleManager.attachVendorOnConnect = deviceClass == DeviceClass.HEY_CYAN
        bleManager.preferredWriteCharacteristicUuid = when (deviceClass) {
            DeviceClass.EYEVUE -> EyevueProtocol.COMMAND_WRITE_UUID
            DeviceClass.TUNEBUDS -> IosTuneBudsSession.WRITE_UUID
            DeviceClass.MEMOMIND -> IosMemoMindBleTransport.WRITE_UUID
            else -> null
        }
        otherGlasses.select(deviceClass)
        if (otherGlasses.usesSdk || deviceClass in NO_LINK_CLASSES) bleManager.stopReconnecting()
        memoMindGlasses.select(deviceClass == DeviceClass.MEMOMIND)
        updateState { it.copy(deviceClassLabel = deviceClass.displayName()) }
        updateConnectionCapabilities()
    }

    private fun updateState(transform: (GlassesDashboardUiState) -> GlassesDashboardUiState) {
        val before = _dashboardState.value
        _dashboardState.value = transform(before)
        onDashboardWritten(before)
    }

    /** What follows from a change of the dashboard, whoever made it. */
    private fun onDashboardWritten(before: GlassesDashboardUiState) {
        val now = _dashboardState.value
        UsageAnalytics.recorder?.glassesLinked(selectedDeviceClass.name, selectedDevice.isLinked)
        if (now.agentLastError != before.agentLastError) dashboardNotices.onStatusLine(now.agentLastError)
        // The wearing switch shows once the glasses reported its state.
        if ((now.wearingDetectionEnabled == null) != (before.wearingDetectionEnabled == null)) updateConnectionCapabilities()
        if (now.transfer.isFinished && !before.transfer.isFinished) onMediaSyncEnded(now.transfer)
    }

    /** A family's sync card reached its result: a full bar is a success, on every family. */
    private fun onMediaSyncEnded(result: GlassesTransferUiState) {
        val success = result.progress == 1f
        val stage = when {
            success -> ""
            result.progress == null -> "other"
            else -> "download_failed"
        }
        val fields = mapOf("family" to selectedDeviceClass.name, "success" to success.toString(), "counts" to result.countsLabel, "result" to result.detail)
        if (success) {
            DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "media sync ended", fields)
        } else {
            DiagnosticEvents.error(DiagnosticSubsystem.SYNC, "media sync failed", fields)
        }
        IosProductAnalytics.recordSyncAttempt(selectedDeviceClass.name, success, stage, firmwareVersion())
    }

    private fun firmwareVersion(): String? = when (selectedDeviceClass) {
        DeviceClass.HEY_CYAN -> heyCyan.bleVersions?.second
        DeviceClass.TUNEBUDS -> otherGlasses.tuneBuds.state.value.firmwareVersion
        else -> selectedDevice.reportedFirmware
    }

    private suspend fun recordGlassesSnapshot() {
        if (selectedDeviceClass == DeviceClass.UNKNOWN) return
        val identifier = lastDiscoveredIdentifier
        val saved = deviceProfileRepository.getAll().firstOrNull { it.macAddress == identifier }
        IosProductAnalytics.recordGlassesSnapshot(
            mapOf(
                "family" to selectedDeviceClass.name,
                "selected_class" to selectedDeviceClass.name,
                "detected_class" to (saved?.detectedClass ?: selectedDeviceClass.name),
                "ble_name" to (bleManager.connectedDeviceName ?: selectedName),
                "ble_firmware" to (firmwareVersion() ?: runCatching { bleManager.requestFirmwareVersion() }.getOrNull()),
                "ble_hardware" to heyCyan.bleVersions?.first?.takeIf { selectedDeviceClass == DeviceClass.HEY_CYAN },
            ),
            aqcMode = selectedDeviceClass == DeviceClass.HEY_CYAN && IosAqcMode.isEnabled(identifier),
        )
    }

    /** The glasses section of a support report (Android DiagnosticsCollector.glasses). */
    private fun glassesReport(): Map<String, String> {
        val state = _dashboardState.value
        return buildMap {
            put("family", selectedDeviceClass.name)
            (bleManager.connectedDeviceName ?: selectedName)?.let { put("ble_name", it) }
            firmwareVersion()?.let { put("firmware_version", it) }
            heyCyan.bleVersions?.first?.takeIf { selectedDeviceClass == DeviceClass.HEY_CYAN }?.let { put("hardware_version", it) }
            state.deviceInfoLabel?.let { put("device_info", it.replace('\n', ' ')) }
            put("connection", state.connectionLabel)
            put("linked", selectedDevice.isLinked.toString())
            put("connects_by_itself", bleManager.isWaitingForGlasses.toString())
            put("bluetooth_on", bleManager.isBluetoothEnabled.value.toString())
            put("battery_pct", state.batteryPercent?.toString() ?: "unknown")
            state.mediaCounts?.let { put("media_on_glasses", "${it.photos} photos, ${it.videos} videos, ${it.audio} audio") }
            put("audio_connected", glassesAudioConnected()?.toString() ?: "unknown")
            if (selectedDeviceClass == DeviceClass.HEY_CYAN) {
                put("vendor_sdk_attached", (vendor != null).toString())
                put("aqc_mode", IosAqcMode.isEnabled(lastDiscoveredIdentifier).toString())
            }
            if (bleManager.isConnected()) {
                put("write_limit_bytes", bleManager.maximumWriteLength().toString())
                bleManager.discoveredServiceUuids()?.let { put("gatt_services", it.joinToString(",")) }
            }
            put("video_recording", state.isVideoRecording.toString())
            put("exclusive_session", GlassesSessionCoordinator.currentSession()?.name ?: "none")
        }
    }

    /** The shared family gating of the selected glasses, with the iOS differences. */
    private fun updateConnectionCapabilities() {
        val device = selectedDevice
        IosGlassesLiveVideo.onGlassesChanged(device)
        updateState {
            it.withIosFamilyGating(device, IosGlassesLiveVideo.preview.value.takeIf { device.liveVideo != null }, IosFamilyOta::canInstall)
        }
        // Android GlassesLinkState -> ModelResidency: "Keep AI ready while glasses are connected".
        IosModelResidency.onGlassesLink(device.isLinked, device.profile.deviceClass.name.lowercase())
    }
}

/** The plugins' voice tags for both question paths (spoken questions and the transcript path). */
private interface PluginVoiceHooks : IosSpokenPlugins, com.fersaiyan.cyanbridge.shared.assistant.AssistantPlugins
