package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.shared.transcription.IosParakeet
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogAction
import com.fersaiyan.cyanbridge.shared.settings.LocalizedPromptDefaults
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.Serializable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry
import com.fersaiyan.cyanbridge.localmodels.device.LocalBackendRamDefault
import com.fersaiyan.cyanbridge.localmodels.session.LocalModelLoadAnnouncer
import com.fersaiyan.cyanbridge.shared.ai.ChatMessage
import com.fersaiyan.cyanbridge.shared.ai.RelayChatAiService
import com.fersaiyan.cyanbridge.shared.ai.RelayImageAiService
import com.fersaiyan.cyanbridge.shared.assistant.VisionReplyPolicy
import com.fersaiyan.cyanbridge.shared.localmodels.InstalledModelUiItem
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelCatalogSearchUiState
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelCatalogUiItem
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelDownloadUiState
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupProgressHub
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelGenerationUiState
import com.fersaiyan.cyanbridge.shared.localmodels.LocalCacheBackend
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelOptionField
import com.fersaiyan.cyanbridge.shared.localmodels.LocalPromptCache
import com.fersaiyan.cyanbridge.shared.localmodels.LockedPhoneAnswers
import com.fersaiyan.cyanbridge.shared.localmodels.WeakPhoneChoice
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.localmodels.PromptCacheMode
import com.fersaiyan.cyanbridge.shared.localmodels.PromptCacheRequest
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelTextField
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsAction
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsConfigureUiState
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsSection
import com.fersaiyan.cyanbridge.shared.localmodels.RemoteInferenceUiState
import com.fersaiyan.cyanbridge.shared.localmodels.withDraftEdit
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelBaseline
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelTestRunner
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelTestTarget
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelTestViewModel
import com.fersaiyan.cyanbridge.localmodels.benchmark.LocalModelBenchmarkProgress
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSNumber
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorCancelled
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionDownloadTask
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.setValue
import platform.Foundation.NSUserDomainMask
import platform.Foundation.downloadTaskWithRequest
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIDevice
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTTypeData
import platform.darwin.NSObject
import kotlin.time.TimeSource
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.getString

/**
 * On-device models for the "Local" AI provider (Android: LocalModelsConfigureDestination +
 * LocalModelStorageRepository). Kotlin keeps the files, catalog and settings; the Swift
 * [LocalModelBridge] runs them with llama.cpp (.gguf) or LiteRT-LM (.litertlm).
 */
@OptIn(ExperimentalForeignApi::class)
object IosLocalModels {
    /** Online search results by catalog id, so Download / Info can find them. */
    private val searchResults = mutableMapOf<String, LocalModelCatalogEntry>()
    private var searchJob: Job? = null
    private var downloadingId: String? = null

    private const val KEY_SELECTED = "selected_model"
    /** The catalog id of a download in flight; still set at launch means the app was killed during it. */
    private const val KEY_PENDING_DOWNLOAD = "pending_download_id"
    /** What the file check needs about that download ([PendingDownload]): search results are not kept across launches. */
    private const val KEY_PENDING_ENTRY = "pending_download_entry"
    /** NSURLErrorCancelled. */
    private const val NSURL_ERROR_CANCELLED = -999L
    /** The errorMessage ModelDownloadSession.swift sends for a download the user cancelled. */
    private const val SWIFT_CANCELLED_MESSAGE = "cancelled"
    private const val KEY_USE_GPU = "use_gpu"
    private const val KEY_SYSTEM_PROMPT = "system_prompt"
    private const val KEYCHAIN_HF_TOKEN = "hugging_face_token"
    private const val KEY_GENERATION = "generation_settings"
    /** The first iOS default asked for brief answers, which cut lists short; it migrates to the default. */
    private const val LEGACY_BRIEF_SYSTEM_PROMPT =
        "You are a helpful assistant on smart glasses. Answer briefly, in the user's language."

    /** Android's default system prompt in the app language. */
    private val defaultSystemPrompt: String get() = LocalizedPromptDefaults.systemPrompt(platformLanguageTag())
    private const val TAG = "IosLocalModels"
    private const val QUIET_PAUSE_MS = 30_000L

    private val preferences = createPlatformPreferences("cyanbridge_local_models")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val runMutex = Mutex()
    private var loadedPath: String? = null
    private var loadedOnGpu = false
    private var loadedContextSize = 0
    /** The foreground download (only without the Swift background session, [ModelDownloadRegistry]). */
    private var downloadTask: NSURLSessionDownloadTask? = null
    /** The model [downloadingId] names, for the file check and the status texts. */
    private var downloadEntry: LocalModelCatalogEntry? = null
    private var downloadJob: Job? = null
    private var downloadsAttached = false
    /** Bumped when a download ends, so a progress text still being worded never replaces the end message. */
    private var downloadGeneration = 0
    /** An interrupted download restarts on its own once per launch, so a download iOS keeps cancelling cannot loop. */
    private var autoRestarted = false
    private var pickerDelegate: ModelPickerDelegate? = null

    var isOpen by mutableStateOf(false)
        private set
    var uiState by mutableStateOf(LocalModelsConfigureUiState())
        private set

    private val bridge: LocalModelBridge? get() = LocalModelRegistry.bridge

    // ── Storage ──

    private val modelsDirectory: String by lazy {
        val base = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
            .first() as String
        val path = "$base/local-models"
        NSFileManager.defaultManager.createDirectoryAtPath(path, true, null, null)
        // Models are large and re-downloadable: keep them out of iCloud backups.
        NSURL.fileURLWithPath(path).setResourceValue(true, NSURLIsExcludedFromBackupKey, null)
        path
    }

    private fun isModelFile(name: String) =
        name.endsWith(".gguf", ignoreCase = true) || name.endsWith(".litertlm", ignoreCase = true)

    private fun installedFiles(): List<String> =
        NSFileManager.defaultManager.contentsOfDirectoryAtPath(modelsDirectory, null)
            ?.mapNotNull { it as? String }
            ?.filter(::isModelFile)
            ?.sorted()
            .orEmpty()

    private fun pathOf(name: String) = "$modelsDirectory/$name"

    private fun sizeOf(name: String): Long =
        (NSFileManager.defaultManager.attributesOfItemAtPath(pathOf(name), null)?.get(NSFileSize) as? NSNumber)
            ?.longLongValue ?: 0L

    private val selectedName: String?
        get() = preferences.getString(KEY_SELECTED, "").takeIf { it.isNotBlank() && it in installedFiles() }

    /**
     * The processor models run on: the user's pick (Settings ▸ Local ▸ Advanced, stored only when chosen), else the
     * shared RAM rule ([LocalBackendRamDefault], Android LocalBackendDefaults): the CPU below the 8 GB tier, the GPU from
     * it. A CPU model also answers with the iPhone locked, where iOS refuses GPU (Metal) work.
     */
    private val useGpu: Boolean
        get() = prefersGpu && !(cpuWhileInBackground && IosBackgroundExecution.isInBackground)

    private val prefersGpu: Boolean
        get() = (benchUseGpu ?: preferences.getBoolean(KEY_USE_GPU, gpuByDefault)) && bridge?.gpuAvailable() == true

    /** A GPU model small enough to answer on the CPU while iOS refuses the GPU ([LockedPhoneAnswers]); the GPU again in front. */
    private var cpuWhileInBackground = false

    /** No backend picked: the GPU from the 8 GB tier ([IosDeviceCapability.ramGb], the simulator counts as 8 GB). */
    internal val gpuByDefault: Boolean get() = LocalBackendRamDefault.gpuByDefault(IosDeviceCapability.ramGb)

    /** The loaded (or, before a load, the chosen) model runs on the GPU. */
    internal val runsOnGpu: Boolean get() = if (loadedPath != null) bridge?.loadedModelOnGpu() ?: loadedOnGpu else useGpu

    /** `-pipelineBench -forceGpu` / `-forceCpu` ([IosPromptCacheBench]) override the saved backend; null: the setting. */
    internal var benchUseGpu: Boolean? = null

    /** A stock prompt (any language, or the old brief one) follows the app language; edits are kept. */
    internal val systemPrompt: String
        get() = preferences.getString(KEY_SYSTEM_PROMPT, "")
            .takeUnless { LocalizedPromptDefaults.isDefaultSystemPrompt(it) || it.trim() == LEGACY_BRIEF_SYSTEM_PROMPT }
            ?: defaultSystemPrompt

    private val generationSettings: LocalGenerationSettings
        get() = runCatching {
            Json.decodeFromString<StoredGenerationSettings>(preferences.getString(KEY_GENERATION, "{}")).toSettings()
        }.getOrDefault(LocalGenerationSettings())

    private val huggingFaceToken: String
        get() = IosSecurityRegistry.bridge?.keychainGet(KEYCHAIN_HF_TOKEN)?.toKotlinBytes()?.decodeToString().orEmpty()

    private fun saveHuggingFaceToken(value: String) {
        val bridge = IosSecurityRegistry.bridge ?: return
        if (value.isBlank()) bridge.keychainDelete(KEYCHAIN_HF_TOKEN)
        else bridge.keychainSet(KEYCHAIN_HF_TOKEN, value.trim().encodeToByteArray().toNSData())
    }

    private fun findEntry(id: String): LocalModelCatalogEntry? =
        IosModelCatalog.curated.firstOrNull { it.id == id } ?: searchResults[id]

    /** True when chats should run on the selected on-device model. */
    val isActive: Boolean get() = bridge != null && selectedName != null

    /** Installed models as (file name, label), for the chat's "Change local model" (Android: listInstalled). */
    internal fun installedModelChoices(): List<Pair<String, String>> = installedFiles().map { name ->
        name to (IosModelCatalog.curated.firstOrNull { it.expectedFilename == name }?.displayName ?: name)
    }

    /** File name of the selected installed model, or null. */
    internal val selectedModelFile: String? get() = selectedName

    // ── Readiness (Android LocalModelReadinessMonitor, IosLocalModelReadiness) ──

    /** The catalog id of the download in flight, or null. */
    internal val downloadingModelId: String? get() = downloadingId

