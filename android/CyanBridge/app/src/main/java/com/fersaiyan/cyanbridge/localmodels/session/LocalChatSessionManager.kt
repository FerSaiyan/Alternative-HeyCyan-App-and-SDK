package com.fersaiyan.cyanbridge.localmodels.session

import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticLevel
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.ai.decision.DecisionCandidate
import com.fersaiyan.cyanbridge.ai.decision.LocalDecision
import com.fersaiyan.cyanbridge.ai.decision.NextTokenDecisionRuntime
import com.fersaiyan.cyanbridge.ai.decision.SharedGemmaDecisionEngine
import com.fersaiyan.cyanbridge.localmodels.engine.SharedGemmaInferenceEngine
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.NpuModelFallback
import com.fersaiyan.cyanbridge.shared.prefs.edit
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService
import com.fersaiyan.cyanbridge.localmodels.device.ModelLoadStorage
import com.fersaiyan.cyanbridge.localmodels.engine.EngineLoadConfig
import com.fersaiyan.cyanbridge.localmodels.engine.GenerationConfig
import com.fersaiyan.cyanbridge.localmodels.engine.GenerationResult
import com.fersaiyan.cyanbridge.localmodels.engine.DecideOnceRequest
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtCacheFiles
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtLocalInferenceEngine
import com.fersaiyan.cyanbridge.localmodels.engine.SessionTurn
import com.fersaiyan.cyanbridge.localmodels.engine.SessionUnavailableException
import com.fersaiyan.cyanbridge.localmodels.engine.LlamaCppLocalInferenceEngine
import com.fersaiyan.cyanbridge.localmodels.engine.LocalInferenceEngine
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalGenerationSettings
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelRuntime
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority
import com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

sealed class LocalSessionState {
    data object Idle : LocalSessionState()
    data object ModelNotLoaded : LocalSessionState()
    data class Loading(val modelId: String) : LocalSessionState()
    data class Ready(val modelId: String) : LocalSessionState()
    data class Generating(val modelId: String, val requestId: String) : LocalSessionState()
    data class Error(val message: String) : LocalSessionState()
}

data class LocalSessionSnapshot(
    val state: LocalSessionState,
    val loadedModelId: String?,
    val loadedModelPath: String?,
    val activeRequestId: String?,
    val activeBackend: LocalComputeBackend?,
    val gpuFallbackMessage: String?,
)

data class LocalModelLoadDetails(
    val activeBackend: LocalComputeBackend,
    val activeGpuLayers: Int,
    val fallbackReason: String?,
)

data class LocalWarmupProbeResult(
    val promptTokens: Int,
    val generatedTokens: Int,
    val elapsedMs: Long,
    val backend: LocalComputeBackend,
    val fallbackReason: String?,
    /** Request to first streamed token; null when nothing streamed or no generation ran. */
    val firstTokenMs: Long? = null,
) {
    val totalTokens: Int get() = (promptTokens + generatedTokens).coerceAtLeast(1)
}

object LocalChatSessionManager {
    private const val APPROX_CHARS_PER_TOKEN = 4
    private const val TOKEN_GUARD_SAFETY_MARGIN = 1

    private val mutex = Mutex()
    private val generationMutex = Mutex()

    @Volatile private var engine: LocalInferenceEngine? = null
    @Volatile private var loadedModelId: String? = null
    @Volatile private var loadedModelPath: String? = null
    private var loadedConfig: EngineLoadConfig? = null
    @Volatile private var activeBackend: LocalComputeBackend? = null
    private var activeGpuLayers: Int = 0
    private var gpuFallbackMessage: String? = null
    @Volatile private var activeRequestId: String? = null
    /** The caller's own id for the running request ([LocalRequestTag]); null when it set none. */
    @Volatile private var activeRequestTag: String? = null
    /** The request [cancelTaggedGeneration] stopped: it ends as cancelled, whatever the engine returned. */
    @Volatile private var tagCancelledRequestId: String? = null
    private var pendingHighPriorityRequests: Int = 0
    private var activeRequestPriority: LocalModelRequestPriority? = null
    /** The running request is a queued background job ([YieldToUserRequests]): chat requests stop it too. */
    private var activeRequestYields: Boolean = false
    private var lastGenerationCappedByMaxTokens: Boolean = false
    @Volatile private var state: LocalSessionState = LocalSessionState.ModelNotLoaded
    private val loadRequests = java.util.concurrent.atomic.AtomicInteger()

    /** What the loaded model was loaded with, so a GPU load whose first answer fails can be reloaded on the CPU. */
    private class LoadRequest(
        val context: Context,
        val model: InstalledLocalModel,
        val catalogEntry: LocalModelCatalogEntry?,
        val settings: LocalGenerationSettings,
    )
    @Volatile private var lastLoad: LoadRequest? = null

    /** The loaded model has answered at least once (see [GpuInferenceFallback]). */
    @Volatile private var answeredSinceLoad = false

    /** Counts [ensureModelLoaded] calls (counted before they wait for the lock), so a background preparation can
     * tell whether anyone else asked for a model while it held one loaded. */
    fun loadRequestCount(): Int = loadRequests.get()

    /** A generation is running (read without the lock; Walking Aid backs off on the GPU meanwhile). */
    fun isGenerating(): Boolean = activeRequestId != null

    /** A model load is running (read without the lock; model residency does not unload meanwhile). */
    fun isLoading(): Boolean = state is LocalSessionState.Loading

    /** The processor the loaded model runs on (read without the lock), or null when none is loaded. */
    fun loadedBackend(): LocalComputeBackend? = if (hasLoadedModel()) activeBackend else null

    /** Model residency: called after every successful load (any caller), on the loading thread. */
    @Volatile var modelLoadedListener: (() -> Unit)? = null

    /** The processor a running generation uses (read without the lock), or null when nothing is generating. */
    fun generatingBackend(): LocalComputeBackend? = if (activeRequestId != null) activeBackend else null

    /**
     * A model is loaded now (read without the lock): callers that must not trigger a multi-GB load check this.
     * [unload] keeps the engine object for the next load, so this asks the engine (and the session's own record)
     * instead of checking whether an engine object exists; that check stayed true after every unload.
     */
    fun hasLoadedModel(): Boolean = loadedModelId != null && engine?.isModelLoaded() == true

