package com.fersaiyan.cyanbridge.shared.localmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fersaiyan.cyanbridge.shared.viewmodel.CloseScreen
import com.fersaiyan.cyanbridge.shared.viewmodel.DialogButton
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenDialog
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenEffect
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenEffects
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.getString

/** The top of the local models screen: runtimes, device and the installed models. */
data class LocalModelsOverview(
    val engineStatus: String,
    val deviceSummary: String,
    val selectedModelStatus: String,
    val emptyStateMessage: String,
    val installedModels: List<InstalledModelUiItem>,
    val selectedModelId: String?,
    val selectedModelName: String?,
    /** The weak-phone line (Android), or null when this phone isn't rated too slow and nothing was chosen. */
    val weakPhone: WeakPhoneUiState? = null,
    /** The selected model's measured answer times on this phone (its speed check), or null before it ran. */
    val phoneSpeed: PhoneSpeedLine? = null,
)

/**
 * Settings > Local models' line for a phone the speed probe rates too slow (owner 2026-12-08): the predicted times and
 * the free cloud questions switch (weak_phone_choice). Texts come from the platform, already localized.
 */
data class WeakPhoneUiState(
    val title: String,
    val text: String,
    val cloudLabel: String,
    val cloudSummary: String,
    val useCloud: Boolean,
)

/** Why a change was refused; [long] messages stay on screen longer. */
data class Refusal(val message: String, val long: Boolean = false)

/** Whether a catalog model may be downloaded now, and what to tell the user first. */
sealed interface DownloadCheck {
    data class Blocked(val refusal: Refusal) : DownloadCheck
    data class Allowed(val displayName: String, val token: String?, val warnings: List<String>) : DownloadCheck
}

data class ModelInfo(val title: String, val message: String, val sourceUrl: String? = null)

/**
 * A model that comes as two files for this phone: [npuId] compiled for its NPU and [backupId], the GPU/CPU package of
 * the same model. Offered when the user downloads either and neither is installed yet.
 */
data class ProcessorChoice(
    val modelName: String,
    val npuId: String,
    val npuBytes: Long,
    val backupId: String,
    val backupBytes: Long,
)

/**
 * Storage, device checks, runtimes and settings behind the local models screen. The generation
 * draft keeps option fields as indices into the lists [describeGeneration] fills in.
 */
interface LocalModelsPlatform {
    /** Drops entries whose files vanished, then rereads the installed models and the device. */
    fun reload()
    fun overview(): LocalModelsOverview
    fun catalog(huggingFaceToken: String): List<LocalModelCatalogUiItem>
    fun selectModel(id: String)
    fun warmupResult(): String
    fun isSectionExpanded(section: LocalModelsSection): Boolean
    fun setSectionExpanded(section: LocalModelsSection, expanded: Boolean)

    /** The selected model's saved settings (defaults without a model), as an editable draft. */
    fun loadGeneration(): LocalModelGenerationUiState

    /** Fills in option lists, notes and MTP support for [draft]. */
    fun describeGeneration(draft: LocalModelGenerationUiState): LocalModelGenerationUiState

    /** Saves the download token, then [draft] for the selected model; false when there is none. */
    fun saveGeneration(draft: LocalModelGenerationUiState): Boolean
    fun loadRemote(): RemoteInferenceUiState
    fun loadStudio(): StudioBridgeUiState

    /** Saves the remote server settings, or returns why they were refused. */
    fun saveRemote(draft: RemoteInferenceUiState): Refusal?

    /** The remote server's health status. */
    suspend fun checkRemoteHealth(): String

    /** What blocks turning the Studio bridge on with [apiKey], if anything. */
    fun studioBlocker(apiKey: String): Refusal?
    fun studioPermissionsGranted(): Boolean

    /** Saves the Studio bridge choice and starts or stops it; true when an enabled bridge started. */
    fun applyStudio(enabled: Boolean, apiKey: String): Boolean

    fun downloadInProgress(): LocalModelDownloadUiState?

    /** Null for an unknown model. */
    fun checkDownload(catalogId: String, huggingFaceToken: String): DownloadCheck?
    fun startDownload(catalogId: String, token: String?)

