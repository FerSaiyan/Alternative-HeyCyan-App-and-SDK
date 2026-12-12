package com.fersaiyan.cyanbridge.localmodels.engine

import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelAudioInput
import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.ai.decision.DecisionLogits
import com.fersaiyan.cyanbridge.ai.decision.NextTokenDecisionRuntime
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalMtpResolver
import com.fersaiyan.cyanbridge.localmodels.settings.LocalMtpSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.ui.MyApplication
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.ResponseFormat
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ToolProvider
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
import com.fersaiyan.cyanbridge.shared.prefs.get

class LiteRtLocalInferenceEngine(private val context: Context = MyApplication.CONTEXT) : LocalInferenceEngine, NextTokenDecisionRuntime {
    private val supportedAudioExtensions = setOf("wav", "mp3", "flac")

    private val mutex = Mutex()
    private val operationMutex = Mutex()
    private var engine: Engine? = null
    private var activeConversation: Conversation? = null
    private var modelPath: String? = null
    private var activeLoadConfig: EngineLoadConfig? = null
    private var activeLoadResult: EngineLoadResult? = null
    /** False while the engine has an audio encoder that has not run yet (see [primeAudioEncoder]). */
    @Volatile private var audioEncoderReady = true
    /** False until an audio request succeeds on the loaded engine (see [generate]'s retry). */
    @Volatile private var audioSucceededSinceLoad = false
    /** Key of the [SessionTurn] conversation kept open in [activeConversation], or null. */
    private var sessionKey: String? = null
    /** Estimated tokens in the open session's KV cache (system turn, every user turn and reply). */
    private var sessionTokens = 0
    /**
     * System-prompt cache (LiteRT-LM 0.19 [cloneOrNull]): one conversation primed with a request's system turn
     * (prefillPrefaceOnInit), cloned for every request with the same system turn and sampler, so only the user
     * turn is prefilled (host CPU, Gemma 4 E2B, 653-token spoken-decision turn: first token 4.4-4.8 s -> 0.7-0.9 s). CPU/GPU only (the NPU executor cannot clone),
     * never persisted, rebuilt after every load. Guarded by [mutex].
     */
    private class PrimedRoot(val key: String, val conversation: Conversation)

    /**
     * Photo questions: the photo and the spoken question arrive in parallel, in either order, and processing them
     * after both arrived made the image encoder (or the audio) the wait (worklog 2026-10-23). [prepareFirstPart]
     * opens the question's conversation with whichever arrived first already prefilled (as its own user turn and a
     * one-word model reply); the question's request then processes only the other one. Works on every backend
     * (no clone). Guarded by [mutex].
     */
    /**
     * GPU/NPU system-prompt reuse ("spare"): once a spoken
     * question's conversation is gone, its system turn is prefilled into a new conversation in the background (while
     * the answer is spoken), and the next spoken question with the same system turn uses it. No clone, so no KV-cache
     * copies (on the GPU each clone cost two 37.7 MB copies, ~1.3 s each). Device Run, 44 paired questions: first
     * token 0.84 -> 0.49 s (S24 Ultra), 1.19 -> 0.63 s (Tab S10+); routes agreed 42/44, both changes to the expected
     * tag. Created only when no other conversation is open, and closed before anything else creates one (otherwise
     * switching would copy the KV cache). Guarded by [mutex].
     */
    private var spare: PrimedRoot? = null
    /** The system turn (and sampler) the next spare is primed with: the last spoken question's, or [primeSystemTurn]'s. */
    @Volatile private var spareBase: GenerationConfig? = null
    /** Root key of the glasses questions' system turn (the last [GenerationConfig.cacheSystemTurn] request), or null. */
    @Volatile private var decisionKey: String? = null
    private val spareScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    @Volatile private var spareJob: kotlinx.coroutines.Job? = null

    private class PreparedPart(val key: String, val imagePath: String?, val audioPath: String?, val conversation: Conversation)
    private var preparedPart: PreparedPart? = null
    private var primedRoot: PrimedRoot? = null
    @Volatile private var rootCacheUsable = true
    /** Qwen3.5/LFM2: clones share the recurrent state, so no clone cache and no spare (LiteRtRecurrentState). */
    @Volatile private var recurrentStateModel = false

    /** Set by [cancelGeneration] (logged when the stopped turn fails). */
    @Volatile private var cancelRequested = false
    /**
     * Native turn of each conversation, completed when LiteRT-LM reports its end. Closing a conversation
     * while its prefill runs crashes LiteRT-LM (0.16 to 0.19, Play vitals SIGSEGV in liblitertlm_jni.so):
     * ~Conversation clears `session_` and then waits for the session's tasks, and the prefill callback calls
     * `session_->RunDecodeAsync` on the cleared pointer. See [streamTurn] and [closeWhenIdle].
     */
    /** LiteRT-LM's cache directory for the next engine, or [NO_CACHE_DIR] (set per load from EngineLoadConfig.weightCache). */
    @Volatile private var weightCacheDir: String = NO_CACHE_DIR

    private val turns: MutableMap<Conversation, CompletableDeferred<Unit>> = Collections.synchronizedMap(IdentityHashMap())

    override suspend fun loadModel(modelPath: String, config: EngineLoadConfig): EngineLoadResult = operationMutex.withLock {
        loadModelSerialized(modelPath, config)
    }

    private suspend fun loadModelSerialized(modelPath: String, config: EngineLoadConfig): EngineLoadResult {
        // SoC-compiled NPU packages (e.g. *_Qualcomm_SM8650.litertlm) only run on the NPU,
        // whatever backend an imported model's settings name.
        val effectiveConfig = resolveAutomaticMtp(modelPath, config).let {
            if (LiteRtNpuSupport.compiledFor(modelPath) != null) it.copy(computeBackend = LocalComputeBackend.NPU_EXPERIMENTAL) else it
        }.let { if (it.computeBackend == LocalComputeBackend.CPU) it.copy(speculativeDecoding = cpuMtp(it.speculativeDecoding)) else it }
        Log.i(
            TAG,
            "loadModel path=$modelPath backend=${effectiveConfig.computeBackend} cpuThreads=${effectiveConfig.cpuThreads} " +
                "context=${effectiveConfig.contextSize} gpuLayers=${effectiveConfig.gpuLayers} mtp=${effectiveConfig.speculativeDecoding}",
        )
        mutex.withLock {
            if (
                this.modelPath == modelPath &&
                engine != null &&
                activeLoadConfig == effectiveConfig
            ) {
                Log.i(TAG, "Reusing existing LiteRT engine for $modelPath")
                return activeLoadResult ?: EngineLoadResult(
                    activeBackend = effectiveConfig.computeBackend,
                    activeGpuLayers = 0,
                    speculativeDecodingEnabled = effectiveConfig.speculativeDecoding,
                )
            }
        }

        // noBackupFilesDir, not cacheDir: Android empties cacheDir under storage pressure (LiteRtCacheFiles).
        weightCacheDir = if (effectiveConfig.weightCache) LiteRtCacheFiles.dir(context).path else NO_CACHE_DIR
        gpuWeightCacheAllowed = effectiveConfig.gpuWeightCache
        if (!effectiveConfig.weightCache) Log.w(TAG, "Loading without weight caches (not enough free storage for them)")
        visionOnGpu = false
        val loadOutcome = withContext(Dispatchers.IO) {
            when (effectiveConfig.computeBackend) {
                LocalComputeBackend.GPU -> initializeGpuWithFallback(modelPath, effectiveConfig)
                LocalComputeBackend.NPU_EXPERIMENTAL -> initializeNpuWithFallback(modelPath, effectiveConfig)
                LocalComputeBackend.CPU -> initializeCpu(modelPath, effectiveConfig)
            }
        }

        return mutex.withLock {
            closeConversationLocked()
            closeRootLocked()
            closePreparedPartLocked()
            closeSpareLocked()
            closeEngineLocked()
            recurrentStateModel = LiteRtRecurrentState.isRecurrent(modelPath)
            rootCacheUsable = !recurrentStateModel
            engine = loadOutcome.first
            this@LiteRtLocalInferenceEngine.modelPath = modelPath
            activeLoadConfig = effectiveConfig
            activeLoadResult = loadOutcome.second
            // Runs once this load releases operationMutex (see warmUpAudio).
            spareScope.launch { runCatching { warmUpAudio() } }
            Log.i(
                TAG,
                "LiteRT model ready path=$modelPath activeBackend=${loadOutcome.second.activeBackend} " +
                    "mtp=${loadOutcome.second.speculativeDecodingEnabled} fallback=${loadOutcome.second.fallbackReason}",
            )
            loadOutcome.second
        }
    }

    /**
     * CPU text model. With hybrid vision (LocalVision, test flag) photos are encoded on the GPU; when the GPU vision
     * encoder cannot start, the CPU one is used.
     */
    private fun initializeCpu(modelPath: String, config: EngineLoadConfig): Pair<Engine, EngineLoadResult> {
        val cpu = { Backend.CPU(config.cpuThreads) }
        val result = EngineLoadResult(
            activeBackend = LocalComputeBackend.CPU,
            activeGpuLayers = 0,
            speculativeDecodingEnabled = config.speculativeDecoding,
        )
        if (LocalVision.hybridEnabled(context) && !LiteRtBenchProbe.noVision) {
            runCatching {
                createInitializedEngine(modelPath, cpu(), Backend.GPU(), cpu(), config.contextSize, config.speculativeDecoding)
            }.onSuccess {
                visionOnGpu = true
                Log.i(TAG, "Hybrid vision: text on the CPU, vision encoder on the GPU")
                return it to result
            }.onFailure { Log.w(TAG, "Hybrid vision: GPU vision encoder failed, using the CPU one: ${compactError(it)}", it) }
        }
        visionOnGpu = false
        return createInitializedEngine(modelPath, cpu(), cpu(), cpu(), config.contextSize, config.speculativeDecoding) to
            result.copy(fallbackReason = if (LocalVision.hybridEnabled(context)) "GPU vision encoder unavailable; photos on the CPU" else null)
    }

    /** Visual tokens per photo for this engine's turns (LocalVision.visualTokenBudget at load); null = the model's default. */
    @Volatile private var photoTokenBudget: Int? = null

    /** The loaded CPU engine encodes photos on the GPU (hybrid vision). */
    @Volatile var visionOnGpu: Boolean = false
        private set

    /**
     * LiteRT-LM 0.20 initializes the vision encoder with the engine: it can be neither loaded later nor released on its
     * own. The patched runtime's lazy vision will (LocalVision).
     */
    val lazyVisionSupported: Boolean = LiteRtLmPatches.LAZY_VISION

    /** The load may write the Adreno GPU weight cache (EngineLoadConfig.gpuWeightCache). */
    @Volatile private var gpuWeightCacheAllowed = true

    /** The loaded engine was created with a vision backend (the model has a vision encoder). */
    @Volatile private var hasVisionBackend = false

    /**
     * Loads the vision encoder now (patched runtime: conversations without a photo skip it, see
     * [buildConversationConfig]); true when it is ready. Stock runtime: it loads with the engine.
     */
    suspend fun ensureVision(): Boolean {
        if (!lazyVisionSupported) return engine != null && hasVisionBackend
        return operationMutex.withLock {
            val llm = mutex.withLock { engine } ?: return@withLock false
            if (!hasVisionBackend) return@withLock false
            if (LiteRtLmPatches.visionLoaded(llm) == true) return@withLock true
            val started = System.currentTimeMillis()
            runCatching {
                withContext(Dispatchers.IO) {
                    llm.createConversation(LiteRtLmPatches.withVision(ConversationConfig(prefillPrefaceOnInit = false), enabled = true)).close()
                }
            }.onFailure { Log.w(TAG, "Vision encoder preload failed: ${compactError(it)}") }
            LiteRtBenchProbe.lastVisionLoadMs = System.currentTimeMillis() - started
            Log.i(TAG, "Vision encoder loaded in ${LiteRtBenchProbe.lastVisionLoadMs} ms (${if (visionOnGpu) "GPU, hybrid" else "engine backend"})")
            LiteRtLmPatches.visionLoaded(llm) == true
        }
    }