    /** The loaded model's file (read without the lock), or null when none is loaded. */
    fun loadedModelPathNow(): String? = loadedModelPath?.takeIf { hasLoadedModel() }

    /** SystemClock.elapsedRealtime() of the last load request or generation start/end (model residency idle timer). */
    @Volatile var lastUseElapsedMs: Long = 0L
        private set

    private fun touch() { lastUseElapsedMs = android.os.SystemClock.elapsedRealtime() }

    /**
     * SystemClock.elapsedRealtime() of the last sign of a glasses question (0: none): a photo signal (LocalVision), the
     * photo prefill, a QUESTION request starting or ending. Model residency releases and unloads nothing for
     * ResidencyTimeouts.QUESTION_GRACE_MS after it (a question's steps leave gaps with no request running).
     */
    @Volatile var lastQuestionActivityMs: Long = 0L
        private set

    /** A glasses question is under way (photo button, `[camera]`, question start): see [lastQuestionActivityMs]. */
    fun noteQuestionActivity() { lastQuestionActivityMs = android.os.SystemClock.elapsedRealtime() }

    /** A photo question's prepared first part waits for its question (read without the lock). */
    fun preparedPartHeld(): Boolean = (engine as? LiteRtLocalInferenceEngine)?.preparedPartHeld() == true

    /**
     * Model residency's unload: skipped (false) when a glasses question showed a sign within [graceMs] or holds a
     * prepared photo part, checked again once no request runs (the decision may have waited for one).
     */
    suspend fun unloadUnlessQuestion(graceMs: Long): Boolean {
        fun inQuestion(): Boolean {
            val last = lastQuestionActivityMs
            return preparedPartHeld() || (last != 0L && android.os.SystemClock.elapsedRealtime() - last < graceMs)
        }
        if (inQuestion()) return false
        try {
            generationMutex.withLock { mutex.withLock {
                if (inQuestion()) return false
                unloadHeldLocked()
            } }
        } finally { runCatching { modelUnloadedListener?.invoke() } }
        return true
    }

    /** Model residency: the loaded LiteRT engine holds a primed spare / clone root (read without the lock). */
    fun promptCachesHeld(): Boolean = (engine as? LiteRtLocalInferenceEngine)?.promptCachesHeld() == true

    /** The glasses questions' primed system turn (current decision key) is held by the loaded LiteRT engine. */
    fun decisionCacheHeld(): Boolean = (engine as? LiteRtLocalInferenceEngine)?.decisionCacheHeld() == true

    /** Hybrid vision (LocalVision): makes the loaded engine's vision encoder ready; false when there is none to load. */
    suspend fun ensureVision(): Boolean = (mutex.withLock { engine } as? LiteRtLocalInferenceEngine)?.ensureVision() == true

    /** Hybrid vision: releases only the vision encoder, keeping the text model (patched runtime only). */
    suspend fun releaseVision(): Boolean = (mutex.withLock { engine } as? LiteRtLocalInferenceEngine)?.releaseVision() == true

    /** The loaded engine holds a vision encoder it can release on its own (read without the lock). */
    fun visionReleasable(): Boolean = (engine as? LiteRtLocalInferenceEngine)?.visionReleasable() == true

    /** Since the loaded engine last encoded a photo (or since it was loaded), for the vision idle release. */
    fun visionIdleMs(): Long {
        val last = (engine as? LiteRtLocalInferenceEngine)?.lastVisionUseMs?.takeIf { it > 0 } ?: lastUseElapsedMs
        return if (last == 0L) Long.MAX_VALUE else android.os.SystemClock.elapsedRealtime() - last
    }

    /** Model residency: closes the primed prompt caches and keeps the model loaded (LiteRT only). */
    suspend fun releasePromptCaches(): Boolean {
        val llm = mutex.withLock { engine } as? LiteRtLocalInferenceEngine ?: return false
        return llm.releasePromptCaches()
    }

    /** One line for support reports; reads without the lock, so it never waits on a running generation. */
    fun diagnosticsSummary(): String {
        val model = loadedModelPath?.substringAfterLast('/') ?: return "no model loaded (${state::class.simpleName})"
        return "$model on ${activeBackend ?: "?"}, gpu_layers=$activeGpuLayers, state=${state::class.simpleName}" +
            (gpuFallbackMessage?.let { ", fallback: $it" } ?: "")
    }

    suspend fun snapshot(): LocalSessionSnapshot = mutex.withLock {
        LocalSessionSnapshot(
            state = state,
            loadedModelId = loadedModelId,
            loadedModelPath = loadedModelPath,
            activeRequestId = activeRequestId,
            activeBackend = activeBackend,
            gpuFallbackMessage = gpuFallbackMessage,
        )
    }

    /**
     * Loads [model] (unless it is already loaded with these settings). An NPU-only package whose GPU copy is installed
     * ([LocalModelCatalogEntry.gpuBackupId]) hands over to that copy when it cannot start on this phone's NPU, or
     * killed the app while opening, and keeps doing so until the next app version.
     */
    suspend fun ensureModelLoaded(
        context: Context,
        model: InstalledLocalModel,
        catalogEntry: LocalModelCatalogEntry?,
        settings: LocalGenerationSettings,
    ): LocalModelLoadDetails {
        // The oral-lesion bench's own Gemma holds the memory: never load the regular model next to it.
        ExclusiveModelHold.holder?.let { throw ModelHeldException(ExclusiveModelHold.message(it)) }
        touch()
        val backup = catalogEntry?.takeIf { it.npuOnly }?.gpuBackupId
            ?.let { LocalModelStorageRepository.findByCatalogId(context, it) }
            ?.takeIf { File(it.absolutePath).exists() }
            ?: return loadModel(context, model, catalogEntry, settings)
        // Already running (the usual case, once per question): no crash bookkeeping needed.
        if (loadedModelId == model.id && loadedModelPath == model.absolutePath) return loadModel(context, model, catalogEntry, settings)
        NpuModelFallback.openingModel[context]?.let { marker ->
            val (id, pid) = marker.substringBeforeLast('@') to marker.substringAfterLast('@').toIntOrNull()
            if (pid != android.os.Process.myPid()) {
                // Set by a process that died while opening this NPU package (e.g. the low-memory killer).
                Log.w(TAG, "NPU package $id did not finish opening last time")
                NpuModelFallback.edit(context, commit = true) {
                    this[NpuModelFallback.openingModel] = null
                    this[NpuModelFallback.brokenModel] = "$id@${BuildConfig.VERSION_CODE}"
                }
            }
        }
        if (NpuModelFallback.brokenModel[context] != "${model.id}@${BuildConfig.VERSION_CODE}") {
            NpuModelFallback.edit(context, commit = true) {
                this[NpuModelFallback.openingModel] = "${model.id}@${android.os.Process.myPid()}"
            }
            try {
                return loadModel(context, model, catalogEntry, settings)
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                Log.w(TAG, "NPU package ${model.displayName} failed; using ${backup.displayName} until the next app version", err)
                NpuModelFallback.brokenModel[context] = "${model.id}@${BuildConfig.VERSION_CODE}"
                DiagnosticEvents.record(
                    DiagnosticLevel.WARN, DiagnosticSubsystem.MODEL, "npu model fell back to its gpu copy",
                    mapOf("model" to model.displayName, "backup" to backup.displayName, "error" to (err.message ?: err.javaClass.simpleName)),
                )
            } finally {
                NpuModelFallback.edit(context, commit = true) { this[NpuModelFallback.openingModel] = null }
            }
        }
        val backupSettings = LocalModelSettingsRepository.getForModel(context, backup.id).let {
            if (it.computeBackend == LocalComputeBackend.NPU_EXPERIMENTAL) it.copy(computeBackend = LocalComputeBackend.GPU) else it
        }
        return loadModel(context, backup, LocalModelCatalogRepository.findById(backup.catalogId), backupSettings)
    }