    /**
     * A download was in flight when the app was killed and nothing runs now. With the background session iOS usually
     * keeps the download going (then [attachBackgroundDownloads] reports it as running); it drops it when the user
     * closes the app from the app switcher, and the foreground fallback always drops it.
     */
    internal val hasInterruptedDownload: Boolean
        get() {
            attachBackgroundDownloads()
            return downloadingId == null && preferences.getString(KEY_PENDING_DOWNLOAD, "").isNotBlank()
        }

    /**
     * The selected model answers photo questions. Android 2.6.0 (AssistantTestReadiness) wants a Gemma LiteRT model;
     * iOS runs photos only through LiteRT-LM (no llama.cpp projector), and also counts the catalog's vision models.
     */
    internal val selectedSeesPhotos: Boolean
        get() {
            val name = selectedName ?: return false
            if (!name.endsWith(".litertlm", ignoreCase = true)) return false
            val entry = IosModelCatalog.curated.firstOrNull { it.expectedFilename == name }
            val hint = "$name ${entry?.id.orEmpty()} ${entry?.displayName.orEmpty()}".lowercase()
            return "gemma" in hint || entry?.tags?.any { it == "vision" || it == "multimodal" } == true
        }

    /**
     * The app came to the front (Android onAppOpened): a download the app was killed during starts again, as
     * Android restarts the onboarding model's download. Nothing happens with a model selected or a download running.
     */
    fun resumeInterruptedDownload() {
        if (!hasInterruptedDownload) return
        val id = preferences.getString(KEY_PENDING_DOWNLOAD, "")
        // The whole file arrived but the app was closed during its check: check it now instead of downloading again.
        val pending = findEntry(id) ?: storedPendingEntry(id)
        if (pending != null && NSFileManager.defaultManager.fileExistsAtPath("${pathOf(pending.expectedFilename)}.part")) {
            PlatformLogger.i(TAG, "Checking the finished download of ${pending.id} the app was closed during")
            downloadingId = pending.id
            downloadEntry = pending
            finishDownload(pending, status = 200, transferFailure = null)
            return
        }
        if (IosRemoteModelSettings.isActive) return
        preferences.putString(KEY_PENDING_DOWNLOAD, "")
        preferences.putString(KEY_PENDING_ENTRY, "")
        if (selectedName != null) return
        val entry = findEntry(id) ?: return PlatformLogger.i(TAG, "Interrupted download of $id: not in the catalog any more")
        PlatformLogger.i(TAG, "Restarting the interrupted download of ${entry.id}")
        startDownload(entry, huggingFaceToken)
    }

    // ── Background downloads (Swift ModelDownloadSession) ──

    /**
     * Listens to the background download session. Called by the Swift host at launch (also when iOS relaunches the
     * app in the background because a download ended) and before the interrupted-download checks; runs once.
     */
    fun attachBackgroundDownloads() {
        // The glasses dashboard's model strip retries a failed download through the same gate as the Download button.
        ModelSetupProgressHub.retryHandler = { id -> download(id) }
        if (downloadsAttached) return
        val bridge = ModelDownloadRegistry.bridge ?: return
        downloadsAttached = true
        bridge.attach(downloadListener)
    }

    private val downloadListener = object : ModelDownloadListener {
        override fun onProgress(modelId: String, received: Long, expected: Long) {
            // Spark Meetings' transcription model shares the background session.
            if (IosParakeet.handles(modelId)) return IosParakeet.downloadListener.onProgress(modelId, received, expected)
            if (downloadingId != modelId && !reattach(modelId)) return
            val name = downloadEntry?.displayName ?: modelId
            val percent = if (expected > 0) (received * 100 / expected).toInt().coerceIn(0, 100) else null
            IosLocalModelReadiness.progress(modelId, percent, received, expected)
            IosStatusPresence.downloadProgress(name, percent)
            showProgress(name, received, expected, percent)
        }

        override fun onFinished(modelId: String, httpStatus: Int, errorMessage: String, saved: Boolean, interrupted: Boolean) {
            if (IosParakeet.handles(modelId)) {
                return IosParakeet.downloadListener.onFinished(modelId, httpStatus, errorMessage, saved, interrupted)
            }
            val entry = downloadEntry?.takeIf { it.id == modelId } ?: findEntry(modelId) ?: storedPendingEntry(modelId)
            if (entry == null) {
                PlatformLogger.w(TAG, "Background download of $modelId ended (HTTP $httpStatus, saved=$saved) but the model is unknown")
                if (downloadingId == modelId) {
                    downloadingId = null
                    downloadEntry = null
                }
                return
            }
            if (interrupted) {
                onInterrupted(entry)
                return
            }
            if (downloadingId == null) {
                downloadingId = entry.id
                downloadEntry = entry
            }
            val failure = when {
                errorMessage == SWIFT_CANCELLED_MESSAGE -> TransferFailure.Cancelled
                errorMessage.isNotEmpty() -> TransferFailure.Stopped(errorMessage)
                httpStatus !in 200..299 -> TransferFailure.Http(httpStatus)
                !saved -> TransferFailure.NotSaved
                else -> null
            }
            finishDownload(entry, httpStatus, failure)
        }
    }

    /** Why a transfer ended without the whole file; [finishDownload] words it (in the app language) on the main thread. */
    private sealed interface TransferFailure {
        data object Cancelled : TransferFailure
        data class Stopped(val reason: String) : TransferFailure
        data class Http(val status: Int) : TransferFailure
        data object NotSaved : TransferFailure
    }

    private suspend fun TransferFailure.text(): String = when (this) {
        TransferFailure.Cancelled -> getString(Res.string.i18n_localmodels_download_cancelled)
        is TransferFailure.Stopped -> getString(Res.string.i18n_ios_models_download_stopped, reason)
        is TransferFailure.Http ->
            if (status == 401 || status == 403) getString(Res.string.i18n_ios_models_download_refused, status)
            else getString(Res.string.i18n_ios_models_download_failed, status)
        TransferFailure.NotSaved -> getString(Res.string.i18n_ios_models_save_failed)
    }

    /** Shows the download progress line; called on the main thread. */
    private fun showProgress(name: String, received: Long, expected: Long, percent: Int?) {
        val generation = downloadGeneration
        scope.launch {
            val message = if (expected > 0) {
                getString(Res.string.i18n_ios_models_progress_of, name, formatSize(received), formatSize(expected))
            } else {
                getString(Res.string.i18n_ios_models_progress, name, formatSize(received))
            }
            if (generation != downloadGeneration) return@launch
            uiState = uiState.copy(download = LocalModelDownloadUiState(isInFlight = true, message = message, progressPercent = percent))
        }
    }

    /** A download from an earlier launch is still running: show it again. */
    private fun reattach(modelId: String): Boolean {
        if (downloadingId != null) return false
        val entry = findEntry(modelId) ?: storedPendingEntry(modelId)
        downloadingId = modelId
        downloadEntry = entry
        preferences.putString(KEY_PENDING_DOWNLOAD, modelId)
        IosLocalModelReadiness.downloadStarted(modelId)
        IosStatusPresence.downloadStarted(entry?.displayName ?: modelId)
        PlatformLogger.i(TAG, "Background download of $modelId is still running")
        refreshUi()
        return true
    }

    /** iOS stopped the download (the app was closed from the app switcher): it starts again when the app is open. */
    private fun onInterrupted(entry: LocalModelCatalogEntry) {
        PlatformLogger.i(TAG, "Background download of ${entry.id} was interrupted by iOS")
        downloadGeneration++
        if (downloadingId == entry.id) {
            downloadingId = null
            downloadEntry = null
        }
        // KEY_PENDING_DOWNLOAD stays: hasInterruptedDownload is true, and resumeInterruptedDownload restarts it.
        preferences.putString(KEY_PENDING_DOWNLOAD, entry.id)
        IosLocalModelReadiness.downloadInterrupted(entry.id)
        IosStatusPresence.downloadStopped()
        val generation = downloadGeneration
        scope.launch {
            val stopped = getString(Res.string.i18n_ios_models_download_interrupted, entry.displayName)
            if (generation == downloadGeneration) uiState = uiState.copy(download = LocalModelDownloadUiState(message = stopped))
        }
        refreshUi()
        if (!autoRestarted && !IosBackgroundExecution.isInBackground) {
            autoRestarted = true
            resumeInterruptedDownload()
        }
    }

    private fun storedPendingEntry(id: String): LocalModelCatalogEntry? =
        runCatching { Json.decodeFromString<PendingDownload>(preferences.getString(KEY_PENDING_ENTRY, "")) }
            .getOrNull()
            ?.takeIf { it.id == id }
            ?.toEntry()

    // ── Inference ──

    /** Describes a glasses photo with the selected model (LiteRT-LM vision models such as Gemma 4). */
    suspend fun describeImage(image: ByteArray, prompt: String, onToken: (String) -> Unit = {}): String {
        if (backgroundGpuBlocked("photo question")) return relayFallback(listOf(ChatMessage("user", prompt)), image, onToken)
        val path = "${NSTemporaryDirectory()}cyanbridge-image-question.jpg"
        check(IosMediaPlatform.writeFile(path, image)) { "Could not prepare the photo" }
        return try {
            chat(listOf(ChatMessage("user", prompt)), imagePath = path, onToken = onToken, image = image)
        } finally {
            NSFileManager.defaultManager.removeItemAtPath(path, null)
        }
    }

    /**
     * Runs the selected model. iOS does not let a background app use the GPU (Metal command
     * buffers fail with "Insufficient Permission (to submit GPU work from background)"), so while
     * the iPhone is locked or another app is in front:
     * - a small GPU model answers on the CPU; a larger one cannot be loaded again in the ~30 s of background time, so the
     *   relay answers when a user setting allows cloud answers, and otherwise [OnDeviceModelWaits] says why there is no
     *   answer ([LockedPhoneAnswers]);
     * - a CPU model (Settings ▸ Local ▸ CPU) runs on the iPhone as usual;
     * - a GPU run that is in flight when the app leaves the foreground is stopped at once and
     *   ends the same way, so a turn never waits on the GPU;
     * - a GPU model's failure in the background too. A CPU model's failure is reported like
     *   in the foreground: the relay stands in only for the GPU, which iOS refuses there (Android 2.6.1: CPU questions
     *   are answered on the phone).
     * Each decision is logged under [IosBackgroundExecution.TAG].
     */
    suspend fun chat(
        messages: List<ChatMessage>,
        imagePath: String = "",
        onToken: (String) -> Unit = {},
    ): String = chat(messages, imagePath, onToken, image = null)

