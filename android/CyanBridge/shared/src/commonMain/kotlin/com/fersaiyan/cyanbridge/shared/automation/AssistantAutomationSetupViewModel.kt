package com.fersaiyan.cyanbridge.shared.automation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenEffect
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenEffects
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

enum class IntegrationHealth {
    READY,
    NEEDS_SETUP,
    OUTDATED,
    WRONG_PROFILE,
    NOT_SELECTED,
    ENVIRONMENT_BLOCKED,
    NOT_VERSIONED,
}

/** Readiness of one Tasker-powered CyanBridge feature. */
data class IntegrationState(
    val id: String,
    val name: String,
    val installedVersion: String? = null,
    val requiredVersion: String? = null,
    val health: IntegrationHealth = IntegrationHealth.NEEDS_SETUP,
    val detail: String = "",
    val actionHint: String? = null,
) {
    val ready: Boolean get() = health == IntegrationHealth.READY
}

data class ExternalAssistantSetupUiState(
    val targetLabel: String = "Checking...",
    val ready: Boolean = false,
    val nextStep: String = "Checking Tasker integration setup",
    val checks: List<AssistantSetupCheck> = emptyList(),
    val integrations: List<IntegrationState> = emptyList(),
    val canImportProfile: Boolean = false,
    val canVerifyProfile: Boolean = false,
    val canTestVoice: Boolean = false,
    val profileActionLabel: String = "Import / update profile",
    val migrationNotice: String? = null,
    val lastImageState: String? = null,
)

data class AssistantSetupCheck(
    val title: String,
    val passed: Boolean,
    val detail: String,
)

/** What the Tasker setup screen inspects on the phone. */
data class AssistantAutomationSnapshot(
    val taskerInstalled: Boolean,
    val taskerVersion: String?,
    val taskerPackage: String,
    val taskerAccessibilityEnabled: Boolean,
    val autoInputInstalled: Boolean,
    val autoInputVersion: String?,
    val autoInputAccessibilityEnabled: Boolean,
    val integrations: List<IntegrationState>,
    val nextAction: String?,
    /** `gemini` or `chatgpt` when one is the default assistant; null otherwise. */
    val targetId: String?,
    val targetLabel: String,
    val targetPackage: String?,
    val defaultAssistantPackage: String?,
    /** Tasker as the assistant automation sees it. */
    val assistantTaskerInstalled: Boolean,
    val profileCompatible: Boolean,
    val phoneLocked: Boolean,
    val imageShareAvailable: Boolean,
    val voiceBlockingReason: String?,
    val lastImageState: String?,
    /** False when a shared photo opens another app's screen (Google Lens instead of Gemini). */
    val sharedPhotoReachesAssistant: Boolean = imageShareAvailable,
    /** CyanBridge may open other apps while it is not on the screen (Android's "display over other apps"). */
    val canOpenFromBackground: Boolean = true,
    /** The assistant opened (or not) at the last voice start in the chosen mode; null = never tried. */
    val voiceOpened: Boolean? = null,
    /** The last photo question was (not) sent in the assistant; null = never reported. */
    val photoQuestionSent: Boolean? = null,
    /** Name of the current profile in Tasker. */
    val profileName: String = "",
    /** The profile that answered last is the newest one, not an older one that still works. */
    val profileCurrent: Boolean = profileCompatible,
    /** When a profile last answered a check. */
    val profileVerifiedAtMs: Long = 0L,
)

/** Inspection and the Tasker broadcasts behind the setup screen. */
interface AssistantAutomationPlatform {
    fun inspect(): AssistantAutomationSnapshot

    /**
     * Asks the assistant's Tasker profile to report its version: the current one, or with [olderProfiles] the ones
     * from before profiles had their own names and events.
     */
    fun beginProfileCheck(targetLabel: String, olderProfiles: Boolean)

    /** Starts the assistant's voice as a wake word does, tells the user when it does not open, and returns then. */
    suspend fun testVoice()
}

/** Hands the bundled Tasker profile [assetName] to Tasker, after telling the user what to expect ([title], [message]). */
data class ImportTaskerProfile(
    val assetName: String,
    val title: String,
    val message: String,
    val confirm: String,
    val cancel: String,
) : ScreenEffect

/** The Tasker integration center: environment checks, profile import/verify and a voice test. */
class AssistantAutomationSetupViewModel(private val platform: AssistantAutomationPlatform) : ViewModel() {
    private val _state = MutableStateFlow(ExternalAssistantSetupUiState())
    val state: StateFlow<ExternalAssistantSetupUiState> = _state.asStateFlow()
    private val effects = ScreenEffects()
    val effectFlow get() = effects.flow