    private suspend fun loadModel(
        context: Context,
        model: InstalledLocalModel,
        catalogEntry: LocalModelCatalogEntry?,
        requestedSettings: LocalGenerationSettings,
    ): LocalModelLoadDetails {
        loadRequests.incrementAndGet()
        val settings = effectiveSettings(context, model, requestedSettings)
        return generationMutex.withLock { mutex.withLock {
            Log.i(
                TAG,
                "ensureModelLoaded model=${model.displayName} runtime=${settings.modelRuntime} backend=${settings.computeBackend} context=${settings.contextSize} gpuLayers=${settings.gpuLayers}",
            )
            val file = File(model.absolutePath)
            if (!file.exists()) {
                LocalModelStorageRepository.removeInstalled(context, model.id)
                state = LocalSessionState.Error("Selected local model file is missing")
                throw IllegalStateException("Selected model file is missing. Re-import or download again.")
            }

            val capabilityEntry = catalogEntry ?: LocalModelCatalogEntry(
                id = model.id,
                displayName = model.displayName,
                family = "custom",
                sourceUrl = null,
                sourcePageUrl = null,
                expectedFilename = model.fileName,
                sha256 = model.sha256,
                sizeBytes = model.sizeBytes,
                quantization = model.quantization ?: "unknown",
                contextSizeDefault = settings.contextSize,
                promptTemplateId = model.promptTemplateId
                    ?: com.fersaiyan.cyanbridge.localmodels.templates.PromptTemplateRegistry.inferForFileName(model.fileName)
                    ?: "generic_chatml",
                minRamGb = 4.0,
                minStorageGb = 0.5,
                shortDescription = "Imported GGUF model",
                tags = listOf("offline"),
                gatedDownload = false,
                licenseTermsNote = model.licenseTermsNote ?: "Respect the source model license.",
                enabled = true,
            )

            val snapshot = DeviceCapabilityService.snapshot(context)
            val capability = DeviceCapabilityService.assess(
                snapshot = snapshot,
                entry = capabilityEntry,
                requireDownloadHeadroom = false,
                forLoad = true,
            )
            if (!capability.supported) {
                state = LocalSessionState.Error(capability.blockers.joinToString(" "))
                throw IllegalStateException(capability.blockers.joinToString(" "))
            }
            // Only what loading writes: LiteRT-LM's weight caches on the first load (or none, when they don't fit).
            val gpuWeightCache = settings.modelRuntime == LocalModelRuntime.LITERT &&
                settings.computeBackend == LocalComputeBackend.GPU && com.fersaiyan.cyanbridge.localmodels.engine.GpuWeightCache.writesWeightCache(context)
            val storage = ModelLoadStorage.decide(
                freeBytes = snapshot.freeStorageBytes,
                modelBytes = file.length(),
                writesCache = settings.modelRuntime == LocalModelRuntime.LITERT,
                // Non-empty files only: Adreno leaves a 0-byte GPU weight cache when it converts the weights on the GPU.
                cachePresent = ModelLoadStorage.cachePresent(
                    LiteRtCacheFiles.dir(context).listFiles().orEmpty().filter { it.length() > 0 }.map { it.name }, file.name, gpuWeightCache,
                ),
                gpuWeightCache = gpuWeightCache,
                gpuWeightCacheOptional = com.fersaiyan.cyanbridge.localmodels.engine.GpuWeightCache.isAdreno,
            )
            if (storage == ModelLoadStorage.Decision.NOT_ENOUGH) {
                val message = ModelLoadStorage.notEnoughMessage(snapshot.freeStorageBytes)
                state = LocalSessionState.Error(message)
                throw IllegalStateException(message)
            }

            val loadConfig = EngineLoadConfig(
                contextSize = settings.contextSize.coerceIn(
                    LocalGenerationSettings.MIN_CONTEXT_SIZE,
                    LocalGenerationSettings.MAX_CONTEXT_SIZE,
                ),
                cpuThreads = settings.cpuThreads.coerceIn(1, 16),
                computeBackend = settings.computeBackend,
                gpuLayers = settings.gpuLayers.coerceIn(-1, 999),
                projectorPath = com.fersaiyan.cyanbridge.localmodels.storage.LocalModelProjectorStore.get(context, model),
                weightCache = storage != ModelLoadStorage.Decision.LOAD_WITHOUT_CACHE,
                gpuWeightCache = storage != ModelLoadStorage.Decision.LOAD_WITHOUT_GPU_WEIGHT_CACHE,
            )

            if (
                loadedModelId == model.id &&
                loadedModelPath == model.absolutePath &&
                loadedConfig == loadConfig &&
                isEngineCompatibleWithRuntime(settings.modelRuntime)
            ) {
                state = LocalSessionState.Ready(model.id)
                return@withLock LocalModelLoadDetails(
                    activeBackend = activeBackend ?: settings.computeBackend,
                    activeGpuLayers = if (activeBackend == LocalComputeBackend.GPU || activeBackend == LocalComputeBackend.NPU_EXPERIMENTAL) {
                        activeGpuLayers
                    } else {
                        0
                    },
                    fallbackReason = gpuFallbackMessage,
                )
            }

            if (engine != null && !isEngineCompatibleWithRuntime(settings.modelRuntime)) {
                runCatching { engine?.unloadModel() }
                engine = null
            }

            state = LocalSessionState.Loading(model.id)
            LocalModelLoadAnnouncer.shared.onColdLoadStarted(model.id)
            val llm = engine ?: createEngine(settings.modelRuntime, context).also { engine = it }

            runCatching {
                try {
                    llm.loadModel(
                        modelPath = model.absolutePath,
                        config = loadConfig,
                    )
                } finally {
                    LocalModelLoadAnnouncer.shared.onColdLoadFinished()
                }
            }.onFailure {
                Log.e(TAG, "Failed to load local model ${model.displayName}", it)
                DiagnosticEvents.error(
                    DiagnosticSubsystem.MODEL, "model load failed",
                    mapOf("model" to model.displayName, "runtime" to settings.modelRuntime.name, "backend" to settings.computeBackend.name),
                    it,
                )
                state = LocalSessionState.Error(it.message ?: "Failed to load local model")
                throw it
            }.onSuccess { loadResult ->
                Log.i(
                    TAG,
                    "Local model loaded model=${model.displayName} activeBackend=${loadResult.activeBackend} fallback=${loadResult.fallbackReason}",
                )
                activeBackend = loadResult.activeBackend
                activeGpuLayers = loadResult.activeGpuLayers
                gpuFallbackMessage = loadResult.fallbackReason
                DiagnosticEvents.record(
                    if (loadResult.fallbackReason != null) DiagnosticLevel.WARN else DiagnosticLevel.INFO,
                    DiagnosticSubsystem.MODEL, "model loaded",
                    buildMap {
                        put("model", model.displayName)
                        put("runtime", settings.modelRuntime.name)
                        put("requested", settings.computeBackend.name)
                        put("active", loadResult.activeBackend.name)
                        put("gpu_layers", loadResult.activeGpuLayers.toString())
                        loadResult.fallbackReason?.let { put("fallback", it) }
                    },
                )
            }

            loadedModelId = model.id
            loadedModelPath = model.absolutePath
            loadedConfig = loadConfig
            lastLoad = LoadRequest(context.applicationContext, model, catalogEntry, requestedSettings)
            answeredSinceLoad = false
            state = LocalSessionState.Ready(model.id)
            touch()
            // No preparation fingerprint here (bug A, moto g05 2026-12-08): a load by residency, a question or the chat
            // writes the caches but not the preparation's later steps (the speed probe and the weak-phone screen).
            // Only the preparation records it; it runs those steps on this loaded model (PreparationPlan).
            runCatching { modelLoadedListener?.invoke() }

            return@withLock LocalModelLoadDetails(
                activeBackend = activeBackend ?: settings.computeBackend,
                activeGpuLayers = if (activeBackend == LocalComputeBackend.GPU || activeBackend == LocalComputeBackend.NPU_EXPERIMENTAL) {
                    activeGpuLayers
                } else {
                    0
                },
                fallbackReason = gpuFallbackMessage,
            )
        } }
    }