    private suspend fun chat(
        messages: List<ChatMessage>,
        imagePath: String,
        onToken: (String) -> Unit,
        image: ByteArray?,
    ): String {
        stopQuietRun()
        if (backgroundGpuBlocked(if (imagePath.isEmpty()) "question" else "photo question")) {
            return relayFallback(messages, image, onToken)
        }
        if (IosBackgroundExecution.isInBackground) {
            PlatformLogger.i(BACKGROUND_TAG, "On-device model ($selectedName) runs on the CPU in the background (${IosBackgroundExecution.describe()})")
        }
        installBackgroundObserver()
        return try {
            runInterruptible(messages, imagePath, onToken)
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive() // the turn itself was cancelled (replaced): rethrow
            if (!gpuRunInterrupted) throw cancelled
            PlatformLogger.w(BACKGROUND_TAG, "On-device GPU run stopped because the app left the foreground")
            relayFallback(messages, image, onToken)
        } catch (error: Throwable) {
            if (!IosBackgroundExecution.isInBackground || !useGpu) throw error
            PlatformLogger.w(
                BACKGROUND_TAG,
                "On-device model failed in the background (${error.message}) (${IosBackgroundExecution.describe()})",
            )
            relayFallback(messages, image, onToken)
        }
    }

    /** The work behind the user's back in flight ([answerQuietly]); a question or a chat ends it. */
    private var quietRun: Job? = null
    private var quietAgainAt = 0L

    /** The question that follows gets the model first: quiet work does not come back for [QUIET_PAUSE_MS]. */
    private fun stopQuietRun() {
        quietAgainAt = platformElapsedRealtimeMillis() + QUIET_PAUSE_MS
        quietRun?.cancel()
    }

    /** [answerQuietly] stopped because a question or a chat needed the model. */
    class QuietRunStopped : IllegalStateException("The on-device model was needed for a question")

    /**
     * Work behind the user's back (daily summary, Visual Diary; Android LocalModelRequestPriority.LOW). It never goes to
     * the cloud, whatever is allowed for questions: [OnDeviceModelWaits] when iOS refuses the model now, and
     * [QuietRunStopped] as soon as a question comes.
     */
    internal suspend fun answerQuietly(prompt: String, image: ByteArray? = null, onToken: (String) -> Unit = {}): String {
        if (isBusy || platformElapsedRealtimeMillis() < quietAgainAt) throw QuietRunStopped()
        if (backgroundGpuBlocked("quiet work")) throw OnDeviceModelWaits()
        installBackgroundObserver()
        val path = image?.let { "${NSTemporaryDirectory()}cyanbridge-quiet-image.jpg" }
        if (image != null) check(IosMediaPlatform.writeFile(path!!, image)) { "Could not prepare the photo" }
        return try {
            coroutineScope {
                val run = async { runInterruptible(listOf(ChatMessage("user", prompt)), path.orEmpty(), onToken) }
                quietRun = run
                run.await()
            }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw if (gpuRunInterrupted) OnDeviceModelWaits() else QuietRunStopped()
        } finally {
            quietRun = null
            if (path != null) NSFileManager.defaultManager.removeItemAtPath(path, null)
        }
    }

    /** The local run as a child job, so leaving the foreground can stop a GPU run without waiting for it. */
    private suspend fun runInterruptible(messages: List<ChatMessage>, imagePath: String, onToken: (String) -> Unit): String =
        coroutineScope {
            val run = async { runLocal(messages, imagePath, onToken) }
            val onGpu = useGpu
            if (onGpu) {
                gpuRunInterrupted = false
                gpuRun = run
            }
            try {
                run.await()
            } finally {
                if (gpuRun === run) gpuRun = null
            }
        }

    private suspend fun runLocal(
        messages: List<ChatMessage>,
        imagePath: String,
        onToken: (String) -> Unit,
    ): String = runMutex.withLock {
        val runtime = ensureLoaded()
        val messagesJson = buildJsonArray {
            messages.filter { it.content.isNotBlank() }.forEach { message ->
                addJsonObject {
                    put("role", message.role.lowercase())
                    put("content", message.content)
                }
            }
        }.toString()
        val settings = generationSettings
        // Chats with earlier turns run fresh on the Swift side; a first message with a long chat prompt can be cached.
        val cache = cachePlan(systemPrompt, settings, PromptCacheRequest(systemPrompt, hasAudio = false, imageCount = if (imagePath.isEmpty()) 0 else 1))
        val reply = try {
            runtime.awaitGenerate(messagesJson, systemPrompt, settings, imagePath, cache, onToken).getOrThrow()
        } finally {
            // Earlier chat turns make the Swift side start a fresh conversation, whatever the plan said.
            afterRequest(if (messages.count { !it.role.equals("system", ignoreCase = true) } > 1) PromptCachePlan.FRESH else cache)
        }
        logCache(runtime, cache)
        refreshUi()
        stripReasoning(reply).ifBlank { error("The model returned an empty reply") }
    }

    /** Loads the selected model ahead of time (while the user is still asking). */
    suspend fun preload() {
        if (!isActive) return
        if (backgroundGpuBlocked("question's preload")) return
        runCatching { runMutex.withLock { ensureLoaded() } }
            .onFailure { PlatformLogger.w(TAG, "Preload failed: ${it.message}") }
    }

    // ── Keep AI ready (IosModelResidency) ──

    /** A model is loaded (the selected one or one loaded before the selection changed). */
    internal val hasLoadedModel: Boolean get() = loadedPath != null

    /** A load or a generation is running. */
    internal val isBusy: Boolean get() = runMutex.isLocked

    /** When the last request or load ended (platformElapsedRealtimeMillis); 0 before the first. */
    internal var lastUseElapsedMs = 0L
        private set

    /** The system turn the next glasses question starts with is primed ([warmForQuestions]) and still held. */
    internal var questionsTurnPrimed = false
        private set

    /** The cache key that turn was primed with. */
    private var primedKey: String? = null

    /**
     * The turn the next glasses question starts with ([questionTurnPlan]) is primed and still held; also true when that
     * request has no system-prompt cache (nothing to prime).
     */
    internal fun questionTurnHeld(decisionSystemPrompt: String): Boolean {
        val plan = questionTurnPlan(decisionSystemPrompt) ?: return false
        if (plan.second.mode == PromptCacheMode.FRESH) return true
        return questionsTurnPrimed && primedKey == plan.second.key
    }

    /**
     * The system turn the next glasses question starts with, and its cache plan: the spoken decision for a model that
     * hears audio with the app in front; in the background iOS does not let a question start the microphone, so it is
     * transcribed and asked with the chat prompt (SpokenQuestionSelection). Null without a loaded model.
     */
    private fun questionTurnPlan(decisionSystemPrompt: String): Pair<String, PromptCachePlan>? {
        val runtime = bridge ?: return null
        if (loadedPath == null) return null
        val audio = runtime.loadedModelHearsAudio() && !IosBackgroundExecution.isInBackground
        val system = if (audio) decisionSystemPrompt else systemPrompt
        return system to cachePlan(system, generationSettings, PromptCacheRequest(system, hasAudio = audio, imageCount = 0))
    }

    /**
     * Keep AI ready: loads the selected model, then primes the system turn the next glasses question uses: the spoken
     * decision ([decisionSystemPrompt]) for a model that hears audio with the app in front, else the chat prompt the
     * transcript path sends. A question waiting meanwhile runs before the prime (the lock is fair), as on Android.
     */
    internal suspend fun warmForQuestions(decisionSystemPrompt: String) {
        if (!isActive) return
        if (backgroundGpuBlocked("preload")) return
        runMutex.withLock { ensureLoaded() }
        runMutex.withLock { primeQuestionTurn(decisionSystemPrompt) }
    }

    /**
     * The runtime primes a system turn on its own only after a request with a cache plan (a spare after a GPU turn, the
     * root before a CPU clone), so one short request with that plan does it: one token, its reply dropped.
     */
    private suspend fun primeQuestionTurn(decisionSystemPrompt: String) {
        val runtime = bridge ?: return
        if (backgroundGpuBlocked("preload")) return
        val (system, plan) = questionTurnPlan(decisionSystemPrompt) ?: return
        val audio = system == decisionSystemPrompt
        val settings = generationSettings
        if (plan.mode == PromptCacheMode.FRESH) {
            PlatformLogger.i(TAG, "Nothing to prime for $selectedName (no system-prompt cache for this request)")
            return
        }
        if (questionsTurnPrimed && primedKey == plan.key) return
        val started = TimeSource.Monotonic.markNow()
        val primer = buildJsonArray {
            addJsonObject {
                put("role", "user")
                put("content", ".")
            }
        }.toString()
        primedKey = plan.key
        val primed = runtime.awaitGenerate(primer, system, settings.copy(maxTokens = 1), "", plan) {}
        afterRequest(plan)
        primed.getOrElse { failure ->
            questionsTurnPrimed = false
            throw failure
        }
        logCache(runtime, plan)
        PlatformLogger.i(
            TAG,
            "Primed the ${if (audio) "spoken decision" else "chat"} system turn (${plan.mode}, ${system.length} chars) " +
                "in ${started.elapsedNow().inWholeMilliseconds} ms",
        )
    }

    /**
     * After every request: whether the primed question turn is still held. The GPU keeps one spare, primed again after
     * a spoken turn with its key (only in the foreground) and dropped by any other request; the CPU keeps the root of
     * the last cached key.
     */
    private fun afterRequest(plan: PromptCachePlan) {
        lastUseElapsedMs = platformElapsedRealtimeMillis()
        val key = primedKey ?: return
        questionsTurnPrimed = when (plan.mode) {
            PromptCacheMode.FRESH -> questionsTurnPrimed && !runsOnGpu
            PromptCacheMode.CLONE_ROOT -> plan.key == key
            PromptCacheMode.SPARE -> plan.key == key && !IosBackgroundExecution.isInBackground
        }
    }