    /** Releases only the vision encoder (patched runtime); false when nothing was released. */
    suspend fun releaseVision(): Boolean {
        if (!lazyVisionSupported) return false
        return operationMutex.withLock {
            val llm = mutex.withLock { engine } ?: return@withLock false
            runCatching { withContext(Dispatchers.IO) { LiteRtLmPatches.releaseVision(llm) } }.getOrDefault(false)
                .also { if (it) Log.i(TAG, "Released the vision encoder (the text model stays)") }
        }
    }

    /** The vision encoder is loaded apart from the engine and can be released on its own (read without the lock). */
    fun visionReleasable(): Boolean {
        if (!lazyVisionSupported || !hasVisionBackend) return false
        val llm = engine ?: return false
        return runCatching { LiteRtLmPatches.visionLoaded(llm) == true }.getOrDefault(false)
    }

    /** Vision encoder loaded now (patched runtime), else null. */
    fun visionLoaded(): Boolean? = engine?.let { runCatching { LiteRtLmPatches.visionLoaded(it) }.getOrNull() }

    /** SystemClock.elapsedRealtime() of the last request with a photo (0: none since the load). */
    @Volatile var lastVisionUseMs: Long = 0L
        private set

    /** MTP is always off on a CPU engine (LocalMtpResolver.usedOn; LiteRT-LM #4641); also overrides the runtime default. */
    private fun cpuMtp(requested: Boolean?): Boolean {
        if (requested != false) Log.i(TAG, "MTP off on the CPU (requested=$requested): MTP + clones fail turns and leak there (LiteRT-LM #4641)")
        return false
    }

    private fun resolveAutomaticMtp(modelPath: String, config: EngineLoadConfig): EngineLoadConfig {
        if (config.speculativeDecoding != null) return config
        val installed = LocalModelStorageRepository.listInstalled(context)
            .firstOrNull { it.absolutePath == modelPath }
            ?: return config
        val file = File(modelPath)
        val supported = supportsSpeculativeDecoding(modelPath)
        val mode = LocalMtpSettingsRepository.getMode(context, installed.id)
        val recommendation = LocalMtpSettingsRepository.cachedRecommendation(
            context = context,
            modelId = installed.id,
            backend = config.computeBackend,
            modelSignature = LocalMtpSettingsRepository.modelSignature(
                path = file.absolutePath,
                sizeBytes = file.length(),
                lastModifiedMs = file.lastModified(),
            ),
        )
        val wanted = LocalMtpResolver.resolve(
            mode = mode, supported = supported, cachedRecommendation = recommendation, backend = config.computeBackend,
            gpuAutoOn = QuestionRouting.gpuMtp[context],
        )
        return config.copy(
            speculativeDecoding = if (LocalMtpResolver.usedOn(config.computeBackend)) wanted else cpuMtp(wanted),
        )
    }

    private fun initializeGpuWithFallback(
        modelPath: String,
        config: EngineLoadConfig,
    ): Pair<Engine, EngineLoadResult> {
        return runCatching {
            // Photos are encoded on the GPU too: the CPU vision encoder took 5.4–8.7 s per photo on the
            // Fold6 vs 2.2–2.4 s on the GPU. The audio encoder stays on CPU threads, as on the NPU path.
            createInitializedEngine(
                modelPath = modelPath,
                backend = Backend.GPU(),
                visionBackend = if (LiteRtBenchProbe.noVision) null else Backend.GPU(),
                audioBackend = Backend.CPU(config.cpuThreads),
                maxNumTokens = config.contextSize,
                speculativeDecoding = config.speculativeDecoding,
            ) to EngineLoadResult(
                activeBackend = LocalComputeBackend.GPU,
                activeGpuLayers = config.gpuLayers.coerceAtLeast(0),
                speculativeDecodingEnabled = config.speculativeDecoding,
            )
        }.recoverCatching { gpuMediaErr ->
            Log.w(TAG, "LiteRT media backend failed on GPU: ${compactError(gpuMediaErr)}", gpuMediaErr)
            createInitializedEngine(
                modelPath = modelPath,
                backend = Backend.GPU(),
                visionBackend = null,
                audioBackend = null,
                maxNumTokens = config.contextSize,
                speculativeDecoding = config.speculativeDecoding,
            ) to EngineLoadResult(
                activeBackend = LocalComputeBackend.GPU,
                activeGpuLayers = config.gpuLayers.coerceAtLeast(0),
                fallbackReason =
                    "LiteRT GPU audio/vision backend mismatch (${compactError(gpuMediaErr)}). " +
                        "Continuing with GPU text acceleration.",
                speculativeDecodingEnabled = config.speculativeDecoding,
            )
        }.recoverCatching { gpuErr ->
            Log.w(TAG, "LiteRT GPU unavailable, falling back to CPU: ${compactError(gpuErr)}", gpuErr)
            val mtp = cpuMtp(config.speculativeDecoding)
            createInitializedEngine(
                modelPath = modelPath,
                backend = Backend.CPU(config.cpuThreads),
                visionBackend = Backend.CPU(config.cpuThreads),
                audioBackend = Backend.CPU(config.cpuThreads),
                maxNumTokens = config.contextSize,
                speculativeDecoding = mtp,
            ) to EngineLoadResult(
                activeBackend = LocalComputeBackend.CPU,
                activeGpuLayers = 0,
                fallbackReason = "LiteRT GPU unavailable (${compactError(gpuErr)}). Fell back to CPU.",
                speculativeDecodingEnabled = mtp,
            )
        }.getOrThrow()
    }

    private fun initializeNpuWithFallback(
        modelPath: String,
        config: EngineLoadConfig,
    ): Pair<Engine, EngineLoadResult> {
        // A package compiled for one SoC's NPU cannot run on GPU/CPU, so report the NPU error.
        val target = LiteRtNpuSupport.compiledTarget(modelPath)
        val npuOnly = target != null
        return runCatching {
            val npu = LiteRtNpuSupport.status(context).let { status ->
                // Normally fetched with the model (or by NpuRuntimePrefetch); last resort if both failed.
                val hexagon = status.hexagon
                if (status.available || !status.skelDownloadable || hexagon == null) return@let status
                Log.w(TAG, "Hexagon $hexagon NPU library missing at load; downloading it now")
                runCatching { QnnSkels.ensure(context, hexagon) }
                    .onFailure { Log.w(TAG, "NPU library download at load failed: ${compactError(it)}") }
                LiteRtNpuSupport.status(context)
            }
            check(npu.available) { npu.reason }
            if (target != null) {
                check(target.vendor == npu.vendor && target.socModel == npu.socModel) {
                    "model is compiled for ${target.vendor.label} ${target.socModel}, this phone is ${npu.vendor?.label.orEmpty()} ${npu.socModel}"
                }
            }
            applyNpuExecutorDefaults()
            val npuBackend = Backend.NPU(nativeLibraryDir = LiteRtNpuSupport.dispatchDir(context, npu))
            createInitializedEngine(
                modelPath = modelPath,
                backend = npuBackend,
                visionBackend = Backend.GPU(),
                audioBackend = Backend.CPU(config.cpuThreads),
                maxNumTokens = config.contextSize,
                speculativeDecoding = config.speculativeDecoding,
            ) to EngineLoadResult(
                activeBackend = LocalComputeBackend.NPU_EXPERIMENTAL,
                activeGpuLayers = 0,
                speculativeDecodingEnabled = config.speculativeDecoding,
            )
        }.recoverCatching { npuErr ->
            if (npuOnly) throw IllegalStateException("NPU model could not start: ${compactError(npuErr)}", npuErr)
            Log.w(TAG, "LiteRT NPU unavailable; trying GPU: ${compactError(npuErr)}", npuErr)
            val gpu = initializeGpuWithFallback(modelPath, config.copy(computeBackend = LocalComputeBackend.GPU))
            val reason = buildString {
                append("LiteRT NPU unavailable (${compactError(npuErr)}). ")
                append("Fell back to ${gpu.second.activeBackend.label}.")
                gpu.second.fallbackReason?.takeIf { it.isNotBlank() }?.let { append(" $it") }
            }
            gpu.first to gpu.second.copy(fallbackReason = reason)
        }.getOrThrow()
    }

    @OptIn(ExperimentalApi::class)
    private fun createInitializedEngine(
        modelPath: String,
        backend: Backend,
        visionBackend: Backend?,
        audioBackend: Backend?,
        maxNumTokens: Int,
        speculativeDecoding: Boolean?,
    ): Engine {
        // Text-only bundles (custom exports, fine-tunes) must not get media backends.
        val media = LiteRtMediaSupportCache.mediaSupport(context, modelPath)
        val vision = visionBackend?.takeIf { media?.vision != false }
        val audio = audioBackend?.takeIf { media?.audio != false }
        audioEncoderReady = audio == null || vision == null
        audioSucceededSinceLoad = false
        Log.i(
            TAG,
            "Initializing LiteRT engine backend=${backend.javaClass.simpleName} " +
                "vision=${vision?.javaClass?.simpleName ?: "none"} " +
                "audio=${audio?.javaClass?.simpleName ?: "none"} " +
                "maxTokens=$maxNumTokens mtp=$speculativeDecoding",
        )
        hasVisionBackend = vision != null
        photoTokenBudget = if (vision != null) LocalVision.visualTokenBudget(context) else null
        LiteRtBenchProbe.visualTokenBudget = photoTokenBudget
        val config = LiteRtLmPatches.withGpuWeights(
            EngineConfig(
                modelPath = modelPath,
                backend = backend,
                visionBackend = vision,
                audioBackend = audio,
                maxNumTokens = maxNumTokens.coerceAtLeast(1024),
                cacheDir = weightCacheDir,
            ),
            convertWeightsOnGpu = if (backend is Backend.GPU && weightCacheDir != NO_CACHE_DIR && gpuWeightCacheAllowed && GpuWeightCache.adrenoCacheOn(context)) false else null,
        )
        val created = synchronized(engineCreationLock) {
            val previous = ExperimentalFlags.enableSpeculativeDecoding
            try {
                ExperimentalFlags.enableSpeculativeDecoding = speculativeDecoding
                val initStart = System.currentTimeMillis()
                Log.i(TAG, "BENCH engine initialize start")
                Engine(config).also { it.initialize() }.also {
                    LiteRtBenchProbe.lastInitializeMs = System.currentTimeMillis() - initStart
                    Log.i(TAG, "BENCH engine initialize done in ${LiteRtBenchProbe.lastInitializeMs} ms")
                }
            } finally {
                ExperimentalFlags.enableSpeculativeDecoding = previous
            }
        }
        // Question routing reads this: a load without the audio encoder keeps spoken questions on speech-to-text.
        LocalModelAudioInput.recordEngineLoad(modelPath, withAudio = audio != null)
        if (media != null || (vision == null && audio == null)) return created
        // The runtime could not report modalities (0.16): media backends initialize
        // but a text-only bundle fails on the first conversation. Probe once, cheaply.
        val missingEncoder = runCatching {
            created.createConversation(ConversationConfig(prefillPrefaceOnInit = false)).close()
        }.exceptionOrNull()?.takeIf { MISSING_MEDIA_ENCODER.containsMatchIn(it.message.orEmpty()) }
            ?: return created
        Log.w(TAG, "LiteRT bundle has no media encoder; reloading text-only: ${compactError(missingEncoder)}")
        created.close()
        return createInitializedEngine(modelPath, backend, null, null, maxNumTokens, speculativeDecoding)
    }