    /** A toast from a string resource (read right away unless reading it suspends). */
    private fun toast(text: StringResource, vararg args: Any, long: Boolean = false) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { effects.toast(getString(text, *args), long) }
    }

    fun importProfile() {
        val snapshot = platform.inspect()
        val assetName = when (snapshot.targetId) {
            "gemini" -> "tasker/CyanBridge_Gemini.xml"
            "chatgpt" -> "tasker/CyanBridge_ChatGPT.xml"
            else -> {
                toast(Res.string.i18n_automation_set_default_assistant_first, long = true)
                return
            }
        }
        if (!snapshot.assistantTaskerInstalled) {
            toast(Res.string.i18n_automation_install_tasker_first, long = true)
            return
        }
        viewModelScope.launch {
            // A working profile is left alone: it is only imported when it does not answer.
            platform.beginProfileCheck(snapshot.targetLabel, olderProfiles = false)
            delay(PROFILE_ANSWER_MS)
            val now = platform.inspect()
            if (now.profileVerifiedAtMs > snapshot.profileVerifiedAtMs && now.profileCurrent) {
                _state.value = setupState(now)
                effects.toast(getString(Res.string.assistant_setup_profile_current, now.profileName), long = true)
                return@launch
            }
            effects.send(
                ImportTaskerProfile(
                    assetName = assetName,
                    title = getString(Res.string.assistant_setup_import_title),
                    message = getString(Res.string.assistant_setup_import_body, now.profileName),
                    confirm = getString(Res.string.assistant_setup_import_confirm),
                    cancel = getString(Res.string.assistant_setup_import_cancel),
                ),
            )
        }
    }

    fun verifyProfile() {
        val snapshot = platform.inspect()
        if (snapshot.targetId == null) {
            toast(Res.string.i18n_automation_set_default_assistant_first, long = true)
            return
        }
        if (!snapshot.assistantTaskerInstalled) {
            toast(Res.string.i18n_automation_tasker_not_installed, long = true)
            return
        }
        platform.beginProfileCheck(snapshot.targetLabel, olderProfiles = false)
        toast(Res.string.i18n_automation_waiting_handshake)
        viewModelScope.launch {
            delay(PROFILE_ANSWER_MS)
            var now = platform.inspect()
            if (now.profileVerifiedAtMs <= snapshot.profileVerifiedAtMs) {
                platform.beginProfileCheck(snapshot.targetLabel, olderProfiles = true)
                delay(PROFILE_ANSWER_MS)
                now = platform.inspect()
            }
            _state.value = setupState(now)
            effects.toast(
                // An answer from before this check proves nothing: the profile may be switched off or deleted.
                if (now.profileCompatible && now.profileVerifiedAtMs > snapshot.profileVerifiedAtMs) {
                    getString(Res.string.i18n_automation_profile_verified, snapshot.targetLabel)
                } else {
                    getString(Res.string.i18n_automation_no_profile_response)
                },
                long = true,
            )
        }
    }

    fun testVoice() {
        val snapshot = platform.inspect()
        snapshot.voiceBlockingReason?.let {
            effects.toast(it, long = true)
            return
        }
        viewModelScope.launch {
            platform.testVoice()
            _state.value = setupState(platform.inspect())
        }
    }

    fun refresh() {
        val snapshot = platform.inspect()
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { _state.value = setupState(snapshot) }
    }

    companion object {
        private const val PROFILE_ANSWER_MS = 1_500L

        suspend fun setupState(s: AssistantAutomationSnapshot): ExternalAssistantSetupUiState {
            val hasTarget = s.targetId != null
            val selectedIntegration = s.integrations.firstOrNull { it.id == (s.targetId ?: "none") }
            val checks = listOf(
                AssistantSetupCheck(
                    title = getString(Res.string.i18n_automation_check_tasker_installed),
                    passed = s.taskerInstalled,
                    detail = s.taskerVersion?.let { getString(Res.string.i18n_automation_version, it) } ?: s.taskerPackage,
                ),
                AssistantSetupCheck(
                    title = getString(Res.string.i18n_automation_check_tasker_accessibility),
                    passed = s.taskerAccessibilityEnabled,
                    detail = if (s.taskerAccessibilityEnabled) {
                        getString(Res.string.i18n_automation_tasker_accessibility_enabled)
                    } else {
                        getString(Res.string.i18n_automation_tasker_accessibility_enable)
                    },
                ),
                AssistantSetupCheck(
                    title = getString(Res.string.i18n_automation_check_autoinput_installed),
                    passed = s.autoInputInstalled,
                    detail = s.autoInputVersion?.let { getString(Res.string.i18n_automation_version, it) }
                        ?: getString(Res.string.i18n_automation_install_autoinput),
                ),
                AssistantSetupCheck(
                    title = getString(Res.string.i18n_automation_check_autoinput_accessibility),
                    passed = s.autoInputAccessibilityEnabled,
                    detail = getString(Res.string.i18n_automation_autoinput_accessibility_detail),
                ),
                AssistantSetupCheck(
                    title = getString(Res.string.i18n_automation_check_default_assistant),
                    passed = hasTarget,
                    detail = if (hasTarget) {
                        "${s.targetLabel} (${s.defaultAssistantPackage})"
                    } else {
                        getString(
                            Res.string.i18n_automation_default_assistant_choose,
                            s.defaultAssistantPackage ?: getString(Res.string.i18n_automation_not_detected),
                        )
                    },
                ),
                AssistantSetupCheck(
                    title = getString(Res.string.i18n_automation_check_assistant_app_installed),
                    passed = s.targetPackage != null,
                    detail = s.targetPackage ?: getString(Res.string.i18n_automation_no_supported_package),
                ),
                AssistantSetupCheck(
                    title = getString(Res.string.i18n_automation_check_assistant_profile),
                    passed = s.profileCompatible,
                    detail = selectedIntegration?.detail ?: getString(Res.string.i18n_automation_choose_assistant_to_verify),
                ),
                AssistantSetupCheck(
                    title = getString(Res.string.i18n_automation_check_phone_unlocked),
                    passed = !s.phoneLocked,
                    detail = getString(Res.string.i18n_automation_phone_locked_detail),
                ),
                AssistantSetupCheck(
                    title = getString(Res.string.i18n_automation_check_image_shares),
                    passed = s.imageShareAvailable && s.sharedPhotoReachesAssistant,
                    detail = when {
                        s.targetPackage == null -> getString(Res.string.i18n_automation_no_assistant_selected)
                        s.imageShareAvailable && !s.sharedPhotoReachesAssistant ->
                            getString(Res.string.assistant_setup_share_lens, s.targetLabel)
                        else -> s.targetPackage
                    },
                ),
            ) + if (hasTarget) assistantChecks(s) else emptyList()
            val firstFailure = checks.firstOrNull { !it.passed }
            val migrationNotice = selectedIntegration?.takeIf {
                it.health == IntegrationHealth.OUTDATED ||
                    it.health == IntegrationHealth.WRONG_PROFILE ||
                    it.health == IntegrationHealth.NEEDS_SETUP
            }?.let {
                getString(Res.string.assistant_setup_profile_notice, s.profileName)
            }
            return ExternalAssistantSetupUiState(
                targetLabel = if (hasTarget) {
                    getString(Res.string.i18n_automation_target_selected, s.targetLabel)
                } else {
                    getString(Res.string.i18n_settings_tasker_integrations)
                },
                ready = firstFailure == null,
                nextStep = s.nextAction
                    ?: firstFailure?.let { "${it.title}: ${it.detail}" }
                    ?: getString(Res.string.i18n_automation_ready),
                checks = checks,
                integrations = s.integrations,
                canImportProfile = hasTarget && s.assistantTaskerInstalled,
                canVerifyProfile = hasTarget && s.assistantTaskerInstalled,
                canTestVoice = s.voiceBlockingReason == null,
                profileActionLabel = if (selectedIntegration?.health == IntegrationHealth.READY) {
                    getString(Res.string.i18n_automation_reimport_profile, s.targetLabel)
                } else {
                    getString(Res.string.i18n_automation_import_profile, s.targetLabel)
                },
                migrationNotice = migrationNotice,
                lastImageState = s.lastImageState,
            )
        }

        /** What only a real start or question can show: the settings above can all pass while nothing opens. */
        private suspend fun assistantChecks(s: AssistantAutomationSnapshot) = listOf(
            AssistantSetupCheck(
                title = getString(Res.string.assistant_setup_overlay),
                passed = s.canOpenFromBackground,
                detail = getString(Res.string.assistant_setup_overlay_detail, s.targetLabel),
            ),
            AssistantSetupCheck(
                title = getString(Res.string.assistant_setup_voice, s.targetLabel),
                passed = s.voiceOpened == true,
                detail = when {
                    s.voiceOpened == null -> getString(Res.string.assistant_setup_voice_untested)
                    s.voiceOpened -> getString(Res.string.assistant_setup_voice_ok)
                    s.targetId == "gemini" -> getString(Res.string.assistant_setup_voice_refused)
                    else -> getString(Res.string.assistant_setup_voice_failed, s.targetLabel)
                },
            ),
            AssistantSetupCheck(
                title = getString(Res.string.assistant_setup_photo, s.targetLabel),
                passed = s.photoQuestionSent == true,
                detail = when (s.photoQuestionSent) {
                    true -> getString(Res.string.assistant_setup_photo_ok)
                    false -> getString(Res.string.assistant_setup_photo_failed, s.targetLabel)
                    null -> getString(Res.string.assistant_setup_photo_untested, s.targetLabel)
                },
            ),
        )
    }
}