    /** What a load of [model] is asked with: its catalog entry and saved settings. Questions and the preparation step use this. */
    data class LoadInputs(val catalogEntry: LocalModelCatalogEntry?, val settings: LocalGenerationSettings)

    fun loadInputs(context: Context, model: InstalledLocalModel): LoadInputs =
        LoadInputs(LocalModelCatalogRepository.findById(model.catalogId), LocalModelSettingsRepository.getForModel(context, model.id))

    /**
     * The settings a load of [model] really uses: a model whose GPU load failed its first answer in this app build
     * starts on the CPU. The one place for this, so the preparation step (PreparationFingerprint) and question loads
     * resolve the same backend.
     */
    fun effectiveSettings(context: Context, model: InstalledLocalModel, requested: LocalGenerationSettings): LocalGenerationSettings =
        requested.copy(
            computeBackend = GpuInferenceFallback.backendFor(
                requested.computeBackend,
                GpuInferenceFallback.isMarked(NpuModelFallback.gpuInferenceFailed[context], model.id, BuildConfig.VERSION_CODE),
            ),
        )

    /** Scores only with an already-loaded capable chat engine; never loads weights. */
    suspend fun scoreSharedGemmaShadow(state: String, candidates: List<DecisionCandidate>): LocalDecision? {
        if (!BuildConfig.SHARED_GEMMA_PROTOTYPE && !BuildConfig.LITERT_DECISION_PROTOTYPE) return null
        waitForHighPriorityRequestsToDrain()
        return generationMutex.withLock {
            val runtime = mutex.withLock { engine as? NextTokenDecisionRuntime } ?: return@withLock null
            if (runtime is LiteRtLocalInferenceEngine && !BuildConfig.LITERT_DECISION_PROTOTYPE) return@withLock null
            SharedGemmaDecisionEngine(runtime).choose(state, candidates, "shared-gemma-shadow")
        }
    }

