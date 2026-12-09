package com.fersaiyan.cyanbridge.shared.billing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.format.formatLocalDate
import com.fersaiyan.cyanbridge.shared.format.formatLocalDateTime
import com.fersaiyan.cyanbridge.shared.viewmodel.CloseScreen
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenEffect
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenEffects
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString

/**
 * The Pro plan's on-device settings: feature toggles and the two AI choices. [requestsModel] is the
 * Non-live model (chat, glasses questions, transcription, tasks, summaries); [liveEconomy] is the
 * Live mode (Economy or Private), used only by continuous Gemini Live sessions.
 */
interface ProSettingsStore {
    fun loadToggles(): ProSettingsToggles
    fun saveToggles(toggles: ProSettingsToggles)
    var requestsModel: String
    var systemPrompt: String
    fun resetSystemPrompt()
    /** Send the user's memory with cloud model requests (off by default). */
    var memoryForCloud: Boolean
    var liveEconomy: Boolean
    fun defaultLiveModes(): List<ProLiveMode>
}

data class ProSettingsToggles(
    val cloudSync: Boolean,
    val prioritySupport: Boolean,
    val pluginRewards: Boolean,
    val earlyAccessDevices: Boolean,
    val backupFrequencyIndex: Int,
    val supportChannelIndex: Int,
)

data class ProSubscriptionSettingsScreenState(
    val ui: ProSubscriptionSettingsUiState = ProSubscriptionSettingsUiState(),
    val liveEconomy: Boolean = false,
    val liveModes: List<ProLiveMode> = emptyList(),
)

/** Opens the checkout to switch to [plan]. */
data class ChangeProPlan(val plan: String) : ScreenEffect

/** Starts Gemini Live through the permission check; [useRelay] for plans without direct access. */
data class StartGeminiLive(val useRelay: Boolean) : ScreenEffect