    /**
     * Prefills the one part of a photo question that has arrived (its single photo, or its recording when [config] has
     * no photo) into a conversation kept for the question's request with the same system turn and sampler. Returns
     * false when nothing was prepared.
     *
     * A glasses question's part ([GenerationConfig.cacheSystemTurn]: the decided photo question, which has the spoken
     * questions' system turn) starts from that system turn already prepared ([FirstPartPlan]): a clone of the CPU root
     * (primed, or restored from its saved state) or the GPU/NPU spare. Only the photo (or recording) is prefilled then,
     * as a user turn whose short reply ("OK.") the model writes. Before 2026-12-07 every first part prefilled the
     * whole system turn again in a fresh conversation (A35 CPU: ~650 tokens, ~3.3 s more, beside the speaker check and
     * recording). Without a prepared system turn (a chat or classic photo question, no spare yet, NPU clone) it is the
     * fresh conversation as before, with the part and a fixed "OK." prefilled with the system turn.
     */
    suspend fun prepareFirstPart(config: GenerationConfig): Boolean = operationMutex.withLock {
        val image = config.imagePaths.singleOrNull()?.trim()?.takeIf { File(it).isFile }
        val audio = config.audioPath?.trim()?.takeIf { image == null && File(it).isFile }
        if (image == null && audio == null) return@withLock false
        // The question's own conversation replaces any open one; closing it first avoids the GPU KV-cache copy.
        val (llm, backend) = mutex.withLock { closeConversationLocked(); engine to activeLoadResult?.activeBackend }
        if (llm == null) return@withLock false
        val started = System.currentTimeMillis()
        val plan = FirstPartPlan.choose(
            backend = backend, cacheSystemTurn = config.cacheSystemTurn, promptCache = primedFirstPart && promptCacheEnabled,
            recurrentState = recurrentStateModel, cloneAvailable = CONVERSATION_CLONE_AVAILABLE && rootCacheUsable,
            longSystemTurn = config.systemInstruction.orEmpty().trim().length >= MIN_CACHED_SYSTEM_CHARS,
        )
        // Anything but the spare itself closes it (a second open conversation would copy the GPU KV cache on switch).
        val primed = when (plan) {
            FirstPartPlan.Source.CLONE -> runCatching { cloneOfPrimedRoot(llm, config) }.getOrNull()
            FirstPartPlan.Source.SPARE -> takeSpare(config)
            FirstPartPlan.Source.FRESH -> null
        }
        if (plan != FirstPartPlan.Source.SPARE) mutex.withLock { closeSpareLocked() }
        val onPrimed = primed?.let { prefillPartOnPrimed(it, image, audio, config) }
        val source = if (onPrimed != null) plan.name.lowercase(Locale.US) else "fresh"
        val conversation = onPrimed ?: runCatching {
            withContext(Dispatchers.IO) {
                llm.createConversation(
                    buildConversationConfig(
                        config,
                        prefillPreface = true,
                        preparedTurn = firstPartMessages(image, audio, config.turnContext, config.photoNote),
                        withImage = image != null,
                    ),
                )
            }
        }.onFailure { Log.w(TAG, "Prefill of the first part failed; the question processes it then: ${compactError(it)}") }
            .getOrNull() ?: return@withLock false
        mutex.withLock {
            closePreparedPartLocked()
            preparedPart = PreparedPart(rootKey(config), image, audio, conversation)
        }
        val ms = System.currentTimeMillis() - started
        LiteRtBenchProbe.firstPartSource = source
        LiteRtBenchProbe.lastFirstPartMs = ms
        Log.i(TAG, "Prefilled the ${if (image != null) "photo" else "recording"} before the other part in $ms ms (start=$source, plan=$plan)")
        true
    }

    /**
     * Sends the first part into [primed] (a conversation that holds the question's system turn) as a user turn, and
     * lets the model write its short acknowledgement (at most [FIRST_PART_ACK_MAX_TOKENS] tokens; a capped reply keeps
     * the conversation usable). Returns [primed], or null after closing it when the turn failed.
     */
    private suspend fun prefillPartOnPrimed(primed: Conversation, image: String?, audio: String?, config: GenerationConfig): Conversation? {
        val ack = StringBuilder()
        return runCatching {
            withContext(Dispatchers.IO) {
                primed.streamTurn(
                    Contents.of(firstPartContents(image, audio, config.turnContext, config.photoNote, askForAck = true)),
                    maxOutputToken = FIRST_PART_ACK_MAX_TOKENS,
                ).collect { message -> extractText(message).takeIf { it.isNotEmpty() }?.let { ack.append(incrementalDelta(ack.toString(), it)) } }
            }
            LiteRtBenchProbe.firstPartAck = ack.toString()
            Log.i(TAG, "First part on the prepared system turn, reply shape=${DecideOncePrompt.shape(ack.toString())}")
            primed
        }.onFailure {
            Log.w(TAG, "First part on the prepared system turn failed; prefilling it with the system turn: ${compactError(it)}")
            mutex.withLock { closeWhenIdle(primed) }
        }.getOrNull()
    }

    /** The prepared conversation when [config] is its question, else null (a stale one is closed). */
    private suspend fun takePreparedPart(config: GenerationConfig): PreparedPart? = mutex.withLock {
        val prepared = preparedPart ?: return@withLock null
        preparedPart = null
        val images = config.imagePaths.map(String::trim)
        val matches = prepared.key == rootKey(config) && when {
            prepared.imagePath != null -> images == listOf(prepared.imagePath)
            else -> config.audioPath?.trim() == prepared.audioPath
        }
        if (matches) prepared else {
            closeWhenIdle(prepared.conversation)
            null
        }
    }

    private suspend fun closePreparedPartLocked() {
        preparedPart?.let { closeWhenIdle(it.conversation) }
        preparedPart = null
    }

    override suspend fun unloadModel() = operationMutex.withLock {
        spareJob?.cancel()
        mutex.withLock {
            Log.i(TAG, "Unloading LiteRT model ${modelPath.orEmpty()}")
            closeConversationLocked()
            closeRootLocked()
            closePreparedPartLocked()
            closeSpareLocked()
            closeEngineLocked()
            modelPath = null
            activeLoadConfig = null
            activeLoadResult = null
        }
    }

    /**
     * Model residency (test flag): gives back the primed prompt caches (GPU/NPU spare, CPU clone root, a prepared
     * photo part) and keeps the engine. The next spoken question prefills its system turn itself and schedules a new
     * spare after it, as after a load. Waits for a running request (operationMutex). Returns whether anything was held.
     */
    suspend fun releasePromptCaches(): Boolean = operationMutex.withLock {
        spareJob?.cancel()
        mutex.withLock {
            val held = spare != null || primedRoot != null || preparedPart != null
            closeRootLocked()
            closePreparedPartLocked()
            closeSpareLocked()
            if (held) Log.i(TAG, "Released the primed prompt caches (model residency)")
            held
        }
    }

    /** A primed spare, clone root or prepared photo part is held (read without the lock). */
    fun promptCachesHeld(): Boolean = spare != null || primedRoot != null || preparedPart != null

    /** A photo question's prepared first part waits for its question (read without the lock; model residency). */
    fun preparedPartHeld(): Boolean = preparedPart != null

    /**
     * The glasses questions' prepared system turn is held: the spare or clone root primed with the current decision
     * key (read without the lock). False before any question or prime set that key.
     */
    fun decisionCacheHeld(): Boolean {
        val key = decisionKey ?: return false
        return spare?.key == key || primedRoot?.key == key
    }

    override suspend fun generate(config: GenerationConfig, onToken: (String) -> Unit): GenerationResult = run {
        LiteRtBenchProbe.turnStarted(System.nanoTime())
        if (config.cacheSystemTurn && config.session?.continueExisting != true) decisionKey = rootKey(config)
        if (config.imagePaths.isNotEmpty()) lastVisionUseMs = android.os.SystemClock.elapsedRealtime()
        generateLocked(config, onToken)
    }

    private suspend fun generateLocked(config: GenerationConfig, onToken: (String) -> Unit): GenerationResult = operationMutex.withLock {
        LiteRtBenchProbe.tLockedNs = System.nanoTime()
        var emitted = false
        try {
            generateSerialized(config) { emitted = true; onToken(it) }
        } catch (error: Throwable) {
            // Observed on the AVD after every install/update: the audio encoder's XNNPack delegate
            // "failed to prepare" on the first audio request while its weight cache is being written;
            // the same engine succeeds afterwards. Retry that one case once, before any output.
            fun firstAudioFailure(e: Throwable) = !config.audioPath.isNullOrBlank() && !audioSucceededSinceLoad && !emitted &&
                e.message.orEmpty().contains("audio_litert_compiled_model_executor")
            if (!firstAudioFailure(error)) throw error
            Log.w(TAG, "LiteRT audio encoder failed on its first request after load; retrying")
            kotlinx.coroutines.delay(FIRST_AUDIO_RETRY_DELAY_MS)
            // On the 16 KB-page AVD a process that rebuilds the XNNPack weight cache ("remap failed: Bad
            // address") keeps a broken audio encoder (executor.cc:817) even in a fresh engine; reloading
            // without the weight cache fixes it but needs ~3 GB more RAM (killed by lmkd), so fail cleanly.
            generateSerialized(config) { emitted = true; onToken(it) }
        }
    }

    override suspend fun score(userPrompt: String, labels: List<String>): DecisionLogits = operationMutex.withLock {
        check(BuildConfig.LITERT_DECISION_PROTOTYPE) { "LiteRT decision prototype is disabled" }
        mutex.withLock { closeSpareLocked() }
        withContext(Dispatchers.IO) {
            val llm = mutex.withLock { engine } ?: error("LiteRT engine is not initialized")
            LiteRtDecisionBinding.score(llm, renderDecisionPrompt(llm, userPrompt), labels)
        }
    }

    /** Exact text scored for [userPrompt]; exposed for HIL prompt-rendering diagnostics. */
    suspend fun renderedDecisionPrompt(userPrompt: String): String = operationMutex.withLock {
        mutex.withLock { closeSpareLocked() }
        withContext(Dispatchers.IO) {
            renderDecisionPrompt(mutex.withLock { engine } ?: error("LiteRT engine is not initialized"), userPrompt)
        }
    }

    @OptIn(ExperimentalApi::class)
    private fun renderDecisionPrompt(llm: Engine, userPrompt: String): String {
        // Render with the model's own template, including BOS/assistant prefix.
        // Rendering performs no prefill and the temporary conversation is closed
        // before allocating the actual decision context on the same engine.
        val rendered = llm.createConversation(
            LiteRtLmPatches.withVision(
                ConversationConfig(
                    prefillPrefaceOnInit = false,
                    thinkingConfig = ThinkingConfig(enableThinking = false),
                ),
                enabled = false,
            ),
        ).use { conversation ->
            conversation.renderMessageIntoString(
                Message.user(Contents.of(userPrompt)),
                mapOf("enable_thinking" to false),
            )
        }
        return rendered + "⊲"
    }