    suspend fun streamGenerate(
        settings: LocalGenerationSettings,
        prompt: String,
        onToken: (String) -> Unit,
        imagePaths: List<String> = emptyList(),
        audioPath: String? = null,
        requestPriority: LocalModelRequestPriority = LocalModelRequestPriority.HIGH,
        maxTokensOverride: Int? = null,
        systemInstruction: String? = null,
        decideOnce: DecideOnceRequest? = null,
        session: SessionTurn? = null,
        turnContext: String? = null,
        photoNote: String? = null,
        /** A glasses question's decision turn (see GenerationConfig.cacheSystemTurn). */
        cacheSystemTurn: Boolean = false,
        /** Earlier turns of a text chat (GenerationConfig.history). */
        history: List<com.fersaiyan.cyanbridge.localmodels.engine.ChatTurn> = emptyList(),
        /** Who asks ([cancelActiveGeneration] with an owner stops only that owner's generation). */
        owner: com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner = com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner.OTHER,
    ): String {
        val run: suspend () -> GenerationResult = {
            generateInternal(
                settings = settings,
                prompt = prompt,
                onToken = onToken,
                imagePaths = imagePaths,
                audioPath = audioPath,
                requestPriority = requestPriority,
                maxTokensOverride = maxTokensOverride,
                systemInstruction = systemInstruction,
                decideOnce = decideOnce,
                session = session,
                turnContext = turnContext,
                photoNote = photoNote,
                cacheSystemTurn = cacheSystemTurn,
                history = history,
                owner = owner,
            )
        }
        // A LOW request stopped by a glasses question runs again once the question (and its follow-up window) is over.
        suspend fun runOrRetry(): GenerationResult {
            var attempt = 0
            while (true) {
                try {
                    return run()
                } catch (preempted: LocalGenerationPreemptedException) {
                    // A queued background job gives up at once; its caller requeues it.
                    if (kotlin.coroutines.coroutineContext[YieldToUserRequests.Key] != null) throw preempted
                    if (++attempt > preemptRetryLimit) throw preempted
                    Log.i(TAG, "LOW request stopped by a question; retrying after it (attempt $attempt)")
                }
            }
        }
        val result = try {
            runOrRetry()
        } catch (err: Throwable) {
            if (err is LocalGenerationPreemptedException || !reloadOnCpuAfterGpuFailure(err)) throw err
            runOrRetry()
        }
        return result.also { lastSessionTokens = it.sessionTokens }.text
    }

    /** Times a LOW request stopped by questions is tried again before giving up (LocalGenerationPreemptedException). */
    @Volatile internal var preemptRetryLimit = 3

    /**
     * LOW work waits this long after a glasses question ended (its follow-up window: a new question within it continues
     * the conversation, SpokenConversation.CONTINUE_WITHIN_MS). Tests shorten it.
     */
    @Volatile internal var questionWindowMs: Long = com.fersaiyan.cyanbridge.shared.assistant.SpokenConversation.CONTINUE_WITHIN_MS

    /** Monotonic ms (System.nanoTime: real time also under Robolectric, whose SystemClock stands still). */
    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000

    /** [monotonicMs] when the last QUESTION request ended (null: none yet). */
    @Volatile private var lastQuestionEndedAt: Long? = null

    /** The LOW request a question stopped; its generateInternal turns the cancellation into a retry. */
    @Volatile private var preemptedRequestId: String? = null

    /**
     * A question is about to run: stop a running LOW generation (it is retried later). With [onlyYielding] (a chat or
     * other HIGH request) only a queued background job ([YieldToUserRequests]) is stopped.
     */
    private suspend fun preemptLowGeneration(onlyYielding: Boolean = false) {
        val llm = mutex.withLock {
            val id = activeRequestId
            if (id == null || activeRequestPriority != LocalModelRequestPriority.LOW) return
            if (onlyYielding && !activeRequestYields) return
            preemptedRequestId = id
            engine
        } ?: return
        Log.i(TAG, "${if (onlyYielding) "User request" else "Glasses question"}: stopping the running LOW generation")
        runCatching { llm.cancelGeneration() }
    }

    /**
     * The loaded LiteRT-LM model came up on the GPU but its first answer failed ([GpuInferenceFallback]): remember that
     * for this model and app build, reload it on the CPU and return true so the caller retries once.
     */
    private suspend fun reloadOnCpuAfterGpuFailure(err: Throwable): Boolean {
        val load = lastLoad ?: return false
        val liteRt = mutex.withLock { engine is LiteRtLocalInferenceEngine }
        if (!GpuInferenceFallback.shouldRetryOnCpu(liteRt, activeBackend, answeredSinceLoad, err)) return false
        Log.w(TAG, "GPU load of ${load.model.displayName} failed its first answer; reloading on the CPU and retrying once", err)
        NpuModelFallback.gpuInferenceFailed[load.context] =
            GpuInferenceFallback.mark(NpuModelFallback.gpuInferenceFailed[load.context], load.model.id, BuildConfig.VERSION_CODE)
        DiagnosticEvents.record(
            DiagnosticLevel.WARN, DiagnosticSubsystem.MODEL, "gpu answer failed, model moved to the cpu",
            mapOf("model" to load.model.displayName, "error" to (err.message ?: err.javaClass.simpleName)),
        )
        unload()
        loadModel(load.context, load.model, load.catalogEntry, load.settings)
        return true
    }

    /** Estimated tokens held by the open engine session after the last [streamGenerate] (null without one). */
    @Volatile var lastSessionTokens: Int? = null
        private set

    /** True when the loaded engine can run a [DecideOnceRequest] (keeps a conversation across turns). */
    suspend fun supportsDecideOnce(): Boolean = mutex.withLock { engine is LiteRtLocalInferenceEngine }

    suspend fun consumeLastGenerationCappedFlag(): Boolean = mutex.withLock {
        val capped = lastGenerationCappedByMaxTokens
        lastGenerationCappedByMaxTokens = false
        capped
    }