    /** Keep AI ready's unload; false while the model is in use (a question or a chat reply). */
    internal fun unloadForResidency(): Boolean {
        if (runMutex.isLocked || loadedPath == null) return false
        bridge?.unload()
        forgetLoadedModel()
        refreshUi()
        return true
    }

    // ── Spoken questions straight to the model (IosSpokenQuestions) ──

    val selectedModelName: String? get() = selectedName

    /** The selected model is the one loaded now (with the current GPU and context settings). */
    val isSelectedModelLoaded: Boolean
        get() = selectedName?.let { loadedPath == pathOf(it) && loadedOnGpu == useGpu && loadedContextSize == generationSettings.contextSize } == true

    /** The loaded selected model reports audio input (LiteRT-LM loaded with an audio encoder). */
    val hearsAudio: Boolean get() = isSelectedModelLoaded && bridge?.loadedModelHearsAudio() == true

    /** The loaded model turned out to have no audio input; the caller answers from a transcript instead. */
    class AudioInputUnavailable(message: String) : IllegalStateException(message)

    /**
     * One spoken-question turn with [systemPrompt] (the decision or answer instructions, not the chat prompt) and a
     * single user message: [text], then the image ([imageNote] after it), then the recording at [audioPath] when given.
     * [maxTokens] caps a route-only decision. No relay fallback: a GPU model cannot run in the background.
     */
    suspend fun generateSpoken(
        systemPrompt: String,
        text: String,
        audioPath: String?,
        imagePath: String?,
        imageNote: String?,
        maxTokens: Int?,
        onToken: (String) -> Unit,
    ): String {
        stopQuietRun()
        if (backgroundGpuBlocked("spoken question")) throw OnDeviceModelWaits()
        return runMutex.withLock {
            val runtime = ensureLoaded()
            if (audioPath != null && !runtime.loadedModelHearsAudio()) {
                throw AudioInputUnavailable("$selectedName was loaded without audio input")
            }
            val messagesJson = buildJsonArray {
                addJsonObject {
                    put("role", "user")
                    put("content", text)
                }
            }.toString()
            val settings = generationSettings.let { base -> maxTokens?.let { base.copy(maxTokens = it) } ?: base }
            val cache = cachePlan(
                systemPrompt,
                settings,
                PromptCacheRequest(
                    systemPrompt,
                    hasAudio = audioPath != null,
                    imageCount = if (imagePath == null) 0 else 1,
                    // The photo comes with the spoken question's note, under the spoken questions' system turn.
                    photoDecided = imagePath != null && !imageNote.isNullOrBlank(),
                ),
            )
            installBackgroundObserver()
            // As in chat(): a GPU run is stopped when the app leaves the foreground (iOS refuses Metal work there). On
            // 2026-11-30 the screen went off right as a photo answer started: the run never ended and the assistant
            // ignored every "Hey Cyan" after it. The turn now fails at once instead.
            val reply = try {
                coroutineScope {
                    val run = async {
                        // The primed question turn: still held after this request? (Keep AI ready)
                        try {
                            runRequest(runtime, messagesJson, systemPrompt, settings, imagePath, imageNote, audioPath, cache, onToken)
                        } finally {
                            afterRequest(cache)
                        }
                    }
                    if (useGpu) {
                        gpuRunInterrupted = false
                        gpuRun = run
                    }
                    try {
                        run.await()
                    } finally {
                        if (gpuRun === run) gpuRun = null
                    }
                }
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive() // the turn itself was cancelled (replaced): rethrow
                if (!gpuRunInterrupted) throw cancelled
                PlatformLogger.w(BACKGROUND_TAG, "On-device GPU spoken turn stopped because the app left the foreground")
                throw OnDeviceModelWaits()
            }.getOrThrow()
            logCache(runtime, cache)
            refreshUi()
            stripReasoning(reply)
        }
    }

    private suspend fun runRequest(
        runtime: LocalModelBridge,
        messagesJson: String,
        systemPrompt: String,
        settings: LocalGenerationSettings,
        imagePath: String?,
        imageNote: String?,
        audioPath: String?,
        cache: PromptCachePlan,
        onToken: (String) -> Unit,
    ): Result<String> =
        if (audioPath != null) {
            runtime.awaitGenerateWithAudio(messagesJson, systemPrompt, settings, imagePath.orEmpty(), imageNote.orEmpty(), audioPath, cache, onToken)
        } else {
            runtime.awaitGenerate(messagesJson, systemPrompt, settings, imagePath.orEmpty(), cache, onToken)
        }

    /**
     * The shared system-prompt cache rules ([LocalPromptCache], as on Android) for the loaded model: a clone of the
     * primed system turn on the CPU, the primed spare on the GPU. Only LiteRT-LM files have the cache.
     */
    private fun cachePlan(systemPrompt: String, settings: LocalGenerationSettings, request: PromptCacheRequest): PromptCachePlan {
        val path = loadedPath ?: return PromptCachePlan.FRESH
        if (!path.endsWith(".litertlm", ignoreCase = true)) return PromptCachePlan.FRESH
        val onGpu = bridge?.loadedModelOnGpu() ?: loadedOnGpu
        val mode = LocalPromptCache.mode(if (onGpu) LocalCacheBackend.GPU else LocalCacheBackend.CPU, path, request)
        if (mode == PromptCacheMode.FRESH) return PromptCachePlan.FRESH
        return PromptCachePlan(mode, LocalPromptCache.key(systemPrompt, settings.topK, settings.topP, settings.temperature, settings.seed))
    }

    private fun logCache(runtime: LocalModelBridge, cache: PromptCachePlan) {
        if (cache.mode == PromptCacheMode.FRESH) return
        PlatformLogger.i(TAG, "System-prompt cache (${cache.mode}): ${runtime.lastPromptCacheNote().ifBlank { "no note" }}")
    }

    /** Stops the running generation (a spoken decision whose route is already known). */
    fun cancelGeneration() {
        bridge?.cancel()
    }

    // ── Background (locked iPhone) ──

    private const val BACKGROUND_TAG = IosBackgroundExecution.TAG
    /** The relay used for turns the GPU model cannot run in the background (same service as without a local model). */
    private val backgroundRelayChat by lazy { RelayChatAiService(settings = IosBackgroundFallbackRelaySettings) }
    private val backgroundRelayImage by lazy { RelayImageAiService(settings = IosBackgroundFallbackRelaySettings) }
    private var gpuRun: Job? = null
    private var gpuRunInterrupted = false
    private var backgroundObserverInstalled = false

    /** True (and logged) when the model would run on the GPU while the app is in the background. */
    private fun backgroundGpuBlocked(what: String): Boolean {
        if (!IosBackgroundExecution.isInBackground || !prefersGpu) return false
        // Already on the CPU (no GPU for this model, or an earlier question in the background).
        if (isSelectedModelLoaded && bridge?.loadedModelOnGpu() == false) return false
        val plan = LockedPhoneAnswers.plan(
            modelBytes = selectedName?.let(::sizeOf) ?: 0L,
            ramGb = IosDeviceCapability.ramGb,
            backgroundSecondsLeft = UIApplication.sharedApplication.backgroundTimeRemaining,
            cloudAllowed = cloudAnswersAllowed,
        )
        PlatformLogger.i(
            BACKGROUND_TAG,
            "On-device model ($selectedName) is set to the GPU, which iOS does not allow in the background: " +
                "$plan for this $what (${IosBackgroundExecution.describe()})",
        )
        // "Keep AI ready" never swaps the model's processor; only a question does.
        cpuWhileInBackground = plan == LockedPhoneAnswers.Plan.CPU && what != "preload"
        return !cpuWhileInBackground
    }

    /**
     * The user lets the cloud answer: Pro is the chosen provider, or "Use free cloud questions" was chosen for this phone.
     * The on-device choice alone never sends a question away.
     */
    private val cloudAnswersAllowed: Boolean
        get() = IosProRouting.isActive ||
            WeakPhoneChoice.fromKey(AssistantPrefs.QuestionRouting.weakPhoneChoice.get()) == WeakPhoneChoice.CLOUD

    /**
     * The on-device model could not answer because iOS refuses its GPU work while CyanBridge is not in front, and the user
     * did not allow cloud answers. The message is for a chat; glasses questions say their own ([IosLockedQuestions]).
     */
    class OnDeviceModelWaits : IllegalStateException(IosSpokenTexts(platformLanguageTag()).modelStoppedInBackground)

    /** Stops a GPU run the moment the app leaves the foreground (its Metal work would fail from now on). */
    private fun installBackgroundObserver() {
        if (backgroundObserverInstalled) return
        backgroundObserverInstalled = true
        NSNotificationCenter.defaultCenter.addObserverForName(
            UIApplicationDidEnterBackgroundNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            val run = gpuRun?.takeIf { it.isActive } ?: return@addObserverForName
            PlatformLogger.w(BACKGROUND_TAG, "App entered the background during a GPU run of $selectedName: stopping it")
            gpuRunInterrupted = true
            run.cancel()
        }
    }