    /**
     * What to expect on this phone before [catalogIds] download (size, one-time optimization, answer times), shown
     * before the download starts; null shows nothing. The last id is the model questions will use.
     */
    fun downloadExpectation(catalogIds: List<String>): ModelExpectation? = null

    /** The NPU/GPU choice to offer before downloading [catalogId], or null to download it as it is. */
    fun processorChoice(catalogId: String): ProcessorChoice? = null

    /** Why [catalogIds] cannot all be downloaded together (storage), if anything. */
    fun checkCombinedDownload(catalogIds: List<String>): Refusal? = null

    /** Downloads [catalogIds] one after the other; the last one ends up selected. */
    fun startDownloads(catalogIds: List<String>, token: String?) = startDownload(catalogIds.first(), token)

    /** Human-readable size, e.g. "2.41 GB". */
    fun formatSize(bytes: Long): String = "${(bytes / 1_000_000L)} MB"
    fun cancelDownload()

    /** Copies the picked file into model storage; returns the result message or throws. Blocks. */
    fun importModel(source: Any): String
    suspend fun unloadModel()
    fun removeModel(id: String)
    fun selectedModelInfo(runtimeIndex: Int): ModelInfo?
    fun catalogInfo(catalogId: String): ModelInfo?

    /** The weak-phone line's switch: true = free cloud questions (weak_phone_choice=cloud), false = the on-phone AI. */
    fun setWeakPhoneCloud(enabled: Boolean) = Unit

    /** Restores the backend the selected model had before its GPU preparation moved it to the CPU. */
    fun retryGpu() = Unit
}

/** Opens the platform's file picker for a model file. */
data object PickModelFile : ScreenEffect

/** Opens the performance test for [modelId]. */
data class OpenModelTest(val modelId: String) : ScreenEffect
data class OpenModelSource(val url: String) : ScreenEffect

/** Asks for the microphone and speech permissions the Studio bridge needs, then retries the save. */
data object RequestStudioPermissions : ScreenEffect

/** The settings were saved; the opener may refresh. */
data object ReportSettingsSaved : ScreenEffect

/** A download started: the platform may ask to show its progress notification (Android 13+ notification permission). */
data object RequestDownloadNotifications : ScreenEffect