    private suspend fun generateInternal(
        settings: LocalGenerationSettings,
        prompt: String,
        onToken: (String) -> Unit,
        imagePaths: List<String>,
        audioPath: String?,
        requestPriority: LocalModelRequestPriority,
        maxTokensOverride: Int? = null,
        systemInstruction: String? = null,
        decideOnce: DecideOnceRequest? = null,
        session: SessionTurn? = null,
        turnContext: String? = null,
        photoNote: String? = null,
        cacheSystemTurn: Boolean = false,
        history: List<com.fersaiyan.cyanbridge.localmodels.engine.ChatTurn> = emptyList(),
        owner: com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner = com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner.OTHER,
    ): GenerationResult {
        val reqId = UUID.randomUUID().toString()
        val requestTag = kotlin.coroutines.coroutineContext[LocalRequestTag]?.tag
        val llm: LocalInferenceEngine
        val modelId: String
        touch()

        Log.i(
            TAG,
            "generateInternal requestId=$reqId priority=$requestPriority promptChars=${prompt.length} images=${imagePaths.size} hasAudio=${!audioPath.isNullOrBlank()} maxTokensOverride=${maxTokensOverride ?: -1}",
        )

        if (requestPriority.urgent) {
            mutex.withLock {
                pendingHighPriorityRequests += 1
            }
        }
        if (requestPriority == LocalModelRequestPriority.QUESTION) {
            noteQuestionActivity()
            preemptLowGeneration()
        } else if (requestPriority == LocalModelRequestPriority.HIGH) {
            preemptLowGeneration(onlyYielding = true)
        }

        mutex.withLock {
            llm = engine ?: throw IllegalStateException("Local engine not initialized")
            modelId = loadedModelId ?: throw IllegalStateException("No local model loaded")
        }
        // Other engines would silently answer without the photo; callers fall back instead.
        if (decideOnce != null && llm !is LiteRtLocalInferenceEngine) {
            if (requestPriority.urgent) {
                mutex.withLock { pendingHighPriorityRequests = (pendingHighPriorityRequests - 1).coerceAtLeast(0) }
            }
            throw DecideOnceUnsupportedException()
        }
        // Only LiteRT-LM keeps a conversation open between requests.
        if (session?.continueExisting == true && llm !is LiteRtLocalInferenceEngine) {
            if (requestPriority.urgent) {
                mutex.withLock { pendingHighPriorityRequests = (pendingHighPriorityRequests - 1).coerceAtLeast(0) }
            }
            throw SessionUnavailableException("This model runtime does not keep sessions")
        }

        if (requestPriority == LocalModelRequestPriority.LOW) {
            waitForHighPriorityRequestsToDrain()
        }

        var highPendingConsumed = false
        try {
            return generationMutex.withLock {
                mutex.withLock {
                    check(engine === llm && loadedModelId == modelId) { "Chat model changed while request was queued" }
                    // A user request came while this queued job waited for the engine: it gives way before starting.
                    if (requestPriority == LocalModelRequestPriority.LOW && pendingHighPriorityRequests > 0 &&
                        kotlin.coroutines.coroutineContext[YieldToUserRequests.Key] != null
                    ) {
                        throw LocalGenerationPreemptedException()
                    }
                    if (requestPriority.urgent) {
                        pendingHighPriorityRequests = (pendingHighPriorityRequests - 1).coerceAtLeast(0)
                        highPendingConsumed = true
                    }
                    lastGenerationCappedByMaxTokens = false
                    activeRequestId = reqId
                    activeRequestPriority = requestPriority
                    activeRequestYields = kotlin.coroutines.coroutineContext[YieldToUserRequests.Key] != null
                    activeRequestOwner = owner
                    activeRequestTag = requestTag
                    // A tagged caller stopped while this request waited for the engine (a plugin paused for a
                    // glasses question): it never starts.
                    if (requestTag != null && kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == false) tagCancelledRequestId = reqId
                    state = LocalSessionState.Generating(modelId, reqId)
                }

                val result = runCatching {
                    if (tagCancelledRequestId == reqId) throw CancellationException("Stopped by its caller before it started")
                    withContext(Dispatchers.IO) {
                        val maxTokens = (maxTokensOverride ?: settings.maxTokens).coerceAtLeast(1)
                        val streamedText = StringBuilder()
                        var approxGeneratedTokens = 0
                        var guardTriggered = false
                        var raw: GenerationResult? = null

                        try {
                            raw = llm.generate(
                                config = GenerationConfig(
                                    prompt = prompt,
                                    temperature = settings.temperature,
                                    topP = settings.topP,
                                    topK = settings.topK,
                                    maxTokens = maxTokens,
                                    repetitionPenalty = settings.repetitionPenalty,
                                    seed = settings.seed,
                                    structuredJson = settings.experimentalStructuredJson,
                                    imagePaths = imagePaths,
                                    audioPath = audioPath,
                                    systemInstruction = systemInstruction,
                                    decideOnce = decideOnce,
                                    session = session,
                                    turnContext = turnContext,
                                    photoNote = photoNote,
                                    cacheSystemTurn = cacheSystemTurn,
                                    history = history,
                                ),
                                onToken = { chunk ->
                                    // Newline-only chunks matter: they end a spoken-decision payload line.
                                    if (chunk.isEmpty() || guardTriggered) return@generate

                                    streamedText.append(chunk)
                                    onToken(chunk)

                                    approxGeneratedTokens += estimateApproxTokens(chunk)
                                    if (approxGeneratedTokens >= (maxTokens + TOKEN_GUARD_SAFETY_MARGIN)) {
                                        guardTriggered = true
                                        runCatching {
                                            runBlocking { llm.cancelGeneration() }
                                        }
                                    }
                                },
                            )
                        } catch (err: Throwable) {
                            if (!guardTriggered) throw err
                        }

                        val preferredText = if (streamedText.isNotBlank()) {
                            streamedText.toString()
                        } else {
                            raw?.text.orEmpty()
                        }

                        val guardedText = truncateToApproxTokens(preferredText, maxTokens)
                        val guardedTokenCount = (raw?.tokenCount ?: 0)
                            .coerceAtLeast(estimateApproxTokens(guardedText))
                            .coerceAtMost(maxTokens)
                        val capped = guardTriggered ||
                            guardedTokenCount >= maxTokens ||
                            estimateApproxTokens(preferredText) > maxTokens ||
                            (raw?.cappedByMaxTokens == true)

                        GenerationResult(
                            text = guardedText,
                            tokenCount = guardedTokenCount,
                            cappedByMaxTokens = capped,
                            sessionTokens = raw?.sessionTokens,
                        )
                    }
                }

                mutex.withLock {
                    activeRequestId = null
                    activeRequestPriority = null
                    activeRequestYields = false
                    activeRequestOwner = null
                    activeRequestTag = null
                    if (tagCancelledRequestId == reqId) {
                        // Stopped by its own caller (cancelTaggedGeneration): cancelled, not failed, whatever came out.
                        tagCancelledRequestId = null
                        state = LocalSessionState.Ready(modelId)
                        Log.i(TAG, "Local generation stopped by its caller requestId=$reqId tag=$requestTag")
                        throw CancellationException("Local generation stopped by its caller")
                    }
                    if (preemptedRequestId == reqId) {
                        // Stopped for a glasses question: not a failure; streamGenerate runs it again after the question.
                        preemptedRequestId = null
                        state = LocalSessionState.Ready(modelId)
                        throw LocalGenerationPreemptedException()
                    }
                    result.fold(
                        onSuccess = {
                            lastGenerationCappedByMaxTokens = it.cappedByMaxTokens
                            answeredSinceLoad = true
                            state = LocalSessionState.Ready(modelId)
                            it
                        },
                        onFailure = { err ->
                            lastGenerationCappedByMaxTokens = false
                            if (err is CancellationException) {
                                // Stopped or superseded, not failed: the model is still loaded (log_mwv3s7x5).
                                Log.i(TAG, "Local generation cancelled requestId=$reqId")
                                state = LocalSessionState.Ready(modelId)
                            } else {
                                Log.e(TAG, "Local generation failed requestId=$reqId", err)
                                DiagnosticEvents.error(
                                    DiagnosticSubsystem.MODEL, "generation failed",
                                    mapOf("backend" to (activeBackend?.name ?: "?")), err,
                                )
                                state = LocalSessionState.Error(err.message ?: "Local generation failed")
                            }
                            throw err
                        },
                    )
                }
            }
        } finally {
            touch()
            if (requestPriority == LocalModelRequestPriority.QUESTION) {
                lastQuestionEndedAt = monotonicMs()
                noteQuestionActivity()
            }
            if (requestPriority.urgent && !highPendingConsumed) {
                mutex.withLock {
                    pendingHighPriorityRequests = (pendingHighPriorityRequests - 1).coerceAtLeast(0)
                }
            }
        }
    }