    /**
     * Answers one turn with the relay when a user setting allows it; [OnDeviceModelWaits] otherwise. The reply also goes
     * through [onToken] so it is spoken even when an interrupted local run already streamed part of an answer. Relay
     * errors come back as "Error: …", which callers treat as a failed answer (never spoken).
     */
    private suspend fun relayFallback(messages: List<ChatMessage>, image: ByteArray?, onToken: (String) -> Unit): String {
        if (!cloudAnswersAllowed) {
            PlatformLogger.i(BACKGROUND_TAG, "The on-device model was chosen: this turn does not go to the cloud (${IosBackgroundExecution.describe()})")
            throw OnDeviceModelWaits()
        }
        // Without Pro this spends one of the day's free cloud questions (IosFreeCloud).
        if (!IosProRouting.isActive) IosFreeCloud.ensureAccount()
        val started = TimeSource.Monotonic.markNow()
        val reply = if (image != null) {
            val prompt = messages.lastOrNull { it.role.equals("user", ignoreCase = true) }?.content.orEmpty()
            backgroundRelayImage.analyzeImage(image, prompt).let { reply ->
                if (reply.startsWith("Error:")) reply else VisionReplyPolicy.relayReply(reply, detectVisionFailure = true).spoken
            }
        } else {
            backgroundRelayChat.chat(messages).message.content
        }
        val failed = reply.startsWith("Error:")
        PlatformLogger.i(
            BACKGROUND_TAG,
            "Relay ${if (failed) "failed" else "answered"} in ${started.elapsedNow().inWholeMilliseconds} ms instead of the on-device model" +
                (if (failed) ": $reply" else " (${reply.length} chars)") + " (${IosBackgroundExecution.describe()})",
        )
        if (!failed) onToken(reply)
        // Without Pro the turn was a free cloud question: the daily limit is said, not dropped as an error.
        if (failed) IosFreeCloud.limitSentence(reply)?.let { sentence -> return sentence.also(onToken) }
        return reply
    }

    private suspend fun ensureLoaded(): LocalModelBridge {
        val runtime = bridge ?: error("On-device runtimes are not available in this build")
        val name = selectedName ?: error("No on-device model selected")
        val path = pathOf(name)
        val contextSize = generationSettings.contextSize
        if (loadedPath != path || loadedOnGpu != useGpu || loadedContextSize != contextSize) {
            refreshUi(getString(Res.string.i18n_ios_models_loading, name))
            // A new engine holds no primed turn.
            forgetPrimedTurn()
            // A glasses question waiting for this load says "Initializing local model" (IosLocalModelLoadCue).
            LocalModelLoadAnnouncer.shared.onColdLoadStarted(name)
            try {
                runtime.awaitLoad(path, useGpu, contextSize).getOrElse {
                    loadedPath = null
                    refreshUi()
                    throw it
                }
            } finally {
                LocalModelLoadAnnouncer.shared.onColdLoadFinished()
            }
            loadedPath = path
            loadedOnGpu = useGpu
            loadedContextSize = contextSize
            lastUseElapsedMs = platformElapsedRealtimeMillis()
            PlatformLogger.i(TAG, "Loaded $name (gpu=${runtime.loadedModelOnGpu()}, asked gpu=$useGpu, context=$contextSize, audio input=${runtime.loadedModelHearsAudio()}): ${runtime.loadedModelNote()}")
            // Keep AI ready: the idle and memory checks start with any load.
            IosModelResidency.onModelLoaded()
        }
        return runtime
    }

    private fun forgetPrimedTurn() {
        questionsTurnPrimed = false
        primedKey = null
    }

    /** Qwen3-style models think inside <think> tags before answering. */
    private fun stripReasoning(text: String): String =
        text.replace(Regex("<think>[\\s\\S]*?</think>"), "").substringBefore("<think>").trim()