/** Local models: installed and catalog models, downloads, generation settings and remote servers. */
class LocalModelsConfigureViewModel(
    private val platform: LocalModelsPlatform,
    private val io: CoroutineDispatcher,
) : ViewModel() {
    private val _state = MutableStateFlow(LocalModelsConfigureUiState())
    val state: StateFlow<LocalModelsConfigureUiState> = _state.asStateFlow()
    private val effects = ScreenEffects()
    val effectFlow get() = effects.flow

    private var generation = LocalModelGenerationUiState()
    private var remote = RemoteInferenceUiState()
    private var studio = StudioBridgeUiState()
    private var download = LocalModelDownloadUiState()
    private var hasUnsavedChanges = false
    private var started = false

    fun start() {
        if (started) return
        started = true
        refreshAll(loadDrafts = true)
    }

    /** Back on screen (for instance after the performance test): refresh unless edits are pending. */
    fun onResume() = refreshAll(loadDrafts = !hasUnsavedChanges)

    fun handle(action: LocalModelsAction) {
        when (action) {
            LocalModelsAction.Back -> requestClose()
            LocalModelsAction.DiscardChangesAndBack -> effects.send(CloseScreen)
            LocalModelsAction.Refresh -> refreshAll(loadDrafts = !hasUnsavedChanges)
            LocalModelsAction.ImportModel -> effects.send(PickModelFile)
            is LocalModelsAction.SelectInstalledModel -> {
                platform.selectModel(action.id)
                generation = platform.loadGeneration()
                hasUnsavedChanges = false
                publish()
            }
            LocalModelsAction.ShowSelectedModelInfo -> platform.selectedModelInfo(generation.runtimeIndex)?.let { info ->
                viewModelScope.launch {
                    effects.send(ScreenDialog(info.title, info.message, positive = DialogButton(getString(Res.string.action_close))))
                }
            }
            LocalModelsAction.UnloadSelectedModel -> viewModelScope.launch {
                platform.unloadModel()
                effects.toast(getString(Res.string.i18n_localmodels_unloaded))
                publish()
            }
            LocalModelsAction.RemoveSelectedModel -> confirmRemoveSelectedModel()
            is LocalModelsAction.DownloadCatalogModel -> requestDownload(action.id)
            is LocalModelsAction.ShowCatalogModelInfo -> platform.catalogInfo(action.id)?.let { info ->
                viewModelScope.launch {
                    effects.send(
                        ScreenDialog(
                            title = info.title,
                            message = info.message,
                            negative = DialogButton(getString(Res.string.action_close)),
                            positive = DialogButton(getString(Res.string.i18n_localmodels_open_source)) {
                                info.sourceUrl?.let { effects.send(OpenModelSource(it)) }
                            },
                        ),
                    )
                }
            }
            LocalModelsAction.CancelDownload -> {
                platform.cancelDownload()
                viewModelScope.launch {
                    download = LocalModelDownloadUiState(message = getString(Res.string.i18n_localmodels_download_cancelled))
                    publish()
                }
            }
            LocalModelsAction.RunWarmup -> launchModelTest()
            LocalModelsAction.SaveGenerationSettings -> saveGenerationSettings(showToast = true)
            is LocalModelsAction.ToggleSection -> {
                platform.setSectionExpanded(action.section, !platform.isSectionExpanded(action.section))
                publish()
            }
            is LocalModelsAction.UpdateText, is LocalModelsAction.SelectOption, is LocalModelsAction.SetToggle ->
                LocalModelDrafts(generation, remote, studio).edit(action)?.let { drafts ->
                    generation = drafts.generation
                    remote = drafts.remote
                    studio = drafts.studio
                    hasUnsavedChanges = true
                    publish()
                }
            LocalModelsAction.TestRemoteServer -> testRemoteServer()
            LocalModelsAction.SaveRemoteServer -> viewModelScope.launch { saveRemoteServer(showToast = true) }
            LocalModelsAction.ShowStudioBridgeApiKeyHelp -> viewModelScope.launch {
                effects.send(
                    ScreenDialog(
                        title = getString(Res.string.i18n_localmodels_studio_key_title),
                        message = getString(Res.string.i18n_localmodels_studio_key_help),
                        positive = DialogButton(getString(Res.string.i18n_localmodels_got_it)),
                    ),
                )
            }
            LocalModelsAction.SaveStudioBridge -> saveStudioBridge()
            is LocalModelsAction.SetWeakPhoneCloud -> {
                platform.setWeakPhoneCloud(action.enabled)
                publish()
            }
            LocalModelsAction.RetryGpu -> {
                platform.retryGpu()
                generation = platform.loadGeneration()
                hasUnsavedChanges = false
                effects.send(ReportSettingsSaved)
                publish()
            }
        }
    }

    /** The picked file from [PickModelFile]. */
    fun importModel(source: Any) {
        viewModelScope.launch {
            download = LocalModelDownloadUiState(isInFlight = true, message = getString(Res.string.i18n_localmodels_importing))
            publish()
            withContext(io) { runCatching { platform.importModel(source) } }.fold(
                onSuccess = {
                    download = LocalModelDownloadUiState(message = it)
                    refreshAll(loadDrafts = true)
                },
                onFailure = {
                    download = LocalModelDownloadUiState(message = getString(Res.string.i18n_localmodels_import_failed, it.message.toString()))
                    publish()
                },
            )
        }
    }

    fun onDownloadProgress(state: LocalModelDownloadUiState) {
        download = state
        publish()
    }

    fun onDownloadFinished(success: Boolean, error: String?) {
        download = LocalModelDownloadUiState(message = if (success) "Download complete" else "Download failed: ${error ?: "unknown error"}")
        if (success) refreshAll(loadDrafts = true) else publish()
    }

    private fun refreshAll(loadDrafts: Boolean) {
        platform.reload()
        if (loadDrafts) {
            generation = platform.loadGeneration()
            remote = platform.loadRemote()
            studio = platform.loadStudio()
            hasUnsavedChanges = false
        }
        val inProgress = platform.downloadInProgress()
        if (inProgress != null) {
            download = inProgress
        } else if (download.isInFlight) {
            download = LocalModelDownloadUiState()
        }
        publish()
    }

    private fun publish() {
        val overview = platform.overview()
        _state.value = LocalModelsConfigureUiState(
            engineStatus = overview.engineStatus,
            deviceSummary = overview.deviceSummary,
            selectedModelStatus = overview.selectedModelStatus,
            emptyStateMessage = overview.emptyStateMessage,
            installedModels = overview.installedModels,
            selectedInstalledModelId = overview.selectedModelId,
            weakPhone = overview.weakPhone,
            phoneSpeed = overview.phoneSpeed,
            catalog = platform.catalog(generation.huggingFaceToken),
            catalogExpanded = platform.isSectionExpanded(LocalModelsSection.CATALOG),
            remoteServerExpanded = platform.isSectionExpanded(LocalModelsSection.REMOTE_SERVER),
            studioBridgeExpanded = platform.isSectionExpanded(LocalModelsSection.STUDIO_BRIDGE),
            generationSettingsExpanded = platform.isSectionExpanded(LocalModelsSection.GENERATION_SETTINGS),
            download = download,
            hasUnsavedChanges = hasUnsavedChanges,
            warmupResult = platform.warmupResult(),
            generation = platform.describeGeneration(generation),
            remoteServer = remote,
            studioBridge = studio,
        )
    }

    private fun saveGenerationSettings(showToast: Boolean) {
        val saved = platform.saveGeneration(generation)
        if (!saved) {
            if (showToast) effects.toast("Saved download token. Install a model to save model settings.")
            hasUnsavedChanges = false
            publish()
            return
        }
        generation = platform.loadGeneration()
        hasUnsavedChanges = false
        effects.send(ReportSettingsSaved)
        publish()
        if (showToast) viewModelScope.launch { effects.toast(getString(Res.string.i18n_localmodels_settings_saved)) }
    }

    private fun launchModelTest() {
        val modelId = platform.overview().selectedModelId ?: run {
            viewModelScope.launch { effects.toast(getString(Res.string.i18n_localmodels_select_first)) }
            return
        }
        saveGenerationSettings(showToast = false)
        effects.send(OpenModelTest(modelId))
    }

    private fun requestDownload(catalogId: String) {
        val choice = platform.processorChoice(catalogId) ?: return downloadModels(listOf(catalogId))
        val both = choice.npuBytes + choice.backupBytes
        val options = listOf(
            "NPU + GPU backup (recommended) · ${platform.formatSize(both)}\n" +
                "Fastest. If the NPU build can't start on this phone, the GPU copy takes over." to
                listOf(choice.backupId, choice.npuId),
            "NPU only · ${platform.formatSize(choice.npuBytes)}\nFastest and smallest, but no fallback." to
                listOf(choice.npuId),
            "GPU only · ${platform.formatSize(choice.backupBytes)}\nSlower. Uses the CPU if the GPU can't start." to
                listOf(choice.backupId),
        )
        effects.send(
            ScreenDialog(
                title = "This phone can run ${choice.modelName} on its NPU",
                items = options.map { it.first },
                onItem = { index -> options.getOrNull(index)?.let { downloadModels(it.second) } },
                negative = DialogButton("Cancel"),
            ),
        )
    }

    /** Checks and downloads [catalogIds] in order (the backup first, so the NPU build ends up selected). */
    private fun downloadModels(catalogIds: List<String>) {
        val checks = catalogIds.map { platform.checkDownload(it, generation.huggingFaceToken) ?: return }
        checks.filterIsInstance<DownloadCheck.Blocked>().firstOrNull()?.let {
            effects.toast(it.refusal.message, it.refusal.long)
            return
        }
        val allowed = checks.filterIsInstance<DownloadCheck.Allowed>()
        if (catalogIds.size > 1) {
            platform.checkCombinedDownload(catalogIds)?.let {
                effects.toast(it.message, it.long)
                return
            }
        }
        val start = {
            download = LocalModelDownloadUiState(isInFlight = true, message = "Starting ${allowed.first().displayName}…")
            publish()
            platform.startDownloads(catalogIds, allowed.firstNotNullOfOrNull { it.token })
            effects.send(RequestDownloadNotifications)
        }
        val warnings = allowed.flatMap { it.warnings }.distinct()
        val startAfterWarnings: () -> Unit = {
            if (warnings.isEmpty()) {
                start()
            } else {
                viewModelScope.launch {
                    effects.send(
                        ScreenDialog(
                            title = getString(Res.string.i18n_localmodels_device_warning),
                            message = warnings.joinToString("\n"),
                            negative = DialogButton(getString(Res.string.action_cancel)),
                            positive = DialogButton(getString(Res.string.i18n_localmodels_continue)) { start() },
                        ),
                    )
                }
            }
        }
        // What to expect on this phone first (size, the one-time optimization, answer times), then the warnings.
        val expectation = platform.downloadExpectation(catalogIds) ?: return startAfterWarnings()
        viewModelScope.launch {
            val texts = ModelExpectationText.texts(expectation)
            effects.send(
                ScreenDialog(
                    title = texts.title,
                    message = texts.message,
                    negative = DialogButton(getString(Res.string.action_cancel)),
                    positive = DialogButton(texts.confirm) { startAfterWarnings() },
                ),
            )
        }
    }

    private fun confirmRemoveSelectedModel() {
        val overview = platform.overview()
        val id = overview.selectedModelId ?: return
        viewModelScope.launch {
            effects.send(
                ScreenDialog(
                    title = getString(Res.string.i18n_localmodels_remove_title),
                    message = getString(Res.string.i18n_localmodels_remove_message, overview.selectedModelName.toString()),
                    negative = DialogButton(getString(Res.string.action_cancel)),
                    positive = DialogButton(getString(Res.string.i18n_localmodels_remove)) {
                        viewModelScope.launch { runCatching { platform.unloadModel() } }
                        platform.removeModel(id)
                        refreshAll(loadDrafts = true)
                    },
                ),
            )
        }
    }

    private suspend fun saveRemoteServer(showToast: Boolean): Boolean {
        platform.saveRemote(remote)?.let { refusal ->
            effects.toast(refusal.message, refusal.long)
            return false
        }
        val url = remote.baseUrl.trim()
        val model = remote.modelName.trim()
        remote = remote.copy(
            status = if (remote.enabled) {
                getString(Res.string.i18n_localmodels_remote_active, model, url)
            } else {
                getString(Res.string.i18n_localmodels_remote_saved_disabled)
            },
        )
        studio = studio.copy(apiKey = remote.apiKey.trim())
        hasUnsavedChanges = false
        if (showToast) effects.toast(getString(Res.string.i18n_localmodels_remote_saved))
        publish()
        return true
    }

    private fun testRemoteServer() {
        viewModelScope.launch {
            if (!saveRemoteServer(showToast = false)) return@launch
            remote = remote.copy(status = getString(Res.string.i18n_localmodels_testing_connection))
            publish()
            val result = withContext(io) { runCatching { platform.checkRemoteHealth() } }
            remote = remote.copy(
                status = result.fold(
                    onSuccess = { getString(Res.string.i18n_localmodels_connection_ok, it) },
                    onFailure = { getString(Res.string.i18n_localmodels_connection_failed, it.message.toString()) },
                ),
            )
            publish()
        }
    }

    /** Also the retry after [RequestStudioPermissions]. */
    fun saveStudioBridge() {
        val enabled = studio.enabled
        val key = studio.apiKey.trim()
        if (enabled) {
            platform.studioBlocker(key)?.let { refusal ->
                effects.toast(refusal.message, refusal.long)
                return
            }
            if (!platform.studioPermissionsGranted()) {
                effects.send(RequestStudioPermissions)
                return
            }
            remote = remote.copy(apiKey = key)
        }
        val started = platform.applyStudio(enabled, key)
        viewModelScope.launch {
            studio = when {
                !enabled -> studio.copy(status = "")
                started -> studio.copy(status = getString(Res.string.i18n_localmodels_bridge_connecting))
                else -> studio.copy(status = getString(Res.string.i18n_localmodels_bridge_failed))
            }
            hasUnsavedChanges = false
            publish()
        }
    }

    private fun requestClose() {
        if (!hasUnsavedChanges) {
            effects.send(CloseScreen)
            return
        }
        effects.send(
            ScreenDialog(
                title = "Unsaved changes",
                message = "Leave without saving your Local Models changes?",
                negative = DialogButton("Keep editing"),
                positive = DialogButton("Discard") { effects.send(CloseScreen) },
            ),
        )
    }
}