    private suspend fun waitForHighPriorityRequestsToDrain() {
        while (true) {
            val shouldWait = mutex.withLock {
                pendingHighPriorityRequests > 0 || activeRequestPriority?.urgent == true || questionWindowOpen()
            }
            if (!shouldWait) return
            delay(120L)
        }
    }

    /** A glasses question ended less than [questionWindowMs] ago (its follow-up may come): LOW work waits. */
    private fun questionWindowOpen(): Boolean {
        val ended = lastQuestionEndedAt ?: return false
        return monotonicMs() - ended < questionWindowMs
    }

    private fun estimateApproxTokens(text: String): Int {
        if (text.isBlank()) return 0
        return (text.length / APPROX_CHARS_PER_TOKEN).coerceAtLeast(1)
    }

    private fun truncateToApproxTokens(text: String, maxTokens: Int): String {
        if (text.isBlank()) return text
        val cap = maxTokens.coerceAtLeast(1) * APPROX_CHARS_PER_TOKEN
        if (text.length <= cap) return text
        return text.take(cap).trimEnd()
    }

    /**
     * Stops the running generation. With [owner] (the chat's stop button, a question's stop), only when that owner
     * started it, so the chat cannot stop a glasses question and the other way round; null stops whatever runs.
     */
    suspend fun cancelActiveGeneration(owner: com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner? = null) {
        mutex.withLock {
            val llm = engine ?: return
            if (activeRequestId == null && owner != null) return
            if (owner != null && activeRequestOwner != owner) {
                Log.i(TAG, "Not cancelling: the running generation belongs to $activeRequestOwner, not $owner")
                return
            }
            Log.i(TAG, "Cancelling active local generation (${activeRequestOwner ?: "none"})")
            runCatching { llm.cancelGeneration() }
        }
    }

    /**
     * Stops the running generation only when [tag] (its caller's [LocalRequestTag]) started it, so a plugin paused for
     * a glasses question stops its own turn and nobody else's. False when that request is not the running one.
     */
    suspend fun cancelTaggedGeneration(tag: String): Boolean = mutex.withLock {
        if (activeRequestTag != tag) return@withLock false
        val llm = engine ?: return@withLock false
        tagCancelledRequestId = activeRequestId
        Log.i(TAG, "Cancelling local generation tag=$tag")
        runCatching { llm.cancelGeneration() }
        true
    }

    /** The owner of the running generation (null: none). */
    @Volatile private var activeRequestOwner: com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner? = null

    /**
     * Photo questions (LiteRT only): prefills the system turn and whichever part arrived first ([imagePath] or
     * [audioPath]) while the other is still coming; the question's [streamGenerate] with the same system turn then
     * processes only the other part.
     */
    /**
     * Primes [systemInstruction] in the loaded LiteRT engine's prefill cache for the next spoken or photo question
     * (LiteRtLocalInferenceEngine.primeSystemTurn). Nothing happens without a loaded LiteRT model.
     */
    suspend fun primeSystemTurn(settings: LocalGenerationSettings, systemInstruction: String) {
        val llm = mutex.withLock { engine } as? LiteRtLocalInferenceEngine ?: return
        llm.primeSystemTurn(
            GenerationConfig(
                prompt = "",
                temperature = settings.temperature,
                topP = settings.topP,
                topK = settings.topK,
                maxTokens = settings.maxTokens,
                repetitionPenalty = settings.repetitionPenalty,
                seed = settings.seed,
                structuredJson = false,
                systemInstruction = systemInstruction,
                cacheSystemTurn = true,
            ),
        )
    }

    suspend fun prepareFirstPart(
        settings: LocalGenerationSettings,
        systemInstruction: String,
        imagePath: String?,
        audioPath: String?,
        turnContext: String?,
        photoNote: String? = null,
    ): Boolean {
        // Part of a glasses question: a running LOW generation would hold the engine until it ends.
        noteQuestionActivity()
        preemptLowGeneration()
        val llm = mutex.withLock { engine } as? LiteRtLocalInferenceEngine ?: return false
        return try { llm.prepareFirstPart(
            GenerationConfig(
                prompt = "",
                temperature = settings.temperature,
                topP = settings.topP,
                topK = settings.topK,
                maxTokens = settings.maxTokens,
                repetitionPenalty = settings.repetitionPenalty,
                seed = settings.seed,
                structuredJson = false,
                imagePaths = listOfNotNull(imagePath),
                audioPath = audioPath,
                systemInstruction = systemInstruction,
                turnContext = turnContext,
                photoNote = photoNote,
                cacheSystemTurn = photoNote != null,
            ),
        ) } finally { noteQuestionActivity() }
    }

    /**
     * A glasses question is under way or about to start: a QUESTION/HIGH request waits or runs, or a question showed a
     * sign within the last [withinMs] (the preparation speed probe stops between its steps then).
     */
    fun questionUnderWay(withinMs: Long = 15_000L): Boolean {
        if (pendingHighPriorityRequests > 0 || activeRequestPriority?.urgent == true) return true
        val last = lastQuestionActivityMs
        return last > 0 && android.os.SystemClock.elapsedRealtime() - last < withinMs
    }