    private suspend fun generateSerialized(config: GenerationConfig, onToken: (String) -> Unit): GenerationResult {
        Log.i(
            TAG,
            "generate promptChars=${config.prompt.length} images=${config.imagePaths.size} " +
                "hasAudio=${!config.audioPath.isNullOrBlank()} maxTokens=${config.maxTokens}",
        )
        val llm = mutex.withLock {
            engine ?: throw IllegalStateException("LiteRT engine is not initialized")
        }
        val hasAudio = !config.audioPath.isNullOrBlank()
        val session = config.session
        val turnTokens = estimateTurnTokens(config)
        val conversation: Conversation
        var prepared: PreparedPart? = null
        if (session?.continueExisting == true) {
            conversation = mutex.withLock {
                val open = activeConversation
                if (open == null || sessionKey != session.key) {
                    throw SessionUnavailableException("No open session '${session.key}'")
                }
                val contextSize = activeLoadConfig?.contextSize ?: DEFAULT_CONTEXT_TOKENS
                sessionTokens = runCatching { open.getTokenCount() }.getOrDefault(sessionTokens)
                if (sessionTokens + turnTokens + SESSION_REPLY_RESERVE_TOKENS > contextSize) {
                    Log.i(TAG, "Session '${session.key}' is full (~$sessionTokens + $turnTokens of $contextSize tokens)")
                    closeConversationLocked()
                    throw SessionUnavailableException("Session '${session.key}' would exceed the context")
                }
                open
            }
        } else {
            // A new conversation: the open one (a kept spoken conversation) is closed first. While two are alive the
            // GPU executor copies the KV cache on every switch (Device Run 2026-11-23, S24 Ultra GPU: a photo question
            // asked with the previous question's conversation still open, first token 2.7 s instead of 1.7 s).
            mutex.withLock { closeConversationLocked() }
            if (!audioEncoderReady && !hasAudio && config.imagePaths.isNotEmpty()) primeAudioEncoder(llm)
            prepared = takePreparedPart(config)
            // Only a glasses question may take the spare; anything else closes it (two open conversations would copy the
            // GPU KV cache on every switch) and it is primed again after that turn (rePrimeAfterOtherTurn).
            val spareConversation = if (prepared == null && config.cacheSystemTurn) takeSpare(config) else mutex.withLock { closeSpareLocked(); null }
            // Bench branch: same order as before (prepared, spare, clone, fresh), with the source recorded.
            val cloned = if (prepared?.conversation == null && spareConversation == null) cloneOfPrimedRoot(llm, config) else null
            conversation = prepared?.conversation ?: spareConversation ?: cloned ?: withContext(Dispatchers.IO) {
                llm.createConversation(
                    buildConversationConfig(
                        config,
                        preparedTurn = config.history.map { if (it.fromUser) Message.user(Contents.of(it.text)) else Message.model(it.text) }
                            .takeIf { it.isNotEmpty() },
                    ),
                )
            }
            val source = when {
                prepared?.conversation != null -> "prepared"
                spareConversation != null -> "spare"
                cloned != null -> "clone"
                else -> "fresh"
            }
            LiteRtBenchProbe.conversationSource = source
            Log.i(TAG, "BENCH conversation source=$source")
            LiteRtBenchProbe.tConversationReadyNs = System.nanoTime()
            mutex.withLock {
                closeConversationLocked()
                activeConversation = conversation
                if (session != null) {
                    sessionKey = session.key
                    sessionTokens = tokenizeEstimate(config.systemInstruction.orEmpty())
                }
            }
        }
        cancelRequested = false
        var keepSession = session != null
        var replyTokens = 0
        return try {
            suspend fun runTurn() = withContext(Dispatchers.IO) {
                val userContents = buildUserContents(config, prepared)
                val decideOnce = config.decideOnce
                if (decideOnce != null) {
                    generateDecideOnce(conversation, config, userContents, decideOnce, onToken)
                } else {
                    generateFromConversation(conversation, config.prompt, userContents, onToken, config.maxTokens)
                }
            }
            val text = runTurn()
            if (hasAudio) {
                audioEncoderReady = true
                audioSucceededSinceLoad = true
            }
            replyTokens = tokenizeEstimate(text)
            val held = if (session != null) runCatching { conversation.getTokenCount() }.getOrNull() else null
            GenerationResult(text = text, tokenCount = replyTokens, sessionTokens = held)
        } catch (t: Throwable) {
            // LiteRT-LM fails every later message of a cancelled conversation ("Task cancelled"), so a stopped
            // or failed turn ends the session; spoken decisions in a session finish instead of being cancelled.
            keepSession = false
            Log.e(TAG, "LiteRT generation failed (cancelled=$cancelRequested)", t)
            throw t
        } finally {
            withContext(NonCancellable) { mutex.withLock {
                if (activeConversation === conversation) {
                    if (keepSession) {
                        sessionTokens = runCatching { conversation.getTokenCount() }.getOrDefault(sessionTokens + turnTokens + replyTokens)
                        Log.i(TAG, "Session '${session?.key}' open, $sessionTokens tokens")
                    } else {
                        closeConversationLocked()
                    }
                }
            } }
            val kept = conversation.takeIf { keepSession }
            if (config.cacheSystemTurn) scheduleSpare(config, sessionConversation = kept) else rePrimeAfterOtherTurn(kept)
        }
    }

    /**
     * Estimated prompt tokens of one turn: Gemma 4 audio is 25 tokens per second (16 kHz mono PCM16 WAV), an
     * image about 280, text about 1.5 per word; a small allowance covers the turn's template tokens.
     */
    private fun estimateTurnTokens(config: GenerationConfig): Int {
        val audio = config.audioPath?.trim()?.takeIf { it.isNotBlank() }?.let { path ->
            val bytes = File(path).length().coerceAtLeast(44L) - 44L
            (bytes / 32_000.0 * AUDIO_TOKENS_PER_SECOND).toInt() + 4
        } ?: 0
        return audio + config.imagePaths.size * IMAGE_TOKENS + tokenizeEstimate(config.prompt) +
            tokenizeEstimate(config.session?.note.orEmpty()) + 8
    }

    /**
     * LiteRT-LM 0.18: once the vision encoder has run in an engine, its audio encoder fails to
     * prepare (XNNPack "failed to prepare", audio_litert_compiled_model_executor.cc:887);
     * audio that ran first keeps working. So run audio once, on a short silent clip, before
     * the engine's first image request.
     */
    /**
     * Runs a short silent clip through the loaded model's audio encoder. The first spoken question pays the audio
     * path's start-up otherwise: ~3 s the first time on a phone (filled once, by the download's "Optimizing" step) and
     * ~1-1.5 s after every load (Device Run FirstAudioLatencyTest, Tab S10+ / S24 Ultra GPU: first question after a
     * reload 5.1 / 4.6 s, after the next reload 1.9 / 2.0 s, warm 0.4-0.9 s). Called after each load in the
     * background, so a question asked meanwhile waits for it instead of paying it itself.
     */
    suspend fun warmUpAudio() = operationMutex.withLock {
        val (llm, path) = mutex.withLock { engine to modelPath }
        if (llm == null || path == null) return@withLock
        if (LiteRtMediaSupportCache.mediaSupport(context, path)?.audio == false) return@withLock
        primeAudioEncoder(llm)
    }

    private suspend fun primeAudioEncoder(llm: Engine) = withContext(Dispatchers.IO) {
        mutex.withLock { closeSpareLocked() }
        val start = System.currentTimeMillis()
        runCatching {
            val silence = File(LiteRtCacheFiles.dir(context), LiteRtCacheFiles.AUDIO_PRIME_FILE)
            if (!silence.isFile) silence.writeBytes(silentWav(samples = 8_000))
            val primer = llm.createConversation(LiteRtLmPatches.withVision(ConversationConfig(), enabled = false))
            try {
                primer.streamTurn(Contents.of(listOf(Content.AudioFile(silence.absolutePath), Content.Text(".")))).take(1).collect()
            } finally {
                closeWhenIdle(primer)
            }
        }.onFailure { Log.w(TAG, "LiteRT audio encoder priming failed: ${compactError(it)}", it) }
        audioEncoderReady = true
        Log.i(TAG, "Primed LiteRT audio encoder in ${System.currentTimeMillis() - start} ms")
        LiteRtBenchProbe.lastAudioWarmMs = System.currentTimeMillis() - start
        LiteRtBenchProbe.audioWarmDone = true
    }

    /** Raw timings of [speedProbe]; null fields: the step did not run. */
    data class SpeedProbeTimings(
        val backend: LocalComputeBackend?,
        val visionBackend: String?,
        val hearsAudio: Boolean,
        val recurrent: Boolean,
        /** A one-word prompt first: the fixed cost of a turn (and any first-inference set-up) and its tokens. */
        val baseTokens: Int,
        val basePrefillMs: Long,
        val promptTokens: Int,
        val prefillMs: Long,
        val decodeTokens: Int,
        val decodeMs: Long,
        val audioClipMs: Long?,
        val audioMs: Long?,
        val imageTokens: Int?,
        val photoMs: Long?,
        val visionLoadMs: Long?,
        val probeMs: Long,
        val stopped: String?,
    )

    /**
     * The preparation step's speed probe (readiness/PhoneSpeed): bounded timings on fresh conversations of the loaded
     * model, never inside a question (it holds the operation lock, and [shouldStop] ends it between steps when a
     * question starts). Steps: a fixed short text prompt (prefill, then [SPEED_PROBE_DECODE_TOKENS] decoded tokens;
     * again four times longer when that prefill took under [SPEED_PROBE_LONG_BELOW_MS], so a fast phone's per-token rate
     * is not lost in a turn's fixed cost);
     * a 2 s silent clip (audio models: encoder + its prefill); a GPU vision encoder's first load (work the first photo
     * question would do otherwise); one small photo [photo] (vision encoder + visual-token prefill) when [photoStep]
     * allows it for the measured text speed. Greedy sampling.
     */
    suspend fun speedProbe(
        photo: File?,
        photoStep: (visionOnGpu: Boolean, backend: LocalComputeBackend?, imageTokens: Int, prefillTokPerS: Double) -> Boolean,
        shouldStop: () -> Boolean,
    ): SpeedProbeTimings? = operationMutex.withLock {
        val (llm, path, backend) = mutex.withLock { Triple(engine, modelPath, activeLoadResult?.activeBackend) }
        if (llm == null || path == null) return@withLock null
        val started = System.currentTimeMillis()
        // A probe turn next to a primed GPU spare would copy the KV cache on every switch; the spare is primed again after.
        mutex.withLock { closeSpareLocked() }
        val media = LiteRtMediaSupportCache.mediaSupport(context, path)
        val hearsAudio = media?.audio != false
        val withVision = hasVisionBackend && media?.vision != false
        val sampler = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0, seed = 0)
        var stopped: String? = null

        /** One turn on a new conversation: send -> first token (ms), first -> last token (ms), messages with text. */
        suspend fun timedTurn(contents: Contents, maxOutput: Int, vision: Boolean, system: String?): Triple<Long, Long, Int> = withContext(Dispatchers.IO) {
            val config = ConversationConfig(systemInstruction = Contents.of(system.orEmpty()), samplerConfig = sampler)
            val conversation = llm.createConversation(LiteRtLmPatches.withVision(config, enabled = vision))
            try {
                val sent = System.nanoTime()
                var first = 0L
                var last = 0L
                var messages = 0
                conversation.streamTurn(contents, maxOutputToken = maxOutput).collect { message ->
                    if (extractText(message).isEmpty()) return@collect
                    val now = System.nanoTime()
                    if (first == 0L) first = now
                    last = now
                    messages++
                }
                if (first == 0L) { first = System.nanoTime(); last = first }
                lastProbeTokenCount = runCatching { conversation.getTokenCount() }.getOrDefault(-1)
                Triple((first - sent) / 1_000_000, (last - first) / 1_000_000, messages)
            } finally {
                closeWhenIdle(conversation)
            }
        }

