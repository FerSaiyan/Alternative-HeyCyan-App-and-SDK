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
)

/** Inspection and the Tasker broadcasts behind the setup screen. */
interface AssistantAutomationPlatform {
    fun inspect(): AssistantAutomationSnapshot

    /** Asks the assistant's Tasker profile to report its version. */
    fun beginProfileCheck(targetLabel: String)
    fun sendVoiceTest(targetLabel: String)
}

/** Hands the bundled Tasker profile [assetName] to Tasker. */
data class ImportTaskerProfile(val assetName: String) : ScreenEffect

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
        effects.send(ImportTaskerProfile(assetName))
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
        platform.beginProfileCheck(snapshot.targetLabel)
        toast(Res.string.i18n_automation_waiting_handshake)
        viewModelScope.launch {
            delay(1_500L)
            _state.value = setupState(platform.inspect())
            effects.toast(
                if (platform.inspect().profileCompatible) {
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
        platform.sendVoiceTest(snapshot.targetLabel)
    }

    fun refresh() {
        val snapshot = platform.inspect()
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { _state.value = setupState(snapshot) }
    }

    companion object {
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
                    passed = s.imageShareAvailable,
                    detail = s.targetPackage ?: getString(Res.string.i18n_automation_no_assistant_selected),
                ),
            )
            val firstFailure = checks.firstOrNull { !it.passed }
            val migrationNotice = selectedIntegration?.takeIf {
                it.health == IntegrationHealth.OUTDATED ||
                    it.health == IntegrationHealth.WRONG_PROFILE ||
                    it.health == IntegrationHealth.NEEDS_SETUP
            }?.let {
                getString(Res.string.i18n_automation_migration_notice, s.targetLabel)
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
    }
}