/** The editable parts of the local models screen: generation settings, remote server and Studio bridge. */
data class LocalModelDrafts(
    val generation: LocalModelGenerationUiState,
    val remote: RemoteInferenceUiState,
    val studio: StudioBridgeUiState,
) {
    /** The drafts after a text, option or toggle edit; null for other actions. */
    fun edit(action: LocalModelsAction): LocalModelDrafts? = when (action) {
        is LocalModelsAction.UpdateText -> withText(action.field, action.value)
        is LocalModelsAction.SelectOption -> copy(
            generation = when (action.field) {
                LocalModelOptionField.RUNTIME -> generation.copy(runtimeIndex = action.index)
                LocalModelOptionField.COMPUTE_BACKEND -> generation.copy(computeBackendIndex = action.index)
                LocalModelOptionField.MTP_MODE -> generation.copy(mtpIndex = action.index)
                LocalModelOptionField.TEMPLATE -> generation.copy(templateIndex = action.index)
            },
        )
        is LocalModelsAction.SetToggle -> when (action.field) {
            LocalModelToggleField.EXPERIMENTAL_STRUCTURED_JSON -> copy(generation = generation.copy(experimentalStructuredJson = action.enabled))
            LocalModelToggleField.REMOTE_SERVER_ENABLED -> copy(remote = remote.copy(enabled = action.enabled))
            LocalModelToggleField.STUDIO_BRIDGE_ENABLED -> copy(studio = studio.copy(enabled = action.enabled))
        }
        else -> null
    }

    private fun withText(field: LocalModelTextField, value: String): LocalModelDrafts = when (field) {
        LocalModelTextField.CPU_THREADS -> copy(generation = generation.copy(cpuThreads = value))
        LocalModelTextField.GPU_LAYERS -> copy(generation = generation.copy(gpuLayers = value))
        LocalModelTextField.TEMPERATURE -> copy(generation = generation.copy(temperature = value))
        LocalModelTextField.TOP_P -> copy(generation = generation.copy(topP = value))
        LocalModelTextField.TOP_K -> copy(generation = generation.copy(topK = value))
        LocalModelTextField.MAX_TOKENS -> copy(generation = generation.copy(maxTokens = value))
        LocalModelTextField.REPETITION_PENALTY -> copy(generation = generation.copy(repetitionPenalty = value))
        LocalModelTextField.CONTEXT_SIZE -> copy(generation = generation.copy(contextSize = value))
        LocalModelTextField.SEED -> copy(generation = generation.copy(seed = value))
        LocalModelTextField.SYSTEM_PROMPT -> copy(generation = generation.copy(systemPrompt = value))
        LocalModelTextField.HUGGING_FACE_TOKEN -> copy(generation = generation.copy(huggingFaceToken = value))
        LocalModelTextField.REMOTE_BASE_URL -> copy(remote = remote.copy(baseUrl = value))
        LocalModelTextField.REMOTE_MODEL_NAME -> copy(remote = remote.copy(modelName = value))
        LocalModelTextField.REMOTE_API_KEY -> copy(remote = remote.copy(apiKey = value))
        LocalModelTextField.STUDIO_BRIDGE_API_KEY -> copy(studio = studio.copy(apiKey = value))
    }
}

/** Applies a draft edit to the screen state and marks it unsaved; null for other actions. */
fun LocalModelsConfigureUiState.withDraftEdit(action: LocalModelsAction): LocalModelsConfigureUiState? =
    LocalModelDrafts(generation, remoteServer, studioBridge).edit(action)?.let {
        copy(generation = it.generation, remoteServer = it.remote, studioBridge = it.studio, hasUnsavedChanges = true)
    }