    /**
     * Launch-time check used with CYANBRIDGE_LOCAL_MODEL_SELFTEST (1 or a model file name):
     * selects that model, or the first installed one when none is chosen, asks one question
     * and logs the outcome.
     */
    fun runSelfTest(modelName: String) {
        scope.launch {
            if (modelName in installedFiles()) preferences.putString(KEY_SELECTED, modelName)
            if (selectedName == null) installedFiles().firstOrNull()?.let { preferences.putString(KEY_SELECTED, it) }
            val name = selectedName ?: return@launch PlatformLogger.w(TAG, "Self-test: no model in $modelsDirectory")
            PlatformLogger.i(TAG, "Self-test: $name (gpu=$useGpu)")
            val started = TimeSource.Monotonic.markNow()
            runCatching { chat(listOf(ChatMessage("user", "What is the capital of France? Answer in one sentence."))) }
                .onSuccess { PlatformLogger.i(TAG, "Self-test reply in ${started.elapsedNow()}: $it") }
                .onFailure { PlatformLogger.e(TAG, "Self-test failed: ${it.message}") }
            // Optional image check: put a JPEG at Documents/selftest.jpg.
            val documents = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true).first() as String
            val photo = IosMediaPlatform.readFile("$documents/selftest.jpg") ?: return@launch
            val imageStarted = TimeSource.Monotonic.markNow()
            val imagePrompt = (platform.Foundation.NSProcessInfo.processInfo.environment["CYANBRIDGE_LOCAL_MODEL_SELFTEST_PROMPT"] as? String)
                ?.takeIf { it.isNotBlank() } ?: "Describe this image in one sentence."
            runCatching { describeImage(photo, imagePrompt) }
                .onSuccess { PlatformLogger.i(TAG, "Self-test image reply in ${imageStarted.elapsedNow()}: $it") }
                .onFailure { PlatformLogger.e(TAG, "Self-test image failed: ${it.message}") }
        }
    }

    // ── Screen ──

    /** Opens the screen (its texts load first); [initialQuery] (screenshot harness) then searches the catalog. */
    fun open(initialQuery: String? = null) {
        scope.launch {
            uiState = buildState(remote = IosRemoteModelSettings.savedDraft())
            isOpen = true
            initialQuery?.let(::onCatalogSearchQueryChange)
        }
    }

    /** Filters the curated list as the user types and searches Hugging Face after a short pause. */
    fun onCatalogSearchQueryChange(query: String) {
        searchJob?.cancel()
        val trimmed = query.trim()
        uiState = uiState.copy(
            catalogExpanded = true,
            catalogSearch = LocalModelCatalogSearchUiState(
                query = query,
                isSearching = trimmed.length >= 2,
                status = "",
            ),
        )
        if (trimmed.isNotEmpty() && trimmed.length < 2) {
            scope.launch {
                val hint = getString(Res.string.i18n_ios_models_search_too_short)
                val search = uiState.catalogSearch
                if (search != null && search.query == query) uiState = uiState.copy(catalogSearch = search.copy(status = hint))
            }
        }
        refreshUi()
        if (trimmed.length < 2) return
        searchJob = scope.launch {
            delay(600)
            val found = runCatching { IosHuggingFaceSearch.search(trimmed, huggingFaceToken) }
            found.getOrNull()?.forEach { searchResults[it.id] = it }
            // Models this iPhone can run first, then by Hugging Face popularity (the API order).
            val results = found.getOrNull().orEmpty().sortedBy { !IosDeviceCapability.assess(it).supported }
            PlatformLogger.i(
                TAG,
                "Search \"$trimmed\": ${found.exceptionOrNull()?.message ?: results.joinToString { "${it.displayName} ${formatSize(it.sizeBytes)}" }}",
            )
            val status = found.exceptionOrNull()?.let { getString(Res.string.i18n_ios_models_search_failed, it.message.toString()) }
                ?: if (results.isEmpty()) {
                    getString(Res.string.i18n_ios_models_search_no_results, trimmed)
                } else {
                    getString(Res.string.i18n_ios_models_search_results, results.size)
                }
            val items = results.map { catalogItem(it) }
            if (uiState.catalogSearch?.query?.trim() != trimmed) return@launch
            uiState = uiState.copy(
                catalogSearch = LocalModelCatalogSearchUiState(
                    query = uiState.catalogSearch?.query ?: query,
                    status = status,
                    results = items,
                ),
            )
        }
    }

    fun handle(action: LocalModelsAction) {
        when (action) {
            LocalModelsAction.Back -> requestClose()
            LocalModelsAction.DiscardChangesAndBack -> discardChangesAndClose()
            LocalModelsAction.Refresh -> refreshUi()
            LocalModelsAction.ImportModel -> importModel()
            is LocalModelsAction.SelectInstalledModel -> {
                preferences.putString(KEY_SELECTED, action.id)
                refreshUi()
            }
            LocalModelsAction.ShowSelectedModelInfo -> showSelectedModelInfo()
            LocalModelsAction.UnloadSelectedModel -> unload { getString(Res.string.i18n_ios_models_unloaded) }
            LocalModelsAction.RemoveSelectedModel -> selectedName?.let(::confirmDelete)
            is LocalModelsAction.DownloadCatalogModel -> download(action.id)
            is LocalModelsAction.ShowCatalogModelInfo -> findEntry(action.id)?.let(::showCatalogInfo)
            LocalModelsAction.CancelDownload -> cancelDownload()
            LocalModelsAction.RunWarmup -> openModelTest()
            LocalModelsAction.SaveGenerationSettings -> saveGenerationSettings()
            is LocalModelsAction.ToggleSection -> uiState = when (action.section) {
                LocalModelsSection.CATALOG -> uiState.copy(catalogExpanded = !uiState.catalogExpanded)
                LocalModelsSection.REMOTE_SERVER -> uiState.copy(remoteServerExpanded = !uiState.remoteServerExpanded)
                LocalModelsSection.GENERATION_SETTINGS ->
                    uiState.copy(generationSettingsExpanded = !uiState.generationSettingsExpanded)
                else -> uiState
            }
            is LocalModelsAction.SelectOption -> if (action.field == LocalModelOptionField.COMPUTE_BACKEND) {
                preferences.putBoolean(KEY_USE_GPU, action.index == 0 && bridge?.gpuAvailable() == true)
                refreshUi()
            }
            // The download token is stored in the Keychain as it is typed; other edits wait for Save.
            is LocalModelsAction.UpdateText -> if (action.field == LocalModelTextField.HUGGING_FACE_TOKEN) {
                saveHuggingFaceToken(action.value)
                uiState = uiState.copy(generation = uiState.generation.copy(huggingFaceToken = action.value))
            } else {
                uiState.withDraftEdit(action)?.let { uiState = it }
            }
            is LocalModelsAction.SetToggle -> uiState.withDraftEdit(action)?.let { uiState = it }
            LocalModelsAction.TestRemoteServer -> {
                val draft = uiState.remoteServer
                scope.launch {
                    setRemoteStatus(getString(Res.string.i18n_ios_models_remote_testing, draft.baseUrl.trim()))
                    setRemoteStatus(IosRemoteOpenAiClient.healthCheck(draft.baseUrl, draft.apiKey))
                }
            }
            LocalModelsAction.SaveRemoteServer -> {
                val draft = uiState.remoteServer
                scope.launch {
                    val status = IosRemoteModelSettings.save(draft)
                    val state = buildState(remote = draft.copy(status = status))
                    uiState = state.copy(hasUnsavedChanges = false)
                }
            }
            else -> Unit
        }
    }

    private fun setRemoteStatus(status: String) {
        uiState = uiState.copy(remoteServer = uiState.remoteServer.copy(status = status))
    }

    private fun refreshUi(warmup: String? = null) = refreshUi { warmup }

    /**
     * Rebuilds the screen state. Every text is resolved (suspending) before the current state is read, so edits made
     * meanwhile (search typing, downloads) are never overwritten.
     */
    private fun refreshUi(warmup: suspend () -> String?) {
        scope.launch {
            val message = warmup()
            val wanted = uiState.catalogSearch?.results.orEmpty().mapNotNull { searchResults[it.id] }
            val items = catalogItems(IosModelCatalog.curated + wanted)
            val fresh = buildState(remote = uiState.remoteServer, curatedItems = items)
            val current = uiState
            val query = current.catalogSearch?.query.orEmpty()
            uiState = fresh.copy(
                remoteServer = current.remoteServer,
                catalogExpanded = current.catalogExpanded,
                remoteServerExpanded = current.remoteServerExpanded,
                download = current.download,
                hasUnsavedChanges = current.hasUnsavedChanges,
                warmupResult = message ?: current.warmupResult,
                catalogSearch = current.catalogSearch?.let { search ->
                    search.copy(results = search.results.map { items[it.id] ?: it })
                },
                catalog = IosModelCatalog.curated.filter { query.isBlank() || IosModelCatalog.matches(it, query) }
                    .mapNotNull { items[it.id] },
                generationSettingsExpanded = current.generationSettingsExpanded,
                generation = current.generation.copy(
                    computeBackendOptions = backendOptions(),
                    computeBackendIndex = if (useGpu) 0 else backendOptions().lastIndex,
                    computeBackendNote = fresh.generation.computeBackendNote,
                ),
            )
        }
    }

    private fun backendOptions(): List<String> =
        // Android's processor labels (LocalComputeBackend); the NPU does not exist on iPhones.
        if (bridge?.gpuAvailable() == true) listOf("GPU", "CPU") else listOf("CPU")

    private suspend fun backendNote(): String = getString(
        if (bridge?.gpuAvailable() == true) Res.string.i18n_ios_models_backend_gpu_note else Res.string.i18n_ios_models_backend_cpu_note,
    )

    private suspend fun catalogItems(entries: List<LocalModelCatalogEntry>): Map<String, LocalModelCatalogUiItem> =
        entries.associate { it.id to catalogItem(it) }

    /** [curatedItems]: the curated rows when the caller already built them. */
    private suspend fun buildState(
        remote: RemoteInferenceUiState,
        curatedItems: Map<String, LocalModelCatalogUiItem>? = null,
    ): LocalModelsConfigureUiState {
        val items = curatedItems ?: catalogItems(IosModelCatalog.curated)
        val files = installedFiles()
        val selected = selectedName
        val loaded = selected != null && loadedPath == pathOf(selected)
        val engineStatus = getString(
            if (bridge != null) Res.string.i18n_ios_models_engine_ready else Res.string.i18n_ios_models_engine_missing,
        )
        val selectedModelStatus = when {
            selected == null -> getString(Res.string.i18n_ios_models_status_none)
            IosRemoteModelSettings.isActive -> getString(Res.string.i18n_ios_models_status_remote, selected)
            loaded -> getString(Res.string.i18n_ios_models_status_loaded, selected, if (loadedOnGpu) "GPU" else "CPU")
            else -> getString(Res.string.i18n_ios_models_status_selected, selected)
        }
        val emptyStateMessage = getString(Res.string.i18n_ios_models_empty_state)
        val backendNote = backendNote()
        return LocalModelsConfigureUiState(
            engineStatus = engineStatus,
            deviceSummary = "${UIDevice.currentDevice.model} · ${IosDeviceCapability.format(IosDeviceCapability.ramGb, 0)} GB RAM" +
                if (IosDeviceCapability.isSimulator) " (simulated Pro Max)" else "",
            selectedModelStatus = selectedModelStatus,
            emptyStateMessage = emptyStateMessage,
            installedModels = files.map { InstalledModelUiItem(it, "$it (${formatSize(sizeOf(it))})") },
            selectedInstalledModelId = selected,
            catalog = IosModelCatalog.curated.mapNotNull { items[it.id] },
            catalogSearch = LocalModelCatalogSearchUiState(),
            catalogExpanded = files.isEmpty(),
            remoteServerExpanded = remote.enabled,
            generation = LocalModelGenerationUiState(
                computeBackendOptions = backendOptions(),
                computeBackendIndex = if (useGpu) 0 else backendOptions().lastIndex,
                computeBackendNote = backendNote,
                systemPrompt = systemPrompt,
                huggingFaceToken = huggingFaceToken,
            ).withSettings(generationSettings),
            remoteServer = remote,
        )
    }

    /** Validates the Assistant behavior + Advanced options drafts like Android's saveGenerationSettings. */
    private fun saveGenerationSettings(announce: Boolean = true) {
        val draft = uiState.generation
        val defaults = LocalGenerationSettings()
        val parsed = LocalGenerationSettings(
            maxTokens = draft.maxTokens.trim().toIntOrNull()?.coerceIn(32, 8192) ?: defaults.maxTokens,
            contextSize = draft.contextSize.trim().toIntOrNull()?.coerceIn(1024, 32768) ?: defaults.contextSize,
            temperature = draft.temperature.trim().replace(',', '.').toDoubleOrNull()?.coerceIn(0.0, 2.0) ?: defaults.temperature,
            topK = draft.topK.trim().toIntOrNull()?.coerceIn(1, 200) ?: defaults.topK,
            topP = draft.topP.trim().replace(',', '.').toDoubleOrNull()?.coerceIn(0.05, 1.0) ?: defaults.topP,
            repetitionPenalty = draft.repetitionPenalty.trim().replace(',', '.').toDoubleOrNull()?.coerceIn(0.8, 2.0)
                ?: defaults.repetitionPenalty,
            seed = draft.seed.trim().toIntOrNull() ?: defaults.seed,
        )
        preferences.putString(KEY_SYSTEM_PROMPT, draft.systemPrompt.ifBlank { defaultSystemPrompt })
        preferences.putString(KEY_GENERATION, Json.encodeToString(StoredGenerationSettings.from(parsed)))
        uiState = uiState.copy(
            hasUnsavedChanges = false,
            generation = draft.withSettings(parsed),
        )
        if (announce) {
            scope.launch {
                val saved = getString(Res.string.i18n_ios_models_settings_saved)
                uiState = uiState.copy(warmupResult = saved)
            }
        }
        PlatformLogger.i(TAG, "Generation settings saved: $parsed")
    }

    // ── Model performance test (Android LocalModelTestDestination) ──

    /** The performance test over the local models screen while it runs; null when closed. */
    var modelTest by mutableStateOf<LocalModelTestViewModel?>(null)
        private set

    /** "Test model now": saves the settings (as Android does) and opens the shared performance test. */
    private fun openModelTest() {
        if (selectedName == null) {
            refreshUi { getString(Res.string.i18n_localmodels_select_first) }
            return
        }
        saveGenerationSettings(announce = false)
        modelTest = LocalModelTestViewModel(IosLocalModelTestRunner).also { it.start() }
    }

    fun closeModelTest() {
        val test = modelTest ?: return
        modelTest = null
        test.viewModelScope.cancel()
        refreshUi()
    }

    /** The test target: the selected file on its runtime and backend. iPhones have no MTP, so it is a baseline run. */
    internal fun testTarget(): LocalModelTestTarget? {
        val name = selectedName ?: return null
        return LocalModelTestTarget(
            modelName = name,
            runtime = if (name.endsWith(".gguf", ignoreCase = true)) "llama.cpp" else "LiteRT",
            backend = if (useGpu) "GPU" else "CPU",
            liteRt = false,
        )
    }

    /** Android LocalChatSessionManager.runWarmupProbe: loads the model, then times one short generation. */
    internal suspend fun runBaselineProbe(): LocalModelBaseline = runMutex.withLock {
        check(!backgroundGpuBlocked("performance test")) { "The on-device GPU model cannot run while CyanBridge is in the background" }
        val runtime = ensureLoaded()
        val messagesJson = buildJsonArray {
            addJsonObject {
                put("role", "user")
                put("content", BENCHMARK_PROMPT)
            }
        }.toString()
        val settings = generationSettings.copy(maxTokens = BENCHMARK_MAX_TOKENS)
        val started = TimeSource.Monotonic.markNow()
        var firstTokenMs: Long? = null
        var pieces = 0
        val result = try {
            runtime.awaitGenerate(messagesJson, systemPrompt, settings) { piece ->
                if (piece.isNotEmpty()) {
                    if (firstTokenMs == null) firstTokenMs = started.elapsedNow().inWholeMilliseconds
                    pieces++
                }
            }
        } finally {
            // Keep AI ready: an uncached request (a GPU model's primed spare is gone after it).
            afterRequest(PromptCachePlan.FRESH)
        }
        val elapsed = started.elapsedNow().inWholeMilliseconds
        result.getOrThrow()
        PlatformLogger.i(TAG, "Performance test: $pieces pieces in $elapsed ms (first after ${firstTokenMs ?: -1} ms)")
        LocalModelBaseline(
            generatedTokens = pieces,
            elapsedMs = elapsed,
            fallbackReason = null,
            // The iOS runtimes do not report the prompt's token count: prompt speed is left unmeasured.
            promptTokens = 0,
            firstTokenMs = firstTokenMs,
        )
    }

    /** Android LocalChatSessionManager's probe prompt for the CPU and GPU. */
    private const val BENCHMARK_PROMPT = "Count numbers from 1 to 20 separated by spaces on one line."
    private const val BENCHMARK_MAX_TOKENS = 128

    private fun LocalModelGenerationUiState.withSettings(settings: LocalGenerationSettings) = copy(
        temperature = settings.temperature.toString(),
        topP = settings.topP.toString(),
        topK = settings.topK.toString(),
        maxTokens = settings.maxTokens.toString(),
        repetitionPenalty = settings.repetitionPenalty.toString(),
        contextSize = settings.contextSize.toString(),
        seed = settings.seed.toString(),
    )

    /** Mirrors Android's catalog rows: quantization • size • description, and the device check as status. */
    private suspend fun catalogItem(entry: LocalModelCatalogEntry): LocalModelCatalogUiItem {
        val installed = entry.expectedFilename in installedFiles()
        val assessment = IosDeviceCapability.assess(entry)
        val runtime = if (entry.format == "litertlm") "LiteRT-LM" else "llama.cpp"
        val description = IosModelCatalog.description(entry)
        val status = when {
            installed -> getString(Res.string.i18n_ios_models_ready)
            !assessment.supported -> assessment.blockers.resolveAll().joinToString(" ")
            entry.gatedDownload && huggingFaceToken.isBlank() -> getString(Res.string.i18n_ios_models_gated)
            else -> assessment.warnings.resolveAll().joinToString(" ")
                .ifBlank { getString(Res.string.i18n_ios_models_compatible) }
        }
        val downloadLabel = getString(
            when {
                downloadingId == entry.id -> Res.string.i18n_ios_models_downloading
                installed -> Res.string.i18n_ios_models_installed
                !assessment.supported -> Res.string.i18n_ios_models_download_anyway
                else -> Res.string.i18n_ios_models_download
            },
        )
        return LocalModelCatalogUiItem(
            id = entry.id,
            title = entry.displayName,
            details = "${entry.quantization} • ${formatSize(entry.sizeBytes)} • $runtime • $description",
            status = status,
            downloadLabel = downloadLabel,
            canDownload = !installed && downloadingId == null && entry.sourceUrl != null,
        )
    }

    private fun showCatalogInfo(entry: LocalModelCatalogEntry) {
        scope.launch {
            val assessment = IosDeviceCapability.assess(entry)
            val description = IosModelCatalog.description(entry)
            val fileLine = getString(Res.string.i18n_ios_models_info_file, entry.expectedFilename)
            val sizeLine = getString(Res.string.i18n_ios_models_info_size, formatSize(entry.sizeBytes), entry.quantization)
            val needsLine = getString(
                Res.string.i18n_ios_models_info_needs,
                IosDeviceCapability.format(entry.minRamGb, 1),
                IosDeviceCapability.format(IosDeviceCapability.ramGb, 1),
            )
            val blockers = assessment.blockers.resolveAll()
            val warnings = assessment.warnings.resolveAll()
            val license = IosModelCatalog.licenseNote(entry)
            val message = buildString {
                appendLine(description)
                appendLine()
                appendLine(fileLine)
                appendLine(sizeLine)
                appendLine(needsLine)
                blockers.forEach { appendLine("⚠️ $it") }
                warnings.forEach { appendLine("• $it") }
                appendLine(license)
                append(entry.sourcePageUrl ?: entry.sourceUrl.orEmpty())
            }
            val link = entry.sourcePageUrl ?: entry.sourceUrl.orEmpty()
            IosMediaPlatform.showCopyAlert(entry.displayName, message, getString(Res.string.i18n_ios_models_copy_link), link)
        }
    }

    private fun formatSize(bytes: Long): String =
        if (bytes >= 1_000_000_000) "${IosDeviceCapability.format(bytes / 1_000_000_000.0, 2)} GB" else "${bytes / 1_000_000} MB"

    // ── Actions ──

    /** The selected model's file, for the `-cacheBench` measurement ([IosPromptCacheBench]); null without one. */
    internal fun selectedModelPath(): String? = selectedName?.let(::pathOf)

    /** The bench unloaded the model: the next question loads it again. */
    internal fun forgetLoadedModel() {
        loadedPath = null
        forgetPrimedTurn()
    }

    private fun unload(message: suspend () -> String?) {
        bridge?.unload()
        forgetLoadedModel()
        refreshUi(message)
    }

    private fun showSelectedModelInfo() {
        val name = selectedName ?: return
        scope.launch {
            val runtime = if (name.endsWith(".gguf", ignoreCase = true)) "llama.cpp" else "LiteRT-LM"
            val message = getString(
                Res.string.i18n_ios_models_selected_info,
                runtime,
                formatSize(sizeOf(name)),
                generationSettings.contextSize,
            )
            val deleteTitle = getString(Res.string.i18n_ios_models_delete_model)
            val okTitle = getString(Res.string.i18n_ios_app_ok)
            AppDialogs.alert(
                title = name,
                message = message,
                neutral = AppDialogAction(deleteTitle) { confirmDelete(name) },
                dismiss = AppDialogAction(okTitle),
            )
        }
    }

    /** Back: with unsaved edits, the same prompt as the screen's back arrow (Android LocalModelsConfigureViewModel). */
    private fun requestClose() {
        if (!uiState.hasUnsavedChanges) {
            isOpen = false
            return
        }
        scope.launch {
            val discard = AppDialogs.confirm(
                title = getString(Res.string.i18n_localmodels_unsaved_title),
                message = getString(Res.string.i18n_localmodels_unsaved_message),
                confirmLabel = getString(Res.string.i18n_localmodels_discard),
                cancelLabel = getString(Res.string.i18n_localmodels_keep_editing),
            )
            if (discard) discardChangesAndClose()
        }
    }

    /** Leaves without saving: the next opening shows the saved settings again. */
    private fun discardChangesAndClose() {
        uiState = uiState.copy(hasUnsavedChanges = false)
        isOpen = false
    }

    private fun confirmDelete(name: String) {
        scope.launch {
            val confirmed = IosMediaPlatform.confirm(
                getString(Res.string.i18n_ios_models_delete_title, name),
                getString(Res.string.i18n_ios_models_delete_message),
                getString(Res.string.action_delete),
                getString(Res.string.action_cancel),
            )
            if (!confirmed) return@launch
            if (loadedPath == pathOf(name)) unload { "" }
            NSFileManager.defaultManager.removeItemAtPath(pathOf(name), null)
            if (name.endsWith(".litertlm", ignoreCase = true)) IosLiteRtLmCache.shared.deleteFor(name, installedFiles())
            if (preferences.getString(KEY_SELECTED, "") == name) preferences.putString(KEY_SELECTED, "")
            refreshUi(getString(Res.string.i18n_ios_models_deleted, name))
        }
    }

    /** First-run setup's starter model: downloads it unless it is installed (then selects it) or downloading. */
    fun downloadStarter(id: String) {
        val entry = findEntry(id) ?: return
        if (entry.expectedFilename in installedFiles()) {
            if (selectedName == null) preferences.putString(KEY_SELECTED, entry.expectedFilename)
            return
        }
        download(id)
    }

    /** First-run setup: stops the running download when [toStop] names it. Installed models stay. */
    fun cancelStarterDownload(toStop: (downloadingId: String?) -> String?) {
        val id = toStop(downloadingId) ?: return
        PlatformLogger.i(TAG, "Setup: no on-device model chosen, stopping the download of $id")
        cancelDownload()
    }

    /** Same gate as Android's requestDownload: blockers and warnings are shown before starting. */
    private fun download(id: String) {
        val entry = findEntry(id) ?: return
        if (downloadingId != null) return
        val token = huggingFaceToken
        if (entry.gatedDownload && token.isBlank()) {
            refreshUi { getString(Res.string.i18n_ios_models_gated_named, entry.displayName) }
            return
        }
        val assessment = IosDeviceCapability.assess(entry)
        val problems = assessment.blockers + assessment.warnings
        if (problems.isEmpty()) {
            startDownload(entry, token)
            return
        }
        scope.launch {
            val problemTexts = problems.resolveAll()
            val proceed = IosMediaPlatform.confirm(
                title = getString(Res.string.i18n_ios_models_device_warning),
                message = problemTexts.joinToString("\n\n") +
                    if (!assessment.supported) "\n\n" + getString(Res.string.i18n_ios_models_may_close_app) else "",
                confirmTitle = getString(
                    if (assessment.supported) Res.string.i18n_ios_models_continue else Res.string.i18n_ios_models_download_anyway,
                ),
                cancelTitle = getString(Res.string.action_cancel),
            )
            if (proceed) startDownload(entry, token)
        }
    }

    private fun startDownload(entry: LocalModelCatalogEntry, token: String) {
        val source = entry.sourceUrl ?: return
        val url = NSURL.URLWithString(source) ?: return
        val authorization = if (token.isNotBlank() && url.host?.endsWith("huggingface.co") == true) "Bearer ${token.trim()}" else ""
        // Android 2.6.0 checks size, format and checksum before the model counts as installed: the download goes to a
        // .part file first, and only a checked file gets the model's name.
        val partial = "${pathOf(entry.expectedFilename)}.part"
        NSFileManager.defaultManager.removeItemAtPath(partial, null)
        val generation = downloadGeneration
        scope.launch {
            val starting = getString(Res.string.i18n_ios_models_downloading_named, entry.displayName)
            if (generation == downloadGeneration) {
                uiState = uiState.copy(download = LocalModelDownloadUiState(isInFlight = true, message = starting, progressPercent = 0))
            }
        }
        UsageAnalytics.recorder?.started(UsageFeature.MODEL_DOWNLOAD, entry.id)
        downloadingId = entry.id
        downloadEntry = entry
        preferences.putString(KEY_PENDING_DOWNLOAD, entry.id)
        preferences.putString(KEY_PENDING_ENTRY, Json.encodeToString(PendingDownload.from(entry)))
        IosLocalModelReadiness.downloadStarted(entry.id)
        IosStatusPresence.downloadStarted(entry.displayName)
        // The user just asked for a download that takes minutes: a good moment to ask about notifications.
        IosStatusPresence.requestNotificationPermission()
        attachBackgroundDownloads()
        val background = ModelDownloadRegistry.bridge
        if (background != null && background.start(entry.id, source, authorization, partial)) {
            // iOS keeps it going while the app is suspended; progress and the result come through downloadListener.
            PlatformLogger.i(TAG, "Downloading ${entry.id} in the background session")
            refreshUi()
            return
        }
        startForegroundDownload(entry, url, authorization, partial)
    }

    /** Without the Swift background session: a plain download that stops when iOS suspends the app. */
    private fun startForegroundDownload(entry: LocalModelCatalogEntry, url: NSURL, authorization: String, partial: String) {
        val request = NSMutableURLRequest(uRL = url)
        if (authorization.isNotEmpty()) request.setValue(authorization, forHTTPHeaderField = "Authorization")
        val task = NSURLSession.sharedSession.downloadTaskWithRequest(request) { location, response, error ->
            // The temporary file disappears when this handler returns, so move it here.
            val status = (response as? NSHTTPURLResponse)?.statusCode?.toInt() ?: 0
            val failure: TransferFailure? = when {
                error?.code == NSURL_ERROR_CANCELLED -> TransferFailure.Cancelled
                error != null -> TransferFailure.Stopped(error.localizedDescription)
                location == null || status !in 200..299 -> TransferFailure.Http(status)
                else -> {
                    NSFileManager.defaultManager.removeItemAtPath(partial, null)
                    if (NSFileManager.defaultManager.moveItemAtURL(location, NSURL.fileURLWithPath(partial), null)) null
                    else TransferFailure.NotSaved
                }
            }
            scope.launch { finishDownload(entry, status, failure) }
        }
        downloadTask = task
        task.resume()
        refreshUi()
        downloadJob = scope.launch {
            while (true) {
                delay(500)
                val expected = task.countOfBytesExpectedToReceive
                val received = task.countOfBytesReceived
                val percent = if (expected > 0) (received * 100 / expected).toInt() else null
                IosLocalModelReadiness.progress(entry.id, percent, received, expected)
                IosStatusPresence.downloadProgress(entry.displayName, percent)
                showProgress(entry.displayName, received, expected, percent)
            }
        }
    }

    private fun cancelDownload() {
        val id = downloadingId ?: return
        val task = downloadTask
        if (task != null) task.cancel() else ModelDownloadRegistry.bridge?.cancel(id)
    }

    /**
     * The transfer ended ([transferFailure] null: the whole file is at the .part path): checks the file, installs it,
     * and tells the readiness monitor, the screen and the status (a notification when the app is not in front).
     * Runs on the main thread. A background task keeps the check going for a while after the app leaves the front (or
     * when iOS relaunched it in the background for this download); if iOS still suspends it, the check continues when
     * the app runs again, and if the app is closed during it, [resumeInterruptedDownload] checks the file again.
     */
    private fun finishDownload(entry: LocalModelCatalogEntry, status: Int, transferFailure: TransferFailure?) {
        val destination = pathOf(entry.expectedFilename)
        val partial = "$destination.part"
        downloadGeneration++
        val hold = if (transferFailure == null) IosBackgroundExecution.begin("Model check ${entry.id}") else null
        scope.launch {
            var failure: String? = null
            try {
                downloadJob?.cancel()
                failure = transferFailure?.text()
                if (failure == null) {
                    val verifying = getString(Res.string.i18n_ios_models_verifying, entry.displayName)
                    uiState = uiState.copy(
                        download = LocalModelDownloadUiState(isInFlight = true, message = verifying, progressPercent = 100),
                    )
                    IosLocalModelReadiness.verifying(entry.id)
                    IosStatusPresence.downloadVerifying(entry.displayName)
                    // Hashing a multi-GB file takes a while: off the main thread.
                    failure = withContext(Dispatchers.Default) { IosModelFileCheck.problem(partial, entry) }
                    if (failure == null) {
                        NSFileManager.defaultManager.removeItemAtPath(destination, null)
                        if (!NSFileManager.defaultManager.moveItemAtPath(partial, destination, null)) {
                            failure = getString(Res.string.i18n_ios_models_save_failed)
                        }
                    }
                }
                // A partial file is never kept (a failed or damaged one starts over).
                NSFileManager.defaultManager.removeItemAtPath(partial, null)
                val installed = failure == null
                UsageAnalytics.recorder?.run {
                    when {
                        installed -> succeeded(UsageFeature.MODEL_DOWNLOAD)
                        transferFailure == TransferFailure.Cancelled -> ended(UsageFeature.MODEL_DOWNLOAD, "cancelled")
                        else -> failed(UsageFeature.MODEL_DOWNLOAD, if (transferFailure == null) "damaged" else "download_error")
                    }
                }
                val message = failure ?: getString(Res.string.i18n_ios_models_installed_named, entry.displayName)
                if (downloadingId == entry.id) {
                    downloadTask = null
                    downloadingId = null
                    downloadEntry = null
                    preferences.putString(KEY_PENDING_DOWNLOAD, "")
                    preferences.putString(KEY_PENDING_ENTRY, "")
                }
                PlatformLogger.i(TAG, message)
                if (installed && selectedName == null) preferences.putString(KEY_SELECTED, entry.expectedFilename)
                if (installed) IosLocalModelReadiness.downloadFinished(entry.id, failure = null)
                else IosLocalModelReadiness.downloadFinished(entry.id, failure = message, retryable = status != 401 && status != 403)
                // A download the user cancelled is not news.
                if (transferFailure == TransferFailure.Cancelled) IosStatusPresence.downloadStopped()
                else IosStatusPresence.downloadFinished(entry.displayName, installed)
                uiState = uiState.copy(download = LocalModelDownloadUiState(message = message))
                refreshUi()
            } finally {
                hold?.let { IosBackgroundExecution.end(it, if (failure == null) "model installed" else "model check ended") }
            }
        }
    }

    private fun importModel() {
        val presenter = IosMediaPlatform.topViewController() ?: return
        val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeData), asCopy = true)
        val delegate = ModelPickerDelegate { url ->
            pickerDelegate = null
            val source = url ?: return@ModelPickerDelegate
            val name = source.lastPathComponent ?: return@ModelPickerDelegate
            if (!isModelFile(name)) {
                NSFileManager.defaultManager.removeItemAtURL(source, null)
                refreshUi { getString(Res.string.i18n_ios_models_not_a_model, name) }
                return@ModelPickerDelegate
            }
            NSFileManager.defaultManager.removeItemAtPath(pathOf(name), null)
            val moved = NSFileManager.defaultManager.moveItemAtURL(source, NSURL.fileURLWithPath(pathOf(name)), null)
            if (moved) {
                preferences.putString(KEY_SELECTED, name)
                IosLocalModelReadiness.modelInstalled()
            }
            refreshUi { getString(if (moved) Res.string.i18n_ios_models_imported else Res.string.i18n_ios_models_import_failed, name) }
        }
        pickerDelegate = delegate // UIDocumentPickerViewController holds its delegate weakly.
        picker.delegate = delegate
        presenter.presentViewController(picker, animated = true, completion = null)
    }
}