/** Pro plan, account, quota and model settings for an active subscriber. */
class ProSubscriptionSettingsViewModel(
    private val platform: ProAccountPlatform,
    private val settings: ProSettingsStore,
    private val io: CoroutineDispatcher,
) : ViewModel() {
    private val _state = MutableStateFlow(ProSubscriptionSettingsScreenState())
    val state: StateFlow<ProSubscriptionSettingsScreenState> = _state.asStateFlow()
    private val effects = ScreenEffects()
    val effectFlow get() = effects.flow

    private var draft = ProSubscriptionSettingsDraft()
    private var models = ProSubscriptionModelLabels()
    private var systemPrompt = ""
    private var memoryForCloud = false
    private var modelPickerNote = ""
    private var started = false

    /** Server answers are applied only while the screen is visible, as before. */
    var visible = false

    /** Copies the working draft to the screen. */
    private fun publish() {
        val current = _state.value
        _state.value = current.copy(
            ui = draft.toUiState(models, systemPrompt, current.liveModes, current.liveEconomy, modelPickerNote)
                .copy(memoryForCloud = memoryForCloud),
        )
    }

    /** Loads the screen once; false (with a message) when there is no active plan. */
    fun start(): Boolean {
        if (started) return true
        if (!platform.entitlement.isActiveLocally()) {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                effects.toast(getString(Res.string.i18n_pro_no_active_plan))
                effects.send(CloseScreen)
            }
            return false
        }
        started = true
        load()
        return true
    }

    private fun load() {
        draft = ProSubscriptionSettingsDraft()
        models = ProSubscriptionModelLabels()
        modelPickerNote = ""
        val liveModes = settings.defaultLiveModes()
        _state.value = ProSubscriptionSettingsScreenState(
            liveEconomy = settings.liveEconomy,
            liveModes = liveModes,
        )
        val toggles = settings.loadToggles()
        draft.cloudSync = toggles.cloudSync
        draft.prioritySupport = toggles.prioritySupport
        draft.pluginRewards = toggles.pluginRewards
        draft.earlyAccessDevices = toggles.earlyAccessDevices
        draft.backupFrequencyIndex = toggles.backupFrequencyIndex.coerceIn(0, FREQUENCY_COUNT - 1)
        draft.supportChannelIndex = toggles.supportChannelIndex.coerceIn(0, SUPPORT_COUNT - 1)

        val savedRequestsModel = settings.requestsModel
        systemPrompt = settings.systemPrompt
        memoryForCloud = settings.memoryForCloud

        models.includeSaved(listOf(savedRequestsModel).filterNot(ProLiveModelChoice::isLiveModel))
        draft.requestsModelIndex = models.positionOf(savedRequestsModel)

        draft.accountEmail = "Email: ${platform.accountEmail().ifBlank { "-" }}"
        draft.accountToken = "API token: ${ProSubscriptionSettingsFormat.maskToken(platform.apiToken())}"
        draft.accountSubscription = "Subscription: loading..."

        refreshPlanDetails()
        refreshAccount()
        refreshQuota()
        refreshModels()
        publish()
    }

    /** Applies a server answer while the screen is visible, then publishes. */
    private fun onVisible(block: () -> Unit) {
        if (!visible) return
        block()
        publish()
    }

    // ── Actions (each publishes where the screen always did) ──

    fun refreshPlan() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            effects.toast(getString(Res.string.i18n_pro_checking_subscription_status))
        }
        viewModelScope.launch {
            val result = withContext(io) { platform.verifyNow(strict = null) }
            onVisible {
                refreshPlanDetails()
                effects.toast(result.message)
            }
        }
        publish()
    }

    fun refreshAccountNow() {
        refreshAccount()
        publish()
    }

    fun refreshQuotaNow() {
        refreshQuota()
        publish()
    }

    fun refreshModelsNow() {
        refreshModels()
        publish()
    }

    fun joinBetaCloud() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            draft.betaStatus = getString(Res.string.i18n_pro_beta_signup_sending)
            publish()
            val result = withContext(io) { platform.registerBetaCloudInterest() }
            val countSuffix = result.getOrNull()?.interestedCount
                ?.let { " " + getString(Res.string.i18n_pro_beta_interested_users, it) } ?: ""
            val recorded = getString(Res.string.i18n_pro_beta_interest_recorded)
            val failedStatus = result.exceptionOrNull()?.let {
                getString(Res.string.i18n_pro_beta_signup_failed, it.message ?: getString(Res.string.i18n_pro_unknown_error))
            }
            val submitFailed = getString(Res.string.i18n_pro_beta_submit_failed)
            onVisible {
                result.onSuccess { signup ->
                    draft.betaStatus = signup.message + countSuffix
                    effects.toast(recorded)
                }.onFailure {
                    draft.betaStatus = failedStatus.orEmpty()
                    effects.toast(platform.relayUnavailableHint(it) ?: submitFailed, long = true)
                }
            }
        }
    }

    fun startGeminiLive() {
        effects.send(StartGeminiLive(useRelay = !platform.entitlement.hasPaidPlan()))
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            effects.toast(getString(Res.string.i18n_pro_checking_live_permissions))
        }
    }

    fun setCloudSync(enabled: Boolean) = editToggles { draft.cloudSync = enabled }
    fun setPrioritySupport(enabled: Boolean) = editToggles { draft.prioritySupport = enabled }
    fun setPluginRewards(enabled: Boolean) = editToggles { draft.pluginRewards = enabled }
    fun setEarlyAccessDevices(enabled: Boolean) = editToggles { draft.earlyAccessDevices = enabled }
    fun setBackupFrequency(index: Int) = editToggles { draft.backupFrequencyIndex = index.coerceIn(0, FREQUENCY_COUNT - 1) }
    fun setSupportChannel(index: Int) = editToggles { draft.supportChannelIndex = index.coerceIn(0, SUPPORT_COUNT - 1) }

    private inline fun editToggles(change: () -> Unit) {
        change()
        saveSettings()
        publish()
    }

    fun selectRequestsModel(label: String) {
        selectModel(models, label) { draft.requestsModelIndex = it }
        saveSettings()
        refreshQuota()
    }

    /** Picks the Live mode whose label is [label] (no-op when it is not listed). */
    fun selectLiveMode(label: String) {
        val mode = _state.value.liveModes.firstOrNull { it.displayLabel == label } ?: return
        val economy = mode.id == ProLiveModelChoice.ECONOMY
        settings.liveEconomy = economy
        _state.value = _state.value.copy(liveEconomy = economy)
        publish()
    }

    fun setSystemPrompt(prompt: String) {
        systemPrompt = prompt
        settings.systemPrompt = prompt
        publish()
    }

    fun setMemoryForCloud(enabled: Boolean) {
        memoryForCloud = enabled
        settings.memoryForCloud = enabled
        publish()
    }

    fun resetSystemPrompt() {
        settings.resetSystemPrompt()
        systemPrompt = settings.systemPrompt
        publish()
    }

    fun changePlan(plan: String) {
        if (platform.entitlement.provider == "play_billing") {
            effects.send(OpenStoreSubscriptions)
        } else {
            effects.send(ChangeProPlan(plan))
            effects.send(CloseScreen)
        }
    }

    fun cancelSubscription() {
        if (platform.entitlement.provider == "play_billing") {
            effects.send(OpenStoreSubscriptions)
            return
        }
        viewModelScope.launch {
            val result = withContext(io) { platform.cancelSubscription() }
            val cancelFailed = result.exceptionOrNull()?.let {
                getString(Res.string.i18n_pro_unable_cancel_subscription, it.message.toString())
            }
            onVisible {
                result.onSuccess { cancel ->
                    platform.entitlement.applyCancellation(cancel)
                    effects.toast(cancel.message, long = true)
                    if (!cancel.active) effects.send(CloseScreen) else load()
                }.onFailure {
                    effects.toast(cancelFailed.orEmpty(), long = true)
                }
            }
        }
    }

    // ── Loading ──

    /** Selects the model with exactly [label] (no-op when it is not listed), then publishes. */
    private inline fun selectModel(catalog: ProSubscriptionModelLabels, label: String, select: (Int) -> Unit) {
        val index = catalog.labels.indexOfFirst { it == label }
        if (index >= 0) select(index)
        publish()
    }

    private fun saveSettings() {
        settings.saveToggles(
            ProSettingsToggles(
                cloudSync = draft.cloudSync,
                prioritySupport = draft.prioritySupport,
                pluginRewards = draft.pluginRewards,
                earlyAccessDevices = draft.earlyAccessDevices,
                backupFrequencyIndex = draft.backupFrequencyIndex,
                supportChannelIndex = draft.supportChannelIndex,
            ),
        )
        settings.requestsModel = models.modelAt(draft.requestsModelIndex)
        settings.systemPrompt = systemPrompt
    }

    private fun refreshPlanDetails() {
        val local = platform.localStatus()
        val lastVerifiedAt = platform.entitlement.lastVerifiedAt
        draft.planStatus = if (local.active) "Status: Active" else "Status: Inactive"
        draft.plan = "Plan: ${local.plan.ifBlank { "none" }}"
        draft.expires = "Expires: ${if (local.expiresAtMs > 0L) formatLocalDate(local.expiresAtMs) else "Unknown"}"
        draft.verified = "Last verified: ${if (lastVerifiedAt > 0L) formatLocalDateTime(lastVerifiedAt) else "Never"}"
    }

    private fun refreshQuota() {
        val model = models.modelAt(draft.requestsModelIndex)
        draft.showQuotaLoading(model)
        viewModelScope.launch {
            val result = withContext(io) { platform.fetchQuota(model) }
            val quotaError = result.exceptionOrNull()?.let {
                val reason = platform.relayUnavailableHint(it) ?: it.message ?: getString(Res.string.i18n_pro_unknown_error)
                getString(Res.string.i18n_pro_quota_unavailable, reason)
            }
            onVisible {
                result.onSuccess(draft::showQuotaInfo).onFailure {
                    draft.showQuotaError(quotaError.orEmpty())
                }
            }
        }
    }

    private fun refreshAccount() {
        draft.accountEmail = "Email: loading..."
        draft.accountToken = "API token: loading..."
        draft.accountSubscription = "Subscription: loading..."
        viewModelScope.launch {
            val result = withContext(io) { platform.fetchAccount() }
            onVisible {
                result.onSuccess { account ->
                    if (account.email.isNotBlank()) platform.setAccountEmail(account.email)
                    draft.accountEmail = "Email: ${account.email.ifBlank { "-" }}"
                    draft.accountToken = "API token: ${ProSubscriptionSettingsFormat.maskToken(account.apiToken)}"
                    draft.accountSubscription = "Subscription: ${account.subscriptionStatus} · ${account.plan}"
                }.onFailure {
                    draft.accountEmail = "Email: -"
                    draft.accountToken = "API token: -"
                    draft.accountSubscription = "Subscription: unavailable (${platform.relayUnavailableHint(it) ?: it.message ?: "unknown error"})"
                }
            }
        }
    }

    private fun refreshModels() {
        viewModelScope.launch {
            val result = withContext(io) { platform.fetchModelCatalog() }
            val loadFailed = result.exceptionOrNull()?.let {
                getString(Res.string.i18n_pro_could_not_load_models, it.message ?: getString(Res.string.i18n_pro_unknown_error))
            }
            onVisible {
                result.onSuccess { catalog ->
                    if (catalog.models.isEmpty()) {
                        effects.toast("No models returned by server")
                        return@onSuccess
                    }
                    if (catalog.liveModes.isNotEmpty()) _state.value = _state.value.copy(liveModes = catalog.liveModes)
                    modelPickerNote = catalog.modelPickerNote?.trim().orEmpty()
                    val currentRequests = models.modelAt(draft.requestsModelIndex)
                    val nonLive = nonLiveModelLabels(catalog)
                    // A saved model outside the list stays shown as the current choice, never rewritten.
                    models.replaceAll(nonLive)
                    // Labelled from the whole catalog, including models an older server's filter left out.
                    val allLabels = nonLiveModelLabels(catalog.copy(modelPickerNote = catalog.modelPickerNote ?: ""))
                    models.includeSaved(listOf(currentRequests).filterNot(ProLiveModelChoice::isLiveModel), allLabels)
                    draft.requestsModelIndex = models.positionOf(currentRequests)

                    effects.toast("Loaded ${nonLive.size} models")
                    refreshQuota()
                }.onFailure {
                    effects.toast(platform.relayUnavailableHint(it) ?: loadFailed.orEmpty(), long = true)
                }
            }
        }
    }

    companion object {
        /**
         * The Non-live picker's id → label list. A server with the picker note lists every model
         * (those that cannot hear audio end with " (slower)"); an older one offers only models that
         * hear the recording itself, or its whole list when it sends no audio flags. Live ids are
         * never offered: the Live mode is its own choice.
         */
        fun nonLiveModelLabels(catalog: ProModelCatalog): Map<String, String> {
            val labelled = linkedMapOf<String, String>()
            catalog.models.forEach { option ->
                val id = option.id.trim()
                if (id.isBlank() || ProLiveModelChoice.isLiveModel(id) || labelled.containsKey(id)) return@forEach
                labelled[id] = visionLabel(option.label.trim().ifBlank { id }, option.supportsVision)
            }
            if (catalog.modelPickerNote != null) return labelled
            val hearing = catalog.models.filter { it.supportsAudio }.map { it.id.trim() }.toSet()
            return if (hearing.isEmpty()) labelled else LinkedHashMap(labelled.filterKeys { it in hearing })
        }

        /** "Name (1x) · Vision", keeping a server " (slower)" suffix last. */
        private fun visionLabel(label: String, supportsVision: Boolean): String {
            if (!supportsVision || label.contains("vision", ignoreCase = true)) return label
            val slower = label.endsWith(SLOWER_SUFFIX, ignoreCase = true)
            val base = if (slower) label.dropLast(SLOWER_SUFFIX.length).trimEnd() else label
            return "$base · Vision" + if (slower) " $SLOWER_SUFFIX" else ""
        }

        private const val SLOWER_SUFFIX = "(slower)"

        /** Option counts of the backup-frequency and support-channel pickers on the shared screen. */
        private const val FREQUENCY_COUNT = 3
        private const val SUPPORT_COUNT = 3
    }
}
