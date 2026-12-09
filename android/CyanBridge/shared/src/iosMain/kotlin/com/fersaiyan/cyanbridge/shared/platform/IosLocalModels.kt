package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.settings.LocalizedPromptDefaults
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.Serializable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry
import com.fersaiyan.cyanbridge.shared.ai.ChatMessage
import com.fersaiyan.cyanbridge.shared.ai.RelayChatAiService
import com.fersaiyan.cyanbridge.shared.ai.RelayImageAiService
import com.fersaiyan.cyanbridge.shared.assistant.VisionReplyPolicy
import com.fersaiyan.cyanbridge.shared.localmodels.InstalledModelUiItem
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelCatalogSearchUiState
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelCatalogUiItem
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelDownloadUiState
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelGenerationUiState
import com.fersaiyan.cyanbridge.shared.localmodels.LocalCacheBackend
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelOptionField
import com.fersaiyan.cyanbridge.shared.localmodels.LocalPromptCache
import com.fersaiyan.cyanbridge.shared.localmodels.PromptCacheMode
import com.fersaiyan.cyanbridge.shared.localmodels.PromptCacheRequest
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelTextField
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsAction
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsConfigureUiState
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsSection
import com.fersaiyan.cyanbridge.shared.localmodels.RemoteInferenceUiState
import com.fersaiyan.cyanbridge.shared.localmodels.withDraftEdit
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
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionDownloadTask
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.setValue
import platform.Foundation.NSUserDomainMask
import platform.Foundation.downloadTaskWithRequest
import platform.UIKit.UIAlertAction
import platform.UIKit.UIAlertActionStyleCancel
import platform.UIKit.UIAlertActionStyleDestructive
import platform.UIKit.UIAlertController
import platform.UIKit.UIAlertControllerStyleAlert
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIDevice
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTTypeData
import platform.darwin.NSObject
import kotlin.time.TimeSource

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
    private const val USER_CANCELLED_MESSAGE = "Download cancelled."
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

    private val useGpu: Boolean
        get() = (benchUseGpu ?: preferences.getBoolean(KEY_USE_GPU, true)) && bridge?.gpuAvailable() == true

    /** `-pipelineBench -forceGpu` / `-forceCpu` ([IosPromptCacheBench]) override the saved backend; null: the setting. */
    internal var benchUseGpu: Boolean? = null

    /** A stock prompt (any language, or the old brief one) follows the app language; edits are kept. */
    private val systemPrompt: String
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
        if (downloadsAttached) return
        val bridge = ModelDownloadRegistry.bridge ?: return
        downloadsAttached = true
        bridge.attach(downloadListener)
    }

    private val downloadListener = object : ModelDownloadListener {
        override fun onProgress(modelId: String, received: Long, expected: Long) {
            if (downloadingId != modelId && !reattach(modelId)) return
            val name = downloadEntry?.displayName ?: modelId
            val percent = if (expected > 0) (received * 100 / expected).toInt().coerceIn(0, 100) else null
            IosLocalModelReadiness.progress(modelId, percent)
            IosStatusPresence.downloadProgress(name, percent)
            uiState = uiState.copy(
                download = LocalModelDownloadUiState(
                    isInFlight = true,
                    message = "Downloading $name: ${formatSize(received)}" + if (expected > 0) " of ${formatSize(expected)}" else "",
                    progressPercent = percent,
                ),
            )
        }

        override fun onFinished(modelId: String, httpStatus: Int, errorMessage: String, saved: Boolean, interrupted: Boolean) {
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
                errorMessage == SWIFT_CANCELLED_MESSAGE -> USER_CANCELLED_MESSAGE
                errorMessage.isNotEmpty() -> "Download stopped: $errorMessage"
                httpStatus !in 200..299 ->
                    if (httpStatus == 401 || httpStatus == 403) "Download refused (HTTP $httpStatus). Accept the license and check the token."
                    else "Download failed (HTTP $httpStatus)."
                !saved -> "Could not save the model file."
                else -> null
            }
            finishDownload(entry, httpStatus, failure)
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
        if (downloadingId == entry.id) {
            downloadingId = null
            downloadEntry = null
        }
        // KEY_PENDING_DOWNLOAD stays: hasInterruptedDownload is true, and resumeInterruptedDownload restarts it.
        preferences.putString(KEY_PENDING_DOWNLOAD, entry.id)
        IosLocalModelReadiness.downloadInterrupted(entry.id)
        IosStatusPresence.downloadStopped()
        uiState = uiState.copy(download = LocalModelDownloadUiState(message = "${entry.displayName}: the download stopped. Tap Download to continue."))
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
     * - a GPU model answers through the relay for that turn (switching to the CPU would mean
     *   reloading a multi-GB model in the ~30 s of background time, with jetsam risk);
     * - a CPU model (Settings ▸ Local ▸ CPU) runs on the iPhone as usual;
     * - a GPU run that is in flight when the app leaves the foreground is stopped at once and
     *   the relay answers instead, so a turn never waits on the GPU;
     * - an on-device failure in the background also falls back to the relay.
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
            PlatformLogger.w(BACKGROUND_TAG, "On-device GPU run stopped because the app left the foreground; the relay answers this turn")
            relayFallback(messages, image, onToken)
        } catch (error: Throwable) {
            if (!IosBackgroundExecution.isInBackground) throw error
            PlatformLogger.w(
                BACKGROUND_TAG,
                "On-device model failed in the background (${error.message}); the relay answers this turn (${IosBackgroundExecution.describe()})",
            )
            relayFallback(messages, image, onToken)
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
        val reply = runtime.awaitGenerate(messagesJson, systemPrompt, settings, imagePath, cache, onToken).getOrThrow()
        logCache(runtime, cache)
        refreshUi()
        stripReasoning(reply).ifBlank { error("The model returned an empty reply") }
    }

    /** Loads the selected model ahead of time (while the user is still asking). */
    suspend fun preload() {
        if (!isActive) return
        if (backgroundGpuBlocked("preload")) return
        runCatching { runMutex.withLock { ensureLoaded() } }
            .onFailure { PlatformLogger.w(TAG, "Preload failed: ${it.message}") }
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
        check(!backgroundGpuBlocked("spoken question")) { "The on-device GPU model cannot run while CyanBridge is in the background" }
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
                        if (audioPath != null) {
                            runtime.awaitGenerateWithAudio(messagesJson, systemPrompt, settings, imagePath.orEmpty(), imageNote.orEmpty(), audioPath, cache, onToken)
                        } else {
                            runtime.awaitGenerate(messagesJson, systemPrompt, settings, imagePath.orEmpty(), cache, onToken)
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
                throw IllegalStateException("The on-device model stopped: CyanBridge left the foreground")
            }.getOrThrow()
            logCache(runtime, cache)
            refreshUi()
            stripReasoning(reply)
        }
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
        if (!IosBackgroundExecution.isInBackground || !useGpu) return false
        PlatformLogger.i(
            BACKGROUND_TAG,
            "On-device model ($selectedName) is set to the GPU, which iOS does not allow in the background: " +
                "${if (what == "preload") "preload skipped" else "the relay answers this $what"} (${IosBackgroundExecution.describe()})",
        )
        return true
    }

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
     * Answers one turn with the relay. The reply also goes through [onToken] so it is spoken even
     * when an interrupted local run already streamed part of an answer. Relay errors come back as
     * "Error: …", which callers treat as a failed answer (never spoken).
     */
    private suspend fun relayFallback(messages: List<ChatMessage>, image: ByteArray?, onToken: (String) -> Unit): String {
        // TODO(2.6.x, owner 2026-12-08): for now a user without Pro spends one of the day's free cloud questions here
        //  (IosFreeCloud, 10 a day). We are studying smarter ways to answer on the iPhone while the app is in the
        //  background: the same model on the CPU, a smaller CPU model kept for background turns, or other tricks.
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
        return reply
    }

    private suspend fun ensureLoaded(): LocalModelBridge {
        val runtime = bridge ?: error("On-device runtimes are not available in this build")
        val name = selectedName ?: error("No on-device model selected")
        val path = pathOf(name)
        val contextSize = generationSettings.contextSize
        if (loadedPath != path || loadedOnGpu != useGpu || loadedContextSize != contextSize) {
            refreshUi("Loading $name…")
            runtime.awaitLoad(path, useGpu, contextSize).getOrElse {
                loadedPath = null
                refreshUi()
                throw it
            }
            loadedPath = path
            loadedOnGpu = useGpu
            loadedContextSize = contextSize
            PlatformLogger.i(TAG, "Loaded $name (gpu=${runtime.loadedModelOnGpu()}, asked gpu=$useGpu, context=$contextSize, audio input=${runtime.loadedModelHearsAudio()}): ${runtime.loadedModelNote()}")
        }
        return runtime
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

    fun open() {
        uiState = buildState(remote = IosRemoteModelSettings.savedDraft())
        isOpen = true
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
                status = if (trimmed.isNotEmpty() && trimmed.length < 2) "Type at least 2 letters to search Hugging Face." else "",
            ),
        )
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
            if (uiState.catalogSearch?.query?.trim() != trimmed) return@launch
            uiState = uiState.copy(
                catalogSearch = LocalModelCatalogSearchUiState(
                    query = uiState.catalogSearch?.query ?: query,
                    status = found.exceptionOrNull()?.let { "Search failed: ${it.message}" }
                        ?: if (results.isEmpty()) "No GGUF or LiteRT-LM model found for \"$trimmed\"." else
                            "${results.size} models. Each uses its recommended file (Q4_K_M when available).",
                    results = results.map(::catalogItem),
                ),
            )
        }
    }

    fun handle(action: LocalModelsAction) {
        when (action) {
            LocalModelsAction.Back, LocalModelsAction.DiscardChangesAndBack -> isOpen = false
            LocalModelsAction.Refresh -> refreshUi()
            LocalModelsAction.ImportModel -> importModel()
            is LocalModelsAction.SelectInstalledModel -> {
                preferences.putString(KEY_SELECTED, action.id)
                refreshUi()
            }
            LocalModelsAction.ShowSelectedModelInfo -> showSelectedModelInfo()
            LocalModelsAction.UnloadSelectedModel -> unload("Model unloaded. It loads again on the next question.")
            LocalModelsAction.RemoveSelectedModel -> selectedName?.let(::confirmDelete)
            is LocalModelsAction.DownloadCatalogModel -> download(action.id)
            is LocalModelsAction.ShowCatalogModelInfo -> findEntry(action.id)?.let(::showCatalogInfo)
            LocalModelsAction.CancelDownload -> cancelDownload()
            LocalModelsAction.RunWarmup -> runWarmup()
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
                setRemoteStatus("Testing ${draft.baseUrl.trim()}…")
                scope.launch { setRemoteStatus(IosRemoteOpenAiClient.healthCheck(draft.baseUrl, draft.apiKey)) }
            }
            LocalModelsAction.SaveRemoteServer -> {
                val status = IosRemoteModelSettings.save(uiState.remoteServer)
                uiState = buildState(remote = uiState.remoteServer.copy(status = status))
                    .copy(hasUnsavedChanges = false)
            }
            else -> Unit
        }
    }

    private fun setRemoteStatus(status: String) {
        uiState = uiState.copy(remoteServer = uiState.remoteServer.copy(status = status))
    }

    private fun refreshUi(warmup: String? = null) {
        scope.launch {
            val current = uiState
            uiState = buildState(remote = current.remoteServer).copy(
                catalogExpanded = current.catalogExpanded,
                remoteServerExpanded = current.remoteServerExpanded,
                download = current.download,
                hasUnsavedChanges = current.hasUnsavedChanges,
                warmupResult = warmup ?: current.warmupResult,
                catalogSearch = current.catalogSearch?.let { search ->
                    search.copy(results = search.results.mapNotNull { searchResults[it.id] }.map(::catalogItem))
                },
                catalog = filteredCatalog(current.catalogSearch?.query.orEmpty()),
                generationSettingsExpanded = current.generationSettingsExpanded,
                generation = current.generation.copy(
                    computeBackendOptions = backendOptions(),
                    computeBackendIndex = if (useGpu) 0 else backendOptions().lastIndex,
                    computeBackendNote = backendNote(),
                ),
            )
        }
    }

    private fun backendOptions(): List<String> =
        if (bridge?.gpuAvailable() == true) listOf("GPU (Metal)", "CPU") else listOf("CPU")

    private fun backendNote(): String =
        if (bridge?.gpuAvailable() == true) "GPU is faster; switch to CPU if a model fails to load."
        else "The simulator runs models on the CPU only."

    private fun buildState(remote: RemoteInferenceUiState): LocalModelsConfigureUiState {
        val files = installedFiles()
        val selected = selectedName
        val loaded = selected != null && loadedPath == pathOf(selected)
        return LocalModelsConfigureUiState(
            engineStatus = if (bridge != null) "Runtimes: llama.cpp (.gguf) + LiteRT-LM (.litertlm)"
            else "On-device runtimes are not available in this build",
            deviceSummary = "${UIDevice.currentDevice.model} · ${IosDeviceCapability.format(IosDeviceCapability.ramGb, 0)} GB RAM" +
                if (IosDeviceCapability.isSimulator) " (simulated Pro Max)" else "",
            selectedModelStatus = when {
                selected == null -> "Status: no model selected — chats use the relay or remote server."
                IosRemoteModelSettings.isActive -> "Status: $selected is selected, but the remote server is on and takes priority."
                loaded -> "Status: $selected loaded on ${if (loadedOnGpu) "GPU" else "CPU"}. Chats run on this iPhone."
                else -> "Status: $selected selected. It loads on the first question."
            },
            emptyStateMessage = "No model yet. Download a test model below or import a .gguf / .litertlm file from Files.",
            installedModels = files.map { InstalledModelUiItem(it, "$it (${formatSize(sizeOf(it))})") },
            selectedInstalledModelId = selected,
            catalog = filteredCatalog(""),
            catalogSearch = LocalModelCatalogSearchUiState(),
            catalogExpanded = files.isEmpty(),
            remoteServerExpanded = remote.enabled,
            generation = LocalModelGenerationUiState(
                computeBackendOptions = backendOptions(),
                computeBackendIndex = if (useGpu) 0 else backendOptions().lastIndex,
                computeBackendNote = backendNote(),
                systemPrompt = systemPrompt,
                huggingFaceToken = huggingFaceToken,
            ).withSettings(generationSettings),
            remoteServer = remote,
        )
    }

    /** Validates the Assistant behavior + Advanced options drafts like Android's saveGenerationSettings. */
    private fun saveGenerationSettings() {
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
            warmupResult = "Settings saved. Context changes apply when the model reloads.",
        )
        PlatformLogger.i(TAG, "Generation settings saved: $parsed")
    }

    private fun LocalModelGenerationUiState.withSettings(settings: LocalGenerationSettings) = copy(
        temperature = settings.temperature.toString(),
        topP = settings.topP.toString(),
        topK = settings.topK.toString(),
        maxTokens = settings.maxTokens.toString(),
        repetitionPenalty = settings.repetitionPenalty.toString(),
        contextSize = settings.contextSize.toString(),
        seed = settings.seed.toString(),
    )

    private fun filteredCatalog(query: String): List<LocalModelCatalogUiItem> =
        IosModelCatalog.curated.filter { query.isBlank() || IosModelCatalog.matches(it, query) }.map(::catalogItem)

    /** Mirrors Android's catalog rows: quantization • size • description, and the device check as status. */
    private fun catalogItem(entry: LocalModelCatalogEntry): LocalModelCatalogUiItem {
        val installed = entry.expectedFilename in installedFiles()
        val assessment = IosDeviceCapability.assess(entry)
        val runtime = if (entry.format == "litertlm") "LiteRT-LM" else "llama.cpp"
        return LocalModelCatalogUiItem(
            id = entry.id,
            title = entry.displayName,
            details = "${entry.quantization} • ${formatSize(entry.sizeBytes)} • $runtime • ${entry.shortDescription}",
            status = when {
                installed -> "Ready"
                !assessment.supported -> assessment.blockers.joinToString(" ")
                entry.gatedDownload && huggingFaceToken.isBlank() ->
                    "Gated: accept the license on Hugging Face and add a token below."
                else -> assessment.warnings.joinToString(" ").ifBlank { "Compatible with this device" }
            },
            downloadLabel = when {
                downloadingId == entry.id -> "Downloading…"
                installed -> "Installed"
                !assessment.supported -> "Download anyway"
                else -> "Download"
            },
            canDownload = !installed && downloadingId == null && entry.sourceUrl != null,
        )
    }

    private fun showCatalogInfo(entry: LocalModelCatalogEntry) {
        val assessment = IosDeviceCapability.assess(entry)
        val message = buildString {
            appendLine(entry.shortDescription)
            appendLine()
            appendLine("File: ${entry.expectedFilename}")
            appendLine("Size: ${formatSize(entry.sizeBytes)} · ${entry.quantization}")
            appendLine("Needs: ${IosDeviceCapability.format(entry.minRamGb, 1)} GB RAM · this iPhone: ${IosDeviceCapability.format(IosDeviceCapability.ramGb, 1)} GB")
            assessment.blockers.forEach { appendLine("⚠️ $it") }
            assessment.warnings.forEach { appendLine("• $it") }
            appendLine(entry.licenseTermsNote)
            append(entry.sourcePageUrl ?: entry.sourceUrl.orEmpty())
        }
        val link = entry.sourcePageUrl ?: entry.sourceUrl.orEmpty()
        IosMediaPlatform.showCopyAlert(entry.displayName, message, "Copy link", link)
    }

    private fun formatSize(bytes: Long): String =
        if (bytes >= 1_000_000_000) "${IosDeviceCapability.format(bytes / 1_000_000_000.0, 2)} GB" else "${bytes / 1_000_000} MB"

    // ── Actions ──

    /** The selected model's file, for the `-cacheBench` measurement ([IosPromptCacheBench]); null without one. */
    internal fun selectedModelPath(): String? = selectedName?.let(::pathOf)

    /** The bench unloaded the model: the next question loads it again. */
    internal fun forgetLoadedModel() {
        loadedPath = null
    }

    private fun unload(message: String) {
        bridge?.unload()
        loadedPath = null
        refreshUi(message)
    }

    private fun runWarmup() {
        if (selectedName == null) return
        uiState = uiState.copy(warmupResult = "Running a test prompt…")
        scope.launch {
            val started = TimeSource.Monotonic.markNow()
            var pieces = 0
            val result = runCatching {
                chat(listOf(ChatMessage("user", "Say hello and tell me what you are in one short sentence."))) { pieces++ }
            }
            val seconds = started.elapsedNow().inWholeMilliseconds / 1000.0
            val message = result.fold(
                onSuccess = { "Reply in ${(seconds * 10).toInt() / 10.0}s (~${if (seconds > 0) (pieces / seconds).toInt() else 0} tokens/s):\n$it" },
                onFailure = { "Test failed: ${it.message}" },
            )
            PlatformLogger.i(TAG, message.lineSequence().first())
            uiState = uiState.copy(warmupResult = message)
            refreshUi()
        }
    }

    private fun showSelectedModelInfo() {
        val name = selectedName ?: return
        val presenter = IosMediaPlatform.topViewController() ?: return
        val runtime = if (name.endsWith(".gguf", ignoreCase = true)) "llama.cpp" else "LiteRT-LM"
        val alert = UIAlertController.alertControllerWithTitle(
            name,
            "Runtime: $runtime\nSize: ${formatSize(sizeOf(name))}\nContext: ${generationSettings.contextSize} tokens",
            UIAlertControllerStyleAlert,
        )
        alert.addAction(UIAlertAction.actionWithTitle("Delete model", UIAlertActionStyleDestructive) { _ -> confirmDelete(name) })
        alert.addAction(UIAlertAction.actionWithTitle("OK", UIAlertActionStyleCancel, handler = null))
        presenter.presentViewController(alert, animated = true, completion = null)
    }

    private fun confirmDelete(name: String) {
        scope.launch {
            if (!IosMediaPlatform.confirm("Delete $name?", "The file is removed from this iPhone.", "Delete", "Cancel")) return@launch
            if (loadedPath == pathOf(name)) unload("")
            NSFileManager.defaultManager.removeItemAtPath(pathOf(name), null)
            if (preferences.getString(KEY_SELECTED, "") == name) preferences.putString(KEY_SELECTED, "")
            refreshUi("Deleted $name.")
        }
    }

    private fun setDownload(state: LocalModelDownloadUiState) {
        scope.launch { uiState = uiState.copy(download = state) }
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

    /** Same gate as Android's requestDownload: blockers and warnings are shown before starting. */
    private fun download(id: String) {
        val entry = findEntry(id) ?: return
        if (downloadingId != null) return
        val token = huggingFaceToken
        if (entry.gatedDownload && token.isBlank()) {
            refreshUi("${entry.displayName} is gated: accept its license on Hugging Face, then add your token in Curated models.")
            return
        }
        val assessment = IosDeviceCapability.assess(entry)
        val problems = assessment.blockers + assessment.warnings
        if (problems.isEmpty()) {
            startDownload(entry, token)
            return
        }
        scope.launch {
            val proceed = IosMediaPlatform.confirm(
                title = "Device warning",
                message = problems.joinToString("\n\n") +
                    if (!assessment.supported) "\n\niOS may close CyanBridge while loading this model." else "",
                confirmTitle = if (assessment.supported) "Continue" else "Download anyway",
                cancelTitle = "Cancel",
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
        setDownload(LocalModelDownloadUiState(isInFlight = true, message = "Downloading ${entry.displayName}…", progressPercent = 0))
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
            val failure: String? = when {
                error?.code == NSURL_ERROR_CANCELLED -> USER_CANCELLED_MESSAGE
                error != null -> "Download stopped: ${error.localizedDescription}"
                location == null || status !in 200..299 ->
                    if (status == 401 || status == 403) "Download refused (HTTP $status). Accept the license and check the token."
                    else "Download failed (HTTP $status)."
                else -> {
                    NSFileManager.defaultManager.removeItemAtPath(partial, null)
                    if (NSFileManager.defaultManager.moveItemAtURL(location, NSURL.fileURLWithPath(partial), null)) null
                    else "Could not save the model file."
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
                IosLocalModelReadiness.progress(entry.id, percent)
                IosStatusPresence.downloadProgress(entry.displayName, percent)
                uiState = uiState.copy(
                    download = LocalModelDownloadUiState(
                        isInFlight = true,
                        message = "Downloading ${entry.displayName}: ${formatSize(received)}" +
                            if (expected > 0) " of ${formatSize(expected)}" else "",
                        progressPercent = percent,
                    ),
                )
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
    private fun finishDownload(entry: LocalModelCatalogEntry, status: Int, transferFailure: String?) {
        val destination = pathOf(entry.expectedFilename)
        val partial = "$destination.part"
        val hold = if (transferFailure == null) IosBackgroundExecution.begin("Model check ${entry.id}") else null
        scope.launch {
            var failure = transferFailure
            try {
                downloadJob?.cancel()
                if (failure == null) {
                    uiState = uiState.copy(
                        download = LocalModelDownloadUiState(isInFlight = true, message = "Verifying ${entry.displayName}…", progressPercent = 100),
                    )
                    IosLocalModelReadiness.verifying(entry.id)
                    IosStatusPresence.downloadVerifying(entry.displayName)
                    // Hashing a multi-GB file takes a while: off the main thread.
                    failure = withContext(Dispatchers.Default) { IosModelFileCheck.problem(partial, entry) }
                    if (failure == null) {
                        NSFileManager.defaultManager.removeItemAtPath(destination, null)
                        if (!NSFileManager.defaultManager.moveItemAtPath(partial, destination, null)) failure = "Could not save the model file."
                    }
                }
                // A partial file is never kept (a failed or damaged one starts over).
                NSFileManager.defaultManager.removeItemAtPath(partial, null)
                val installed = failure == null
                val message = failure ?: "${entry.displayName} installed."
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
                if (failure == USER_CANCELLED_MESSAGE) IosStatusPresence.downloadStopped()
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
                refreshUi("$name is not a model. Pick a .gguf (llama.cpp) or .litertlm (LiteRT-LM) file.")
                return@ModelPickerDelegate
            }
            NSFileManager.defaultManager.removeItemAtPath(pathOf(name), null)
            val moved = NSFileManager.defaultManager.moveItemAtURL(source, NSURL.fileURLWithPath(pathOf(name)), null)
            if (moved) {
                preferences.putString(KEY_SELECTED, name)
                IosLocalModelReadiness.modelInstalled()
            }
            refreshUi(if (moved) "Imported $name." else "Could not import $name.")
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