private class ModelPickerDelegate(
    private val onPicked: (NSURL?) -> Unit,
) : NSObject(), UIDocumentPickerDelegateProtocol {
    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
        onPicked(didPickDocumentsAtURLs.firstOrNull() as? NSURL)
    }

    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) = onPicked(null)
}

/** The catalog fields the file check and the status texts need, kept while a download runs (see KEY_PENDING_ENTRY). */
@Serializable
private data class PendingDownload(
    val id: String,
    val displayName: String,
    val expectedFilename: String,
    val format: String,
    val sha256: String? = null,
    val sizeBytes: Long = 0L,
) {
    fun toEntry() = LocalModelCatalogEntry(
        id = id,
        displayName = displayName,
        family = "",
        format = format,
        sourceUrl = null,
        sourcePageUrl = null,
        expectedFilename = expectedFilename,
        sha256 = sha256,
        sizeBytes = sizeBytes,
        quantization = "",
        contextSizeDefault = 0,
        promptTemplateId = "",
        minRamGb = 0.0,
        minStorageGb = 0.0,
        shortDescription = "",
        tags = emptyList(),
        gatedDownload = false,
        licenseTermsNote = "",
        enabled = true,
    )

    companion object {
        fun from(entry: LocalModelCatalogEntry) =
            PendingDownload(entry.id, entry.displayName, entry.expectedFilename, entry.format, entry.sha256, entry.sizeBytes)
    }
}

