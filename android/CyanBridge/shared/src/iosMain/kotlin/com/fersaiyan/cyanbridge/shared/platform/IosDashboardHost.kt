package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.ai.image.ImageThumbnailQuality
import com.fersaiyan.cyanbridge.shared.assistant.GlassesAssistant
import com.fersaiyan.cyanbridge.shared.glasses.AiWakeWordRoute
import com.fersaiyan.cyanbridge.shared.glasses.FamilyFirmwareCommand
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardAction
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardHost
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDevice
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginShortcutAction
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

// Same options as Android's meeting capture timer: none, 15 min, 1 h, 3 h.
private val MEETING_TIMER_SECONDS = listOf<Long?>(null, 15L * 60L, 60L * 60L, 3L * 60L * 60L)

/**
 * iOS effects of the shared dashboard actions (Android: DashboardController). Controls the iOS
 * host does not have (local agent, OTA, Gemini Live, Wi-Fi ADB, transport permissions) keep the
 * [GlassesDashboardHost] defaults and end in [onActionUnavailable].
 */
internal class IosDashboardHost(
    private val state: MutableStateFlow<GlassesDashboardUiState>,
    private val scope: CoroutineScope,
    private val selectedGlasses: () -> IosGlassesDevice,
    private val assistant: GlassesAssistant,
    private val meetingRecorder: IosMeetingRecorder,
    private val pluginsRuntime: IosPluginsRuntime,
    private val launchGeminiLive: () -> Boolean,
    private val familyOta: () -> IosFamilyOta,
    /** Every write of [state], with the state before it. */
    private val onStateWritten: (before: GlassesDashboardUiState) -> Unit = {},
) : GlassesDashboardHost {
    override val selectedDevice: GlassesDevice get() = selectedGlasses()

    override var dashboard: GlassesDashboardUiState
        get() = state.value
        set(value) {
            val before = state.value
            state.value = value
            onStateWritten(before)
        }

    override fun updateDashboard(transform: (GlassesDashboardUiState) -> GlassesDashboardUiState) {
        dashboard = transform(state.value)
    }

    override fun onBlockedByExclusiveSession(session: GlassesSession) = updateDashboard {
        it.copy(agentLastError = "${session.label.replaceFirstChar { c -> c.uppercase() }} is using the glasses connection.")
    }

    override fun onActionUnavailable(action: GlassesDashboardAction) = updateDashboard {
        it.copy(
            agentLastError = when (action) {
                is GlassesDashboardAction.RequestOtaFirmware,
                GlassesDashboardAction.CancelOta,
                GlassesDashboardAction.DumpOtaInfo,
                GlassesDashboardAction.TestPullOta,
                -> "Firmware updates still require the Android app"
                else -> IOS_CONTROL_NOT_IMPLEMENTED
            },
        )
    }

    /** The firmware section; the updater refuses to install while the family's update is not verified on iPhone. */
    override fun familyFirmware(command: FamilyFirmwareCommand) = familyOta().updater.onCommand(command)

    override fun cancelOta() {
        familyOta().updater.cancel()
    }

    /** The iOS shell switches destinations itself. */
    override fun navigate(destination: AppDestination) = Unit

    override val meetingTimerLastIndex: Int get() = MEETING_TIMER_SECONDS.lastIndex

    override fun startMeetingCapture() {
        scope.launch {
            val timer = MEETING_TIMER_SECONDS[state.value.meeting.timerIndex]
            meetingRecorder.start(timer)?.let { error -> updateDashboard { it.copy(agentLastError = error) } }
        }
    }

    override fun stopMeetingCapture() {
        meetingRecorder.stopMeetingCapture()
    }

    override fun runNativePluginShortcut(action: NativePluginShortcutAction) {
        pluginsRuntime.runShortcut(action)
    }

    /** "Tutorial: glasses features" (Android DashboardController.openControlsGuide). */
    override fun openControlsGuide() = IosGlassesGuide.open(tour = false)

    override fun selectAssistantMode(mode: GlassesAssistantMode) {
        AgentPrefs.LocalAgent.glassesAssistantMode.set(mode.name)
        updateDashboard { it.copy(assistantMode = mode) }
    }

    override fun saveAiWakeWordRoute(route: AiWakeWordRoute) {
        AssistantPrefs.WakeWord.route.set(route)
    }

    override fun saveGeminiLiveImageDelay(seconds: Int): Int? =
        com.fersaiyan.cyanbridge.shared.live.LiveVisionChoice.save(seconds)

    /** Unknown values fall back to Clearer. */
    override fun saveImageThumbnailQuality(sdkValue: Int): ImageThumbnailQuality {
        val quality = ImageThumbnailQuality.entries.firstOrNull { it.sdkValue == sdkValue }
            ?: ImageThumbnailQuality.CLEARER
        AssistantPrefs.ImageQuestions.thumbnailQuality.set(quality.sdkValue)
        return quality
    }

    /** "Start Gemini Live now" (Android GeminiLiveQuestions.startNow): no opening prompt, the plan picks the mode. */
    override fun startGeminiLive() {
        // Already running: the Live card over every screen shows it. Otherwise only the walking aid keeps Live off.
        if (com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.isRunning) return
        if (!launchGeminiLive()) updateDashboard { it.copy(agentLastError = "Gemini Live is off while the walking aid runs.") }
    }

    /** Test voice: Android's setup dialog (and the glasses' cue) first when the local model isn't ready. */
    override fun askVoiceQuestion() {
        if (IosAssistantSetupGate.showIfBlocked(IosQuestionKind.VOICE) { block -> scope.launch { block() } }) return
        assistant.askByVoice()
    }

    /** Asks the selected glasses for a photo and listens for the question while it transfers. */
    override fun askImageQuestion() {
        if (IosAssistantSetupGate.showIfBlocked(IosQuestionKind.IMAGE) { block -> scope.launch { block() } }) return
        val device = selectedGlasses()
        if (device.canTakeAiPhoto) {
            assistant.startPhotoQuestion { device.requestAiPhoto() }
        } else {
            updateDashboard { it.copy(agentLastError = device.aiPhotoUnavailableMessage) }
        }
    }
}