    /** The preparation speed probe on the loaded LiteRT model (LiteRtLocalInferenceEngine.speedProbe); null otherwise. */
    suspend fun speedProbe(
        photo: java.io.File?,
        photoStep: (visionOnGpu: Boolean, backend: LocalComputeBackend?, imageTokens: Int, prefillTokPerS: Double) -> Boolean,
    ): com.fersaiyan.cyanbridge.localmodels.engine.LiteRtLocalInferenceEngine.SpeedProbeTimings? {
        val llm = mutex.withLock { engine } as? com.fersaiyan.cyanbridge.localmodels.engine.LiteRtLocalInferenceEngine ?: return null
        return llm.speedProbe(photo, photoStep, shouldStop = { questionUnderWay() })
    }

    /** Runs a silent clip through the loaded LiteRT model's audio encoder (see LiteRtLocalInferenceEngine.warmUpAudio). */
    suspend fun warmUpAudio() {
        val llm = mutex.withLock { engine } as? LiteRtLocalInferenceEngine ?: return
        llm.warmUpAudio()
    }

    /** Called after every [unload] (readiness: a deferred preparation may run now). */
    @Volatile var modelUnloadedListener: (() -> Unit)? = null

    /** Off the caller's thread: freeing a GPU engine takes seconds (Play ANR 2.6.1, model removed in settings). */
    suspend fun unload() {
        try { withContext(Dispatchers.IO) { unloadLocked() } } finally { runCatching { modelUnloadedListener?.invoke() } }
    }

    private suspend fun unloadLocked() {
        generationMutex.withLock { mutex.withLock { unloadHeldLocked() } }
    }

    /** Holds generationMutex and mutex. */
    private suspend fun unloadHeldLocked() {
        Log.i(TAG, "Unloading local chat session modelId=${loadedModelId.orEmpty()}")
        runCatching { engine?.unloadModel() }
        loadedModelId = null
        loadedModelPath = null
        loadedConfig = null
        activeBackend = null
        activeGpuLayers = 0
        gpuFallbackMessage = null
        activeRequestId = null
        activeRequestTag = null
        state = LocalSessionState.ModelNotLoaded
    }

    suspend fun runWarmupProbe(
        settings: LocalGenerationSettings,
        onToken: (String) -> Unit,
    ): LocalWarmupProbeResult {
        val backend = mutex.withLock { activeBackend ?: settings.computeBackend }
        val isAccel = backend == LocalComputeBackend.GPU || backend == LocalComputeBackend.NPU_EXPERIMENTAL
        val benchmarkPrompt = if (isAccel) {
            "Reply with only: OK"
        } else {
            "Count numbers from 1 to 20 separated by spaces on one line."
        }
        val warmupTokens = if (isAccel) {
            settings.maxTokens.coerceIn(4, 12)
        } else {
            settings.maxTokens.coerceIn(16, 48)
        }

        val start = System.currentTimeMillis()
        var firstTokenAt = 0L
        val result = generateInternal(
            settings = settings.copy(
                maxTokens = warmupTokens,
                experimentalStructuredJson = false,
            ),
            prompt = benchmarkPrompt,
            onToken = { token ->
                if (firstTokenAt == 0L && token.isNotEmpty()) firstTokenAt = System.currentTimeMillis()
                onToken(token)
            },
            imagePaths = emptyList(),
            audioPath = null,
            requestPriority = LocalModelRequestPriority.HIGH,
        )
        val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)

        val llm = mutex.withLock { engine }
        val promptTokens = try {
            llm?.tokenizeCount(benchmarkPrompt)?.coerceAtLeast(1) ?: 1
        } catch (_: Throwable) {
            1
        }
        val generatedTokens = try {
            llm?.tokenizeCount(result.text)?.coerceAtLeast(1)
        } catch (_: Throwable) {
            null
        }
            ?: result.tokenCount.coerceAtLeast(1)

        val fallback = mutex.withLock { gpuFallbackMessage }

        return LocalWarmupProbeResult(
            promptTokens = promptTokens,
            generatedTokens = generatedTokens,
            elapsedMs = elapsed,
            backend = backend,
            fallbackReason = fallback,
            firstTokenMs = firstTokenAt.takeIf { it > 0L }?.let { it - start },
        )
    }

    private fun isEngineCompatibleWithRuntime(runtime: LocalModelRuntime): Boolean {
        val currentEngine = engine ?: return false
        return when (runtime) {
            LocalModelRuntime.LLAMA_CPP -> if (BuildConfig.SHARED_GEMMA_PROTOTYPE) currentEngine is SharedGemmaInferenceEngine else currentEngine is LlamaCppLocalInferenceEngine
            LocalModelRuntime.LITERT -> currentEngine is LiteRtLocalInferenceEngine
            LocalModelRuntime.REMOTE_OPENAI -> false
        }
    }

    private fun createEngine(runtime: LocalModelRuntime, context: Context): LocalInferenceEngine {
        return when (runtime) {
            LocalModelRuntime.LLAMA_CPP -> if (BuildConfig.SHARED_GEMMA_PROTOTYPE) SharedGemmaInferenceEngine() else LlamaCppLocalInferenceEngine(context)
            LocalModelRuntime.LITERT -> LiteRtLocalInferenceEngine(context)
            LocalModelRuntime.REMOTE_OPENAI -> throw IllegalStateException(
                "REMOTE_OPENAI does not use a local engine. Requests go through RemoteOpenAiClient."
            )
        }
    }

    /** Unit tests: installs [testEngine] as if [modelId] had been loaded into it (no file, no capability checks). */
    internal suspend fun installLoadedEngineForTest(testEngine: LocalInferenceEngine?, modelId: String?) = mutex.withLock {
        engine = testEngine
        loadedModelId = modelId
        loadedModelPath = modelId?.let { "/test/$it" }
        state = if (modelId != null) LocalSessionState.Ready(modelId) else LocalSessionState.ModelNotLoaded
    }

    private const val TAG = "LocalChatSession"
}

/** The loaded engine cannot keep a conversation across turns, so it cannot run a decide-once turn. */
class DecideOnceUnsupportedException : IllegalStateException("Decide-once questions need a LiteRT-LM model")

/**
 * A LOW request was stopped for a glasses question ([LocalModelRequestPriority.QUESTION]), or a queued background job
 * ([YieldToUserRequests]) for any user request; the first is retried later, the second requeued by its caller.
 */
class LocalGenerationPreemptedException : IllegalStateException("Stopped for a glasses question")