@Serializable
private data class StoredGenerationSettings(
    val maxTokens: Int? = null,
    val contextSize: Int? = null,
    val temperature: Double? = null,
    val topK: Int? = null,
    val topP: Double? = null,
    val repetitionPenalty: Double? = null,
    val seed: Int? = null,
) {
    fun toSettings(): LocalGenerationSettings {
        val d = LocalGenerationSettings()
        return LocalGenerationSettings(
            maxTokens ?: d.maxTokens, contextSize ?: d.contextSize, temperature ?: d.temperature,
            topK ?: d.topK, topP ?: d.topP, repetitionPenalty ?: d.repetitionPenalty, seed ?: d.seed,
        )
    }

    companion object {
        fun from(s: LocalGenerationSettings) = StoredGenerationSettings(
            s.maxTokens, s.contextSize, s.temperature, s.topK, s.topP, s.repetitionPenalty, s.seed,
        )
    }
}

/** The shared performance test on the iOS runtimes (Android AndroidLocalModelTestRunner). */
private object IosLocalModelTestRunner : LocalModelTestRunner {
    override fun target(): LocalModelTestTarget? = IosLocalModels.testTarget()

    override suspend fun releaseActiveModel() = Unit

    /** Never called: iPhone targets are baseline runs (no MTP packages on iOS). */
    override suspend fun runComparison(onProgress: (LocalModelBenchmarkProgress) -> Unit) =
        error("The MTP comparison needs Android's LiteRT-LM runtime")

    override suspend fun runBaseline(): LocalModelBaseline = IosLocalModels.runBaselineProbe()

    override fun saveSummary(summary: String) = Unit
}