        var baseTokens = 0
        var basePrefillMs = 0L
        var promptTokens = 0
        var prefillMs = 0L
        var decodeTokens = 0
        var decodeMs = 0L
        var audioMs: Long? = null
        var photoMs: Long? = null
        var imageTokens: Int? = null
        var visionLoadMs: Long? = null
        try {
            if (shouldStop()) return@withLock null
            fun tokensOf(turn: Triple<Long, Long, Int>, prompt: String) =
                (lastProbeTokenCount - turn.third).takeIf { lastProbeTokenCount > turn.third } ?: tokenizeEstimate("$SPEED_PROBE_SYSTEM $prompt")
            // One retry: a turn can fail right after the load's background work (the result is then the second try's).
            var text = runCatching {
                timedTurn(Contents.of(Content.Text(SPEED_PROBE_PROMPT)), SPEED_PROBE_DECODE_TOKENS + 1, vision = false, system = SPEED_PROBE_SYSTEM)
            }.getOrElse { first ->
                if (first is kotlinx.coroutines.CancellationException) throw first
                Log.w(TAG, "Speed probe text step failed once: ${compactError(first)}")
                kotlinx.coroutines.delay(500)
                timedTurn(Contents.of(Content.Text(SPEED_PROBE_PROMPT)), SPEED_PROBE_DECODE_TOKENS + 1, vision = false, system = SPEED_PROBE_SYSTEM)
            }
            var prompt = SPEED_PROBE_PROMPT
            if (text.first < SPEED_PROBE_LONG_BELOW_MS && !shouldStop()) {
                // A fast phone: this prefill is mostly a turn's fixed cost. The same prompt four times longer gives the
                // per-token rate (between the two) and that fixed cost.
                basePrefillMs = text.first
                baseTokens = tokensOf(text, prompt)
                prompt = List(4) { SPEED_PROBE_PROMPT }.joinToString(" ")
                text = timedTurn(Contents.of(Content.Text(prompt)), SPEED_PROBE_DECODE_TOKENS + 1, vision = false, system = SPEED_PROBE_SYSTEM)
            }
            prefillMs = text.first
            decodeMs = text.second
            decodeTokens = (text.third - 1).coerceAtLeast(0)
            promptTokens = tokensOf(text, prompt)
            val prefillRate = if (prefillMs > basePrefillMs && promptTokens > baseTokens) {
                (promptTokens - baseTokens) * 1000.0 / (prefillMs - basePrefillMs)
            } else if (prefillMs > 0) promptTokens * 1000.0 / prefillMs else 0.0

            if (hearsAudio) {
                if (shouldStop()) { stopped = "question"; throw ProbeStopped() }
                val clip = File(LiteRtCacheFiles.dir(context), LiteRtCacheFiles.SPEED_PROBE_AUDIO_FILE)
                if (!clip.isFile) clip.writeBytes(silentWav(samples = (SPEED_PROBE_AUDIO_MS * 16).toInt()))
                audioMs = timedTurn(Contents.of(listOf(Content.AudioFile(clip.absolutePath), Content.Text("."))), 1, vision = false, system = null).first
                audioEncoderReady = true
            }

            val tokens = photoTokenBudget ?: IMAGE_TOKENS
            val gpuVision = visionOnGpu || backend == LocalComputeBackend.GPU || backend == LocalComputeBackend.NPU_EXPERIMENTAL
            val measurePhoto = withVision && photo != null && photo.isFile && photoStep(visionOnGpu, backend, tokens, prefillRate)
            // A GPU vision encoder's first (cold) load compiles its GPU programs: done here, it is not paid by the first photo
            // question (S24 Ultra: first question's vision load 1.05 s after this step, 5.3 s without it on the Fold6).
            if (withVision && (gpuVision || measurePhoto) && lazyVisionSupported && LiteRtLmPatches.visionLoaded(llm) != true) {
                if (shouldStop()) { stopped = "question"; throw ProbeStopped() }
                val t = System.currentTimeMillis()
                runCatching {
                    withContext(Dispatchers.IO) {
                        llm.createConversation(LiteRtLmPatches.withVision(ConversationConfig(prefillPrefaceOnInit = false), enabled = true)).close()
                    }
                }
                visionLoadMs = System.currentTimeMillis() - t
            }
            if (measurePhoto) {
                if (shouldStop()) { stopped = "question"; throw ProbeStopped() }
                photoMs = timedTurn(Contents.of(listOf(Content.ImageFile(photo!!.absolutePath), Content.Text("."))), 1, vision = true, system = null).first
            }
            if (withVision) imageTokens = tokens
        } catch (_: ProbeStopped) {
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            stopped = "error: ${compactError(e)}"
            Log.w(TAG, "Speed probe step failed: ${compactError(e)}", e)
        } finally {
            withContext(NonCancellable) { rePrimeAfterOtherTurn(null) }
        }
        if (promptTokens <= 0) return@withLock null
        SpeedProbeTimings(
            backend = backend,
            visionBackend = when {
                !withVision -> null
                visionOnGpu || backend == LocalComputeBackend.GPU -> "GPU"
                else -> backend?.name ?: "CPU"
            },
            hearsAudio = hearsAudio, recurrent = recurrentStateModel,
            baseTokens = baseTokens, basePrefillMs = basePrefillMs,
            promptTokens = promptTokens, prefillMs = prefillMs, decodeTokens = decodeTokens, decodeMs = decodeMs,
            audioClipMs = SPEED_PROBE_AUDIO_MS.takeIf { audioMs != null }, audioMs = audioMs,
            imageTokens = imageTokens, photoMs = photoMs, visionLoadMs = visionLoadMs,
            probeMs = System.currentTimeMillis() - started, stopped = stopped,
        ).also { Log.i(TAG, "Speed probe: $it") }
    }

    private class ProbeStopped : Exception()

    /** Conversation.getTokenCount() after the last probe turn (-1 when unavailable). */
    @Volatile private var lastProbeTokenCount: Int = -1

    /** 16 kHz mono PCM16 WAV of [samples] zero samples. */
    private fun silentWav(samples: Int): ByteArray {
        val data = samples * 2
        return java.nio.ByteBuffer.allocate(44 + data).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + data); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(16_000); putInt(32_000)
            putShort(2); putShort(16)
            put("data".toByteArray()); putInt(data)
        }.array()
    }

    override suspend fun cancelGeneration() {
        val conv = mutex.withLock { activeConversation } ?: return
        cancelRequested = true
        withContext(Dispatchers.IO) {
            Log.i(TAG, "Cancelling active LiteRT generation")
            runCatching { conv.cancelProcess() }
        }
    }

    override suspend fun tokenizeCount(text: String): Int = tokenizeEstimate(text)
    override fun isModelLoaded(): Boolean = engine != null
    override fun loadedModelPath(): String? = modelPath

    /**
     * Decide-once turn ([DecideOnceRequest]): a short constrained decision turn writes the heard
     * question and a route label, then the same conversation answers, either after a tiny "answer
     * now" turn or after the photo. The question's audio is prefilled once and stays in the KV cache.
     */
    private suspend fun generateDecideOnce(
        conversation: Conversation,
        config: GenerationConfig,
        userContents: Contents?,
        request: DecideOnceRequest,
        onToken: (String) -> Unit,
    ): String {
        if (request.streamAnswer) return generateDecideOnceStreaming(conversation, config, userContents, request, onToken)
        val first = userContents?.contents.orEmpty().filterNot { it is Content.Text } +
            Content.Text(listOf(config.prompt, request.routingInstruction).filter { it.isNotBlank() }.joinToString("\n\n"))
        val started = System.currentTimeMillis()
        val decision = StringBuilder()
        conversation.streamTurn(
            Contents.of(first),
            maxOutputToken = DecideOncePrompt.DECISION_MAX_TOKENS,
            responseFormat = ResponseFormat.regex(DecideOncePrompt.RESPONSE_REGEX),
        ).collect { message ->
            val current = extractText(message)
            if (current.isNotBlank()) decision.append(incrementalDelta(decision.toString(), current))
        }
        Log.i(TAG, "Decide-once decision shape=${DecideOncePrompt.shape(decision.toString())}")
        val (route, labelled) = DecideOncePrompt.parseRouteOrAnswer(decision.toString())
        if (!labelled) Log.w(TAG, "Decide-once reply had no usable label; answering without the camera")
        val decisionMs = System.currentTimeMillis() - started
        Log.i(TAG, "Decide-once route=$route decisionMs=$decisionMs heardChars=${DecideOncePrompt.heardQuestion(decision.toString()).length}")
        request.onRoute(route, decisionMs)

        val second = if (route == DecideOnceRoute.ANSWER) {
            Contents.of(Content.Text(request.answerInstruction))
        } else {
            val image = request.imageWhenNeeded()?.let(::File)?.takeIf { it.isFile && it.length() > 0 }
            Log.i(TAG, "Decide-once camera turn image=${image != null}")
            if (image != null) {
                Contents.of(listOf(Content.ImageFile(image.absolutePath), Content.Text(request.imageInstruction)))
            } else {
                Contents.of(Content.Text(request.noImageInstruction))
            }
        }
        val answer = generateFromConversation(
            conversation, request.answerInstruction, second, DecideOncePrompt.labelStrippingSink(onToken),
        )
        return DecideOncePrompt.cleanAnswer(answer)
    }

    /** Streaming decide-once: see [DecideOnceRequest.streamAnswer]. */
    private suspend fun generateDecideOnceStreaming(
        conversation: Conversation,
        config: GenerationConfig,
        userContents: Contents?,
        request: DecideOnceRequest,
        onToken: (String) -> Unit,
    ): String = coroutineScope {
        val first = userContents?.contents.orEmpty().filterNot { it is Content.Text } +
            Content.Text(listOf(config.prompt, request.routingInstruction).filter { it.isNotBlank() }.joinToString("\n\n"))
        val started = System.currentTimeMillis()
        val raw = StringBuilder()
        val sink = DecideOncePrompt.labelStrippingSink(onToken)
        var route: DecideOnceRoute? = null
        var answerStart = 0
        var photo: kotlinx.coroutines.Deferred<String?>? = null
        conversation.streamTurn(Contents.of(first)).collect { message ->
            val current = extractText(message)
            if (current.isBlank()) return@collect
            val delta = incrementalDelta(raw.toString(), current)
            if (delta.isEmpty()) return@collect
            raw.append(delta)
            if (route != null) {
                if (route == DecideOnceRoute.ANSWER) sink(delta)
                return@collect
            }
            val text = raw.toString()
            val a = text.indexOf(DecideOncePrompt.ANSWER_LABEL)
            val b = text.indexOf(DecideOncePrompt.CAMERA_LABEL)
            val decided = when {
                b >= 0 && (a < 0 || b < a) -> DecideOnceRoute.CAMERA
                a >= 0 -> DecideOnceRoute.ANSWER
                else -> return@collect
            }
            route = decided
            val decisionMs = System.currentTimeMillis() - started
            Log.i(TAG, "Decide-once (streaming) route=$decided decisionMs=$decisionMs")
            request.onRoute(decided, decisionMs)
            if (decided == DecideOnceRoute.CAMERA) {
                photo = async { request.imageWhenNeeded() }
            } else {
                answerStart = a + DecideOncePrompt.ANSWER_LABEL.length
                text.substring(answerStart).takeIf { it.isNotEmpty() }?.let(sink)
            }
        }
        Log.i(TAG, "Decide-once (streaming) turn-1 shape=${DecideOncePrompt.shape(raw.take(48).toString())}")
        when (route) {
            DecideOnceRoute.ANSWER -> {
                val streamed = DecideOncePrompt.cleanAnswer(raw.substring(answerStart))
                if (streamed.isNotBlank()) {
                    streamed
                } else {
                    // The model obeyed "write nothing after the label": ask for the answer in turn 2.
                    DecideOncePrompt.cleanAnswer(
                        generateFromConversation(
                            conversation, request.answerInstruction, Contents.of(Content.Text(request.answerInstruction)),
                            DecideOncePrompt.labelStrippingSink(onToken),
                        ),
                    )
                }
            }
            null -> {
                // No label: whatever the model wrote after its "Q:" line is the answer.
                Log.w(TAG, "Decide-once (streaming) reply had no label; using it as the answer")
                request.onRoute(DecideOnceRoute.ANSWER, System.currentTimeMillis() - started)
                DecideOncePrompt.cleanAnswer(raw.toString()).also { if (it.isNotEmpty()) onToken(it) }
            }
            DecideOnceRoute.CAMERA -> {
                val image = photo?.await()?.let(::File)?.takeIf { it.isFile && it.length() > 0 }
                Log.i(TAG, "Decide-once (streaming) camera turn image=${image != null}")
                val second = if (image != null) {
                    Contents.of(listOf(Content.ImageFile(image.absolutePath), Content.Text(request.imageInstruction)))
                } else {
                    Contents.of(Content.Text(request.noImageInstruction))
                }
                DecideOncePrompt.cleanAnswer(
                    generateFromConversation(conversation, request.imageInstruction, second, DecideOncePrompt.labelStrippingSink(onToken)),
                )
            }
        }
    }

    private fun buildConversationConfig(
        config: GenerationConfig,
        prefillPreface: Boolean = false,
        /** The first part of a photo question, prefilled as an earlier exchange ([prepareFirstPart]). */
        preparedTurn: List<Message>? = null,
        /** [preparedTurn] holds a photo. */
        withImage: Boolean = false,
    ): ConversationConfig {
        val sampler = SamplerConfig(
            topK = config.topK.coerceIn(1, 200),
            topP = config.topP.coerceIn(0.0, 1.0),
            temperature = config.temperature.coerceIn(0.0, 2.0),
            seed = config.seed,
        )
        val conversationConfig = ConversationConfig(
            systemInstruction = Contents.of(config.systemInstruction?.trim().orEmpty()),
            initialMessages = preparedTurn ?: emptyList<Message>(),
            tools = emptyList<ToolProvider>(),
            samplerConfig = sampler,
            automaticToolCalling = true,
            enableResponseFormat = config.decideOnce != null,
            prefillPrefaceOnInit = prefillPreface,
        )
        // Patched runtime: only a conversation that starts with a photo loads the vision encoder at creation; a photo
        // sent later into a text/audio conversation (a [camera] reply, a spare reused by a photo question) loads it then.
        return LiteRtLmPatches.withVision(conversationConfig, enabled = withImage || config.imagePaths.isNotEmpty())
    }

    /**
     * The prefilled first part: the photo with a note that the question follows, or the recording (after the turn
     * context, the time) with a note that the photo follows; then, unless [photoTurnAck] is off, a one-word reply.
     * A decided photo question ([photoNote]) has its note with the photo instead of the note that asks for an answer
     * (its reply starts with a route tag).
     */
    private fun firstPartMessages(image: String?, audio: String?, turnContext: String?, photoNote: String? = null): List<Message> = buildList {
        add(Message.user(Contents.of(firstPartContents(image, audio, turnContext, photoNote, askForAck = false))))
        if (photoTurnAck) add(Message.model("OK."))
    }

    /** The first part's user turn; [askForAck]: the model writes the one-word reply itself ([prefillPartOnPrimed]). */
    private fun firstPartContents(image: String?, audio: String?, turnContext: String?, photoNote: String?, askForAck: Boolean): List<Content> {
        // The turn context (the time) goes into this first turn: placed right before the recording in the second
        // turn, it made Gemma answer the time instead of the question (Device Run 2026-11-23, pt-BR read_sign).
        val note = if (image != null) photoNote?.let { "$it $QUESTION_NEXT_NOTE" } ?: PHOTO_TURN_NOTE else QUESTION_BEFORE_PHOTO_NOTE
        return listOfNotNull(
            turnContext?.takeIf { it.isNotBlank() }?.let { Content.Text(it) },
            if (image != null) Content.ImageFile(File(image).absolutePath) else Content.AudioFile(File(audio!!).absolutePath),
            Content.Text(if (askForAck) "$note $ACK_ONLY_NOTE" else note),
        )
    }

    private fun extractText(message: Message): String {
        val chunks = message.contents.contents.mapNotNull { content ->
            when (content) {
                is Content.Text -> content.text
                else -> null
            }
        }
        return if (chunks.isNotEmpty()) chunks.joinToString(separator = "") else message.toString()
    }

    private suspend fun generateFromConversation(
        conversation: Conversation,
        prompt: String,
        userContents: Contents?,
        onToken: (String) -> Unit,
        /** LiteRT stops the reply itself at this length (no cancel, so a session stays usable). */
        maxOutputTokens: Int? = null,
    ): String {
        val contents = userContents ?: Contents.of(Content.Text(prompt))
        val assembled = StringBuilder()
        LiteRtBenchProbe.lastBenchmark = null
        LiteRtBenchProbe.tSendNs = System.nanoTime()
        conversation.streamTurn(contents, maxOutputToken = maxOutputTokens).collect { message ->
            val currentText = extractText(message)
            // Only skip empty chunks: a newline-only chunk ends a decision payload line ("[search] weather today\n").
            if (currentText.isEmpty()) return@collect
            LiteRtBenchProbe.messageNs += System.nanoTime()
            val delta = incrementalDelta(assembled.toString(), currentText)
            if (delta.isNotEmpty()) {
                assembled.append(delta)
                onToken(delta)
            }
        }
        // Bench branch: the turn's prefill/decode statistics (benchmark mode only).
        if (benchmarkEnabled()) {
            LiteRtBenchProbe.lastBenchmark = runCatching { benchmarkInfo(conversation) }
                .onFailure { Log.w(TAG, "BENCH no benchmark info: ${compactError(it)}") }.getOrNull()
        }
        return assembled.toString()
    }

    @OptIn(ExperimentalApi::class)
    private fun benchmarkEnabled(): Boolean = ExperimentalFlags.enableBenchmark

    @OptIn(ExperimentalApi::class)
    private fun benchmarkInfo(conversation: Conversation) = conversation.getBenchmarkInfo()

    private fun buildUserContents(config: GenerationConfig, prepared: PreparedPart? = null): Contents? {
        val skipImages = prepared?.imagePath != null
        val skipAudio = prepared?.audioPath != null
        val hasImage = config.imagePaths.isNotEmpty() && !skipImages
        val hasAudio = !config.audioPath.isNullOrBlank() && !skipAudio
        if (!hasImage && !hasAudio) {
            return config.turnContext?.takeIf { it.isNotBlank() }?.let { Contents.of(Content.Text("$it\n\n${config.prompt}")) }
        }
        val parts = ArrayList<Content>()
        // Context goes before the attachments (text after a recording reads as the question): the per-request
        // context (current time), then a session turn's note.
        config.turnContext?.takeIf { it.isNotBlank() && prepared == null }?.let { parts += Content.Text(it) }
        config.session?.note?.takeIf { it.isNotBlank() }?.let { parts += Content.Text(it) }
        config.imagePaths.takeUnless { skipImages }.orEmpty().forEach { rawPath ->
            val path = rawPath.trim()
            if (path.isBlank()) return@forEach
            val file = File(path)
            require(file.isFile && file.length() > 0) { "Image attachment is missing: $path" }
            parts += Content.ImageFile(file.absolutePath)
        }
        // A decided photo question: its note right after the photo, before the recording. (Its recording is never
        // prefilled first: ImageQuestionFlow decides on it alone then.)
        config.photoNote?.takeIf { it.isNotBlank() && hasImage && !skipAudio }?.let { parts += Content.Text(it) }
        config.audioPath?.trim()?.takeIf { it.isNotBlank() && !skipAudio }?.let { path ->
            val file = File(path)
            require(file.isFile && file.length() > 0) { "Audio attachment is missing: $path" }
            run {
                val ext = file.extension.lowercase(Locale.US)
                if (ext !in supportedAudioExtensions) {
                    throw IllegalArgumentException(
                        "Unsupported audio format '.$ext'. LiteRT-LM supports wav, mp3, and flac audio attachments.",
                    )
                }
                parts += Content.AudioFile(file.absolutePath)
            }
        }
        // The recording came first: this turn is the photo it asked about.
        if (skipAudio) parts += Content.Text(PHOTO_AFTER_QUESTION_NOTE)
        // A spoken question is the attachments alone; empty text adds nothing to the user turn.
        if (config.prompt.isNotBlank()) parts += Content.Text(config.prompt)
        return Contents.of(parts)
    }

    /**
     * [Conversation.sendMessageAsync] as a Flow whose cancellation also cancels the native turn (the library's
     * own Flow leaves the turn running when its collector stops), and which records the turn in [turns].
     */
    @OptIn(ExperimentalApi::class)
    private fun Conversation.streamTurn(
        contents: Contents,
        maxOutputToken: Int? = null,
        responseFormat: ResponseFormat? = null,
    ): Flow<Message> = callbackFlow {
        val conversation = this@streamTurn
        val ended = CompletableDeferred<Unit>()
        turns[conversation] = ended
        val callback = object : MessageCallback {
            override fun onMessage(message: Message) {
                trySend(message)
            }

            override fun onDone() {
                ended.complete(Unit)
                close()
            }

            override fun onError(throwable: Throwable) {
                ended.complete(Unit)
                close(throwable)
            }
        }
        try {
            // The photo budget is read from the global flag when the turn is sent (only sendMessage/sendMessageAsync pass
            // it; a conversation created with initial messages uses the model's default). Set only around this call, so
            // engine creation (where it would cap the vision signatures loaded) and other engines never see it.
            synchronized(ExperimentalFlags) {
                val previous = ExperimentalFlags.visualTokenBudget
                try {
                    // A budget set by the caller (instrumentation) wins over the engine's.
                    ExperimentalFlags.visualTokenBudget = previous ?: photoTokenBudget
                    conversation.sendMessageAsync(
                        contents, callback, emptyMap<String, Any>(), maxOutputToken = maxOutputToken, responseFormat = responseFormat,
                    )
                } finally {
                    ExperimentalFlags.visualTokenBudget = previous
                }
            }
        } catch (t: Throwable) {
            ended.complete(Unit) // Rejected before anything was scheduled.
            throw t
        }
        awaitClose {
            if (!ended.isCompleted) runCatching { conversation.cancelProcess() }
        }
    }

    /**
     * Closes [conversation] once its native turn has ended, cancelling a running one first ([turns]). A turn
     * that does not end within [TURN_END_TIMEOUT_MS] leaves the conversation open: a leak instead of a crash.
     */
    private suspend fun closeWhenIdle(conversation: Conversation) = withContext(NonCancellable) {
        val turn = turns[conversation]
        if (turn != null && !turn.isCompleted) {
            Log.w(TAG, "Closing a LiteRT conversation whose turn is still running; cancelling it first")
            // Cancelling reaches only the tasks queued so far; a prefill that had just finished still queues
            // its decode, so repeat until the turn reports its end.
            val ended = withTimeoutOrNull(TURN_END_TIMEOUT_MS) {
                while (!turn.isCompleted) {
                    runCatching { conversation.cancelProcess() }
                    withTimeoutOrNull(TURN_CANCEL_RETRY_MS) { turn.await() }
                }
            }
            if (ended == null) {
                Log.e(TAG, "LiteRT turn did not end within $TURN_END_TIMEOUT_MS ms; leaving its conversation open")
                return@withContext
            }
        }
        turns.remove(conversation)
        runCatching { conversation.close() }
    }

    /**
     * A clone of the primed conversation for [config]'s system turn (priming it first when the turn changed), or
     * null to create a fresh conversation: no clone API, NPU backend, short system turn, or a clone error.
     */
    private suspend fun cloneOfPrimedRoot(llm: Engine, config: GenerationConfig): Conversation? {
        val system = config.systemInstruction?.trim().orEmpty()
        // The root is the glasses questions' system turn: a chat, plugin or background turn neither clones nor replaces it.
        if (!config.cacheSystemTurn) return null
        if (!promptCacheEnabled || !CONVERSATION_CLONE_AVAILABLE || !rootCacheUsable || system.length < MIN_CACHED_SYSTEM_CHARS) return null
        // Photo turns stay fresh: their system turn is short (the image encoder dominates), a second key would evict
        // the spoken-decision root on every [camera] question, and the host research saw wording drift in clones
        // after image turns. A decided photo question ([GenerationConfig.photoNote]) has the spoken questions' system
        // turn, so it shares their root.
        if (config.imagePaths.isNotEmpty() && config.photoNote == null) return null
        // CPU only: on the GPU every clone after the first restores the full KV cache from host memory (0.19.1,
        // b/572018960), which cost ~2 s per question on the S24 Ultra and Tab S10+ (PromptCacheRouteTest,
        // 2026-11-23: first token 1.2 s fresh vs 3.1-3.7 s cached); the NPU executor cannot clone at all.
        if (mutex.withLock { activeLoadResult?.activeBackend } != LocalComputeBackend.CPU) return null
        val key = rootKey(config)
        val root = mutex.withLock { primedRoot }?.takeIf { it.key == key } ?: run {
            mutex.withLock { closeRootLocked() }
            val started = System.currentTimeMillis()
            // Patched runtime: the primed system turn saved by an earlier load (PromptStateFiles) is restored
            // instead of prefilled; any refusal (other system turn, maxNumTokens, runtime) falls back to the prefill.
            val (statePath, restored) = restorePrimedRoot(llm, config, key)
            // Never clone an unprimed (step 0) conversation: 0.19.1 then reuses another conversation's KV.
            val primed = restored ?: runCatching {
                withContext(Dispatchers.IO) {
                    llm.createConversation(buildConversationConfig(config, prefillPreface = true))
                }
            }.onFailure {
                Log.w(TAG, "System-prompt cache off for this load: priming failed (${compactError(it)})")
                rootCacheUsable = false
            }.getOrNull() ?: return null
            if (restored == null && statePath != null) savePrimedRoot(primed, statePath, config)
            LiteRtBenchProbe.lastPrimeRestored = restored != null
            Log.i(TAG, "${if (restored != null) "Restored" else "Primed"} the system turn (${system.length} chars) in ${System.currentTimeMillis() - started} ms")
            LiteRtBenchProbe.lastPrimeMs = System.currentTimeMillis() - started
            LiteRtBenchProbe.primeCount++
            LiteRtBenchProbe.rootPrimed = true
            PrimedRoot(key, primed).also { mutex.withLock { primedRoot = it } }
        }
        return runCatching { withContext(Dispatchers.IO) { root.conversation.cloneOrNull() } }
            .onFailure {
                Log.w(TAG, "System-prompt cache off for this load: clone failed (${compactError(it)})")
                rootCacheUsable = false
                mutex.withLock { closeRootLocked() }
            }
            .getOrNull()
    }

    /** CPU + patched runtime: the saved state file for [key], and the conversation restored from it (null: prefill). */
    private suspend fun restorePrimedRoot(llm: Engine, config: GenerationConfig, key: String): Pair<String?, Conversation?> {
        if (!PromptStateFiles.enabled(mutex.withLock { activeLoadResult?.activeBackend } == LocalComputeBackend.CPU)) return null to null
        val path = mutex.withLock { modelPath } ?: return null to null
        val maxTokens = mutex.withLock { activeLoadConfig?.contextSize }?.coerceAtLeast(1024) ?: return null to null
        val file = PromptStateFiles.file(context, path, key, maxTokens)
        if (!file.isFile) return file.path to null
        val started = System.currentTimeMillis()
        val restored = runCatching {
            withContext(Dispatchers.IO) { LiteRtLmPatches.conversationFromState(llm, buildConversationConfig(config, prefillPreface = true), file.path) }
        }.onFailure {
            Log.w(TAG, "Saved system turn refused, prefilling instead: ${compactError(it)}")
            file.delete()
        }.getOrNull()
        if (restored != null) {
            PromptStateFiles.touch(file)
            Log.i(TAG, "Restored the saved system turn in ${System.currentTimeMillis() - started} ms (${file.length() / 1024} KB)")
        }
        return file.path to restored
    }

    private suspend fun savePrimedRoot(primed: Conversation, statePath: String, config: GenerationConfig) {
        if (!config.cacheSystemTurn) return
        val started = System.currentTimeMillis()
        runCatching { withContext(Dispatchers.IO) { LiteRtLmPatches.saveState(primed, statePath) } }
            .onSuccess { bytes ->
                PromptStateFiles.deleteOthers(java.io.File(statePath), java.io.File(mutex.withLock { modelPath }.orEmpty()).name)
                Log.i(TAG, "Saved the primed system turn (${bytes / 1024} KB) in ${System.currentTimeMillis() - started} ms")
            }
            .onFailure { Log.w(TAG, "Could not save the primed system turn: ${compactError(it)}"); java.io.File(statePath).delete() }
    }

    /** The primed turn is reusable only for the same system text, sampler and response-format mode. */
    private fun rootKey(config: GenerationConfig): String =
        listOf(
            config.systemInstruction?.trim().orEmpty(), config.topK, config.topP, config.temperature, config.seed,
            config.decideOnce != null,
        ).joinToString("\u0000")

    /**
     * Spoken questions (and photo questions decided with the same system turn) on the GPU/NPU (CPU uses the clone
     * cache): a system turn worth prefilling ahead of time.
     */
    private suspend fun spareEligible(config: GenerationConfig): Boolean =
        config.cacheSystemTurn && promptCacheEnabled && !recurrentStateModel && config.audioPath != null &&
            (config.imagePaths.isEmpty() || config.photoNote != null) &&
            config.decideOnce == null &&
            config.systemInstruction.orEmpty().trim().length >= MIN_CACHED_SYSTEM_CHARS &&
            mutex.withLock { activeLoadResult?.activeBackend } != LocalComputeBackend.CPU

    /**
     * After a spoken turn: prime the spare now (the turn's conversation is closed), or, when the turn keeps a
     * conversation open for follow-ups, once that conversation has been idle past the follow-up window
     * (SpokenConversation.CONTINUE_WITHIN_MS): the next question then starts a new conversation anyway.
     */
    private suspend fun scheduleSpare(config: GenerationConfig, sessionConversation: Conversation?) {
        if (!spareEligible(config)) return
        spareBase = config.copy(prompt = "", audioPath = null, imagePaths = emptyList(), session = null, turnContext = null, photoNote = null)
        spareJob?.cancel()
        spareJob = spareScope.launch {
            if (sessionConversation != null) {
                kotlinx.coroutines.delay(com.fersaiyan.cyanbridge.shared.assistant.SpokenConversation.CONTINUE_WITHIN_MS + 5_000L)
            }
            runCatching { primeSpare(sessionConversation) }
                .onFailure { Log.w(TAG, "Spare system turn not primed: ${compactError(it)}") }
        }
    }

    /**
     * After a chat, plugin or background turn on the GPU/NPU (it closed the spare): prime the glasses questions' spare
     * again once no conversation is open, now, or when that turn's kept conversation lapses like a question's.
     * Nothing to do on the CPU (its clone root is left alone) or before any question set the system turn.
     */
    private suspend fun rePrimeAfterOtherTurn(sessionConversation: Conversation?) {
        val base = spareBase ?: return
        if (!promptCacheEnabled || recurrentStateModel || base.systemInstruction.orEmpty().trim().length < MIN_CACHED_SYSTEM_CHARS) return
        val backend = mutex.withLock { activeLoadResult?.activeBackend.takeIf { engine != null } } ?: return
        if (backend == LocalComputeBackend.CPU) return
        spareJob?.cancel()
        spareJob = spareScope.launch {
            if (sessionConversation != null) {
                kotlinx.coroutines.delay(com.fersaiyan.cyanbridge.shared.assistant.SpokenConversation.CONTINUE_WITHIN_MS + 5_000L)
            }
            runCatching { primeSpare(sessionConversation) }
                .onFailure { Log.w(TAG, "Spare system turn not re-primed after another turn: ${compactError(it)}") }
        }
    }

    /**
     * The system turn the next spoken or photo question will use changed (the Local Agent was set up or removed, so
     * [phone] joined or left the route list): prime [config]'s system turn now in the background, the CPU root or the
     * GPU/NPU spare. Runs after a request in flight, never inside it. On GPU/NPU with a kept conversation still open,
     * the spare scheduled for when that conversation lapses uses this system turn.
     */
    suspend fun primeSystemTurn(config: GenerationConfig) {
        val base = config.copy(prompt = "", audioPath = null, imagePaths = emptyList(), session = null, turnContext = null, photoNote = null,
            cacheSystemTurn = true)
        decisionKey = rootKey(base)
        if (!promptCacheEnabled || recurrentStateModel || base.systemInstruction.orEmpty().trim().length < MIN_CACHED_SYSTEM_CHARS) return
        val backend = mutex.withLock { activeLoadResult?.activeBackend.takeIf { engine != null } } ?: return
        if (backend == LocalComputeBackend.CPU) {
            operationMutex.withLock {
                val llm = mutex.withLock { engine } ?: return@withLock
                if (mutex.withLock { primedRoot?.key } == rootKey(base)) return@withLock
                // cloneOfPrimedRoot primes for a new key; the clone it returns is not needed.
                cloneOfPrimedRoot(llm, base)?.let { mutex.withLock { closeWhenIdle(it) } }
            }
            Log.i(TAG, "System turn re-primed (CPU root)")
            return
        }
        spareBase = base
        if (mutex.withLock { activeConversation != null }) return // the scheduled spare picks it up when it lapses
        spareJob?.cancel()
        spareJob = spareScope.launch {
            runCatching { primeSpare(null) }.onFailure { Log.w(TAG, "Spare system turn not primed: ${compactError(it)}") }
        }
    }

    private suspend fun primeSpare(expiredSession: Conversation?) = operationMutex.withLock {
        val config = spareBase ?: return@withLock
        val llm = mutex.withLock {
            // A kept conversation that something else already closed counts as lapsed (nothing is open).
            val idle = if (expiredSession != null) {
                (activeConversation === expiredSession && turns[expiredSession]?.isCompleted != false) || activeConversation == null
            } else {
                activeConversation == null
            }
            // Anything else open (a newer conversation, a prepared photo, a primed root) would be copied out on switch.
            if (!idle || preparedPart != null || primedRoot != null) return@withLock null
            if (expiredSession == null && spare?.key == rootKey(config)) return@withLock null
            if (expiredSession != null && activeConversation === expiredSession) closeConversationLocked()
            closeSpareLocked()
            engine
        } ?: return@withLock
        val started = System.currentTimeMillis()
        val primed = primeSpareConversation(llm, config)
        mutex.withLock {
            if (engine !== llm || activeConversation != null) {
                closeWhenIdle(primed)
            } else {
                spare = PrimedRoot(rootKey(config), primed)
                Log.i(TAG, "Spare system turn primed in ${System.currentTimeMillis() - started} ms")
                LiteRtBenchProbe.lastPrimeMs = System.currentTimeMillis() - started
                LiteRtBenchProbe.primeCount++
                LiteRtBenchProbe.spareReady = true
            }
        }
    }

    /**
     * The spare's primed system turn. GPU + patched runtime: restored from the saved state where that beat the prefill
     * on this phone (measured once per app build, runtime and model: prefill, save, time a restore of it); NPU: no.
     */
    private suspend fun primeSpareConversation(llm: Engine, config: GenerationConfig): Conversation = withContext(Dispatchers.IO) {
        val prefill = { llm.createConversation(buildConversationConfig(config, prefillPreface = true)) }
        LiteRtBenchProbe.lastPrimeRestored = false
        val (backend, path, maxTokens) = mutex.withLock { Triple(activeLoadResult?.activeBackend, modelPath, activeLoadConfig?.contextSize?.coerceAtLeast(1024)) }
        if (backend != LocalComputeBackend.GPU || path == null || maxTokens == null || !PromptStateFiles.gpuAllowed()) return@withContext prefill()
        val file = PromptStateFiles.file(context, path, rootKey(config), maxTokens, backend = "GPU")
        val decisionKey = PromptStateFiles.gpuDecisionKey(path, maxTokens)
        val restoreConfig = { buildConversationConfig(config, prefillPreface = true) }
        when (PromptStateFiles.gpuRestoreFaster(context, decisionKey)) {
            false -> prefill()
            true -> {
                val restored = if (file.isFile) runCatching { LiteRtLmPatches.conversationFromState(llm, restoreConfig(), file.path) }
                    .onFailure { Log.w(TAG, "Saved GPU system turn refused, prefilling: ${compactError(it)}"); file.delete() }.getOrNull() else null
                if (restored != null) {
                    LiteRtBenchProbe.lastPrimeRestored = true
                    PromptStateFiles.touch(file)
                    restored
                } else {
                    prefill().also { c -> runCatching { LiteRtLmPatches.saveState(c, file.path) }.onSuccess { PromptStateFiles.deleteOthers(file, java.io.File(path).name) } }
                }
            }
            null -> {
                // The GPU prefill may still run when createConversation returns (Device Run A35: 66 ms); saveState
                // waits for pending work. So: prefill + first save, minus a second save of the same state, is the
                // prefill; a restore is timed the same way.
                val t0 = System.currentTimeMillis()
                val primed = prefill()
                val saved = runCatching { LiteRtLmPatches.saveState(primed, file.path) }
                    .onFailure { Log.w(TAG, "GPU state save failed: ${compactError(it)}") }.isSuccess
                val prefillAndSaveMs = System.currentTimeMillis() - t0
                if (saved) {
                    val probe = java.io.File(file.path + ".probe")
                    val t1 = System.currentTimeMillis()
                    runCatching { LiteRtLmPatches.saveState(primed, probe.path) }
                    val saveMs = System.currentTimeMillis() - t1
                    val prefillMs = (prefillAndSaveMs - saveMs).coerceAtLeast(0)
                    val t2 = System.currentTimeMillis()
                    val test = runCatching { LiteRtLmPatches.conversationFromState(llm, restoreConfig(), file.path) }.getOrNull()
                    test?.let { c -> runCatching { LiteRtLmPatches.saveState(c, probe.path) } }
                    val restoreMs = (System.currentTimeMillis() - t2 - saveMs).coerceAtLeast(0)
                    probe.delete()
                    test?.let { closeWhenIdle(it) }
                    val faster = test != null && restoreMs < prefillMs
                    PromptStateFiles.recordGpuDecision(context, decisionKey, faster)
                    LiteRtBenchProbe.lastGpuStateDecision = "prefill=${prefillMs}ms restore=${restoreMs}ms save=${saveMs}ms faster=$faster"
                    Log.i(TAG, "GPU system-turn state on this phone: ${LiteRtBenchProbe.lastGpuStateDecision}")
                    if (faster) PromptStateFiles.deleteOthers(file, java.io.File(path).name) else file.delete()
                }
                primed
            }
        }
    }

    /** The spare when [config] has its system turn and sampler; a non-matching spare is closed. */
    private suspend fun takeSpare(config: GenerationConfig): Conversation? = mutex.withLock {
        val current = spare ?: return@withLock null
        spare = null
        LiteRtBenchProbe.spareReady = false
        if (current.key == rootKey(config)) current.conversation else {
            closeWhenIdle(current.conversation)
            null
        }
    }

    private suspend fun closeSpareLocked() {
        spare?.let { closeWhenIdle(it.conversation) }
        spare = null
        LiteRtBenchProbe.spareReady = false
    }

    private suspend fun closeRootLocked() {
        LiteRtBenchProbe.rootPrimed = false
        primedRoot?.let { closeWhenIdle(it.conversation) }
        primedRoot = null
    }

    private suspend fun closeConversationLocked() {
        activeConversation?.let { closeWhenIdle(it) }
        activeConversation = null
        sessionKey = null
        sessionTokens = 0
    }

    internal fun incrementalDelta(previous: String, current: String): String {
        if (previous.isBlank()) return current
        if (current.startsWith(previous)) return current.substring(previous.length)
        if (previous.startsWith(current)) return ""
        val maxPrefix = previous.length.coerceAtMost(current.length)
        var overlap = 0
        var i = maxPrefix
        while (i > 0) {
            if (previous.endsWith(current.substring(0, i))) {
                overlap = i
                break
            }
            i--
        }
        return current.substring(overlap)
    }

    private fun closeEngineLocked() {
        val running = synchronized(turns) { turns.values.count { !it.isCompleted } }
        if (running > 0) {
            // Deleting the engine under a running turn is no safer; keep it (and its memory) instead.
            Log.e(TAG, "Not closing the LiteRT engine: $running conversation turn(s) still running")
        } else {
            runCatching { engine?.close() }
        }
        engine = null
    }

    private fun compactError(err: Throwable?): String {
        if (err == null) return "unknown error"
        val msg = err.message?.replace('\n', ' ')?.replace(Regex("\\s+"), " ")?.trim()
        return if (msg.isNullOrEmpty()) err::class.java.simpleName else msg
    }

    private fun tokenizeEstimate(text: String): Int {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }.size
        return (words * 1.5).toInt().coerceAtLeast(1)
    }

    companion object {
        /** LiteRT-LM's cacheDir value that turns the XNNPACK and GPU weight caches off (the runtime's ":nocache"). */
        const val NO_CACHE_DIR = ":nocache"

        /** Tests turn the system-prompt cache off to measure the fresh-conversation baseline (PromptCacheRouteTest). */
        @Volatile internal var promptCacheEnabled = true

        /** Prefilled photo turn layout: photo user turn followed by a short model turn (tests compare both). */
        @Volatile internal var photoTurnAck = true

        /**
         * A glasses question's first part starts from the prepared system turn ([FirstPartPlan]); false: always a fresh
         * conversation that prefills the system turn again (the behaviour before 2026-12-07; tests compare both).
         */
        @Volatile internal var primedFirstPart = true

        /** The first part's reply on a prepared system turn: "OK." is 2-3 tokens; a longer reply is cut here. */
        internal const val FIRST_PART_ACK_MAX_TOKENS = 6
        /** Asks for that reply (the fresh path prefills a fixed "OK." model turn instead). */
        private const val ACK_ONLY_NOTE = "For now, reply only: OK."

        /** Text with a prefilled photo; the recording follows in the next user turn. */
        private const val PHOTO_TURN_NOTE = "Here is a photo from my glasses camera of what I'm looking at. My question about it comes next."
        /** Text after a prefilled recording; the photo follows in the next user turn. */
        private const val QUESTION_BEFORE_PHOTO_NOTE = "A photo from my glasses camera of what I'm looking at comes next."
        /** The photo turn after a prefilled recording. */
        private const val PHOTO_AFTER_QUESTION_NOTE = "Here is the photo. Answer my question now."
        /** After a decided photo question's prefilled photo and its note: the recording follows. */
        private const val QUESTION_NEXT_NOTE = "My question comes next."

        /** Shorter system turns (a plain text chat) are cheap to prefill; caching them is not worth a primed context. */
        private const val MIN_CACHED_SYSTEM_CHARS = 400
        private const val TAG = "LiteRtLocalEngine"
        private const val FIRST_AUDIO_RETRY_DELAY_MS = 750L
        /** A cancelled turn ends within a prefill chunk or a decode step; this only bounds a wedged runtime. */
        private const val TURN_END_TIMEOUT_MS = 30_000L
        private const val TURN_CANCEL_RETRY_MS = 250L
        private const val DEFAULT_CONTEXT_TOKENS = 4096
        /** Room left for the reply when deciding whether a session turn still fits the context. */
        private const val SESSION_REPLY_RESERVE_TOKENS = 512
        private const val AUDIO_TOKENS_PER_SECOND = 25
        private const val IMAGE_TOKENS = 280
        /** Speed probe (see [speedProbe]): a fixed instruction and prompt (~120 tokens with the chat template). */
        internal const val SPEED_PROBE_SYSTEM = "You are a helpful assistant. Answer in one short sentence."
        internal const val SPEED_PROBE_PROMPT =
            "A small town has a bakery, a library, a train station and a park with an old oak tree. Every morning the " +
                "baker opens at six, the library at nine and the first train leaves at seven. On Saturdays there is a " +
                "market in the park with fruit, cheese, flowers and bread. Describe a pleasant Saturday morning in this town."
        /**
         * The probe prompt is sent again four times longer when its prefill took less than this (GPU phones: Fold6 0.32 s,
         * S24 Exynos 0.75 s; CPU phones 1.3-5 s, where the fixed cost is small next to the prefill).
         */
        internal const val SPEED_PROBE_LONG_BELOW_MS = 1_000L
        /** Decoded tokens timed after the first one. */
        internal const val SPEED_PROBE_DECODE_TOKENS = 8
        /** The silent clip of the audio step. */
        internal const val SPEED_PROBE_AUDIO_MS = 2_000L
        private val engineCreationLock = Any()
        // e.g. "NOT_FOUND: TF_LITE_AUDIO_ENCODER_HW not found in the model."
        internal val MISSING_MEDIA_ENCODER = Regex("""NOT_FOUND: \S*(AUDIO|VISION)\S*ENCODER\S* not found in the model""")

        fun supportsSpeculativeDecoding(modelPath: String): Boolean {
            if (modelPath.isBlank()) return false
            return runCatching {
                LiteRtModelProbe.supportsSpeculativeDecoding(modelPath)
            }.getOrDefault(false)
        }
    }
}
