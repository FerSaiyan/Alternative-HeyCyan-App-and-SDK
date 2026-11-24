package com.fersaiyan.cyanbridge.localmodels.engine

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.llama.UpstreamLlamaBridge
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

class LlamaCppLocalInferenceEngine(context: Context) : LocalInferenceEngine {
    private val appContext = context.applicationContext
    @Volatile private var handle = 0L
    /** The loaded model runs on a GPU whose first reply hasn't come back yet (guarded, see LlamaGpuGuard). */
    @Volatile private var gpuReplyUnproven = false
    private var modelPath: String? = null
    private var loadedConfig: EngineLoadConfig? = null
    private var loadResult: EngineLoadResult? = null

    override suspend fun loadModel(modelPath: String, config: EngineLoadConfig): EngineLoadResult = withContext(Dispatchers.IO) {
        if (handle != 0L && this@LlamaCppLocalInferenceEngine.modelPath == modelPath && loadedConfig == config) return@withContext loadResult!!
        require(File(modelPath).isFile) { "Model file does not exist" }
        config.projectorPath?.let { require(File(it).isFile) { "Projector file does not exist" } }
        unloadModel()
        val wantsGpu = config.computeBackend == LocalComputeBackend.GPU
        val gpuLayers = if (wantsGpu && config.gpuLayers != 0 && LlamaGpuGuard.usable(appContext)) config.gpuLayers else 0
        val load = { layers: Int -> UpstreamLlamaBridge.load(modelPath, config.projectorPath, config.contextSize, config.cpuThreads, false, layers) }
        handle = if (gpuLayers != 0) {
            // Vulkan init and weight upload run inside the guard; a Kotlin-visible failure falls back to the CPU.
            runCatching { LlamaGpuGuard.attempt(appContext) { load(gpuLayers) } }
                .onFailure { Log.w(TAG, "GPU load failed, using the CPU", it) }
                .getOrElse { load(0) }
        } else {
            load(0)
        }
        this@LlamaCppLocalInferenceEngine.modelPath = modelPath
        loadedConfig = config
        val gpu = if (gpuLayers != 0) UpstreamLlamaBridge.activeGpu(handle) else null
        gpuReplyUnproven = gpu != null
        val result = EngineLoadResult(
            activeBackend = if (gpu != null) LocalComputeBackend.GPU else LocalComputeBackend.CPU,
            activeGpuLayers = if (gpu != null) gpuLayers else 0,
            fallbackReason = when {
                !wantsGpu || gpu != null -> null
                !LlamaGpuGuard.packaged -> "This llama.cpp build runs on the CPU."
                LlamaGpuGuard.blocked(appContext) -> "The GPU crashed CyanBridge earlier on this phone, so llama.cpp uses the CPU."
                !LlamaGpuGuard.optedIn(appContext) -> "Save Local Models settings with GPU selected to try the experimental GPU."
                config.gpuLayers == 0 -> "GPU layers is 0, so llama.cpp uses the CPU."
                else -> "No usable Vulkan GPU, so llama.cpp uses the CPU."
            },
        )
        loadResult = result
        Log.i(TAG, "Loaded upstream=${UpstreamLlamaBridge.REVISION} gpu=${gpu ?: "none"} layers=${result.activeGpuLayers} " +
            "mediaCaps=${UpstreamLlamaBridge.capabilities(handle)} projector=${config.projectorPath}")
        result
    }

    override suspend fun unloadModel() = withContext(Dispatchers.IO) {
        val old = handle
        handle = 0
        if (old != 0L) UpstreamLlamaBridge.release(old)
        modelPath = null
        loadedConfig = null
        loadResult = null
    }

    override suspend fun generate(config: GenerationConfig, onToken: (String) -> Unit): GenerationResult = withContext(Dispatchers.IO) {
        val id = handle
        check(id != 0L) { "No model loaded" }
        val caps = UpstreamLlamaBridge.capabilities(id)
        if (config.imagePaths.isNotEmpty()) check(caps and UpstreamLlamaBridge.VISION != 0) { "Selected GGUF/projector does not support images" }
        if (!config.audioPath.isNullOrBlank()) check(caps and UpstreamLlamaBridge.AUDIO != 0) { "Selected GGUF/projector does not support audio" }
        (config.imagePaths + listOfNotNull(config.audioPath)).forEach { require(File(it).isFile) { "Attachment is missing: $it" } }
        val decoder = Utf8TokenDecoder()
        val stats = IntArray(2)
        val generationContext = coroutineContext
        val run = {
            UpstreamLlamaBridge.generate(
                id, config.prompt.toByteArray(Charsets.UTF_8), config.imagePaths.toTypedArray(), config.audioPath,
                config.maxTokens, config.temperature.toFloat(), config.topP.toFloat(), config.topK,
                config.repetitionPenalty.toFloat(), config.seed, if (config.structuredJson) JSON_OBJECT_GRAMMAR else null,
                UpstreamLlamaBridge.TokenSink { chunk ->
                    generationContext.ensureActive()
                    decoder.offer(chunk).takeIf { it.isNotEmpty() }?.let(onToken)
                }, stats,
            )
        }
        // The first GPU reply compiles shaders and runs the first graphs: the other step a driver can crash in.
        val bytes = if (gpuReplyUnproven) LlamaGpuGuard.attempt(appContext, run).also { gpuReplyUnproven = false } else run()
        coroutineContext.ensureActive()
        decoder.finish().takeIf { it.isNotEmpty() }?.let(onToken)
        GenerationResult(String(bytes, Charsets.UTF_8), stats[0], cappedByMaxTokens = stats[1] != 0)
    }

    override suspend fun cancelGeneration() { handle.takeIf { it != 0L }?.let(UpstreamLlamaBridge::cancel) }
    override suspend fun tokenizeCount(text: String): Int = withContext(Dispatchers.IO) {
        handle.takeIf { it != 0L }?.let { UpstreamLlamaBridge.tokenCount(it, text.toByteArray(Charsets.UTF_8)) }
            ?: text.length / 4
    }
    override fun isModelLoaded(): Boolean = handle != 0L
    override fun loadedModelPath(): String? = modelPath

    companion object {
        private const val TAG = "LlamaCppLocalEngine"
        private val JSON_OBJECT_GRAMMAR = """
            root ::= object
            object ::= "{" ws (pair (ws "," ws pair)*)? ws "}"
            pair ::= string ws ":" ws value
            value ::= string | number | object | array | "true" | "false" | "null"
            array ::= "[" ws (value (ws "," ws value)*)? ws "]"
            string ::= "\"" ([^"\\\x00-\x1F] | "\\" (["\\/bfnrt] | "u" [0-9a-fA-F]{4}))* "\""
            number ::= "-"? ("0" | [1-9] [0-9]*) ("." [0-9]+)? ([eE] [+-]? [0-9]+)?
            ws ::= [ \t\n\r]*
        """.trimIndent()
    }
}
