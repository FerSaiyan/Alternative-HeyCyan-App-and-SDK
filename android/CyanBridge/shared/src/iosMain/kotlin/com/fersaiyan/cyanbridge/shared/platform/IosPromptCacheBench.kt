package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelCaches
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSFileManager
import platform.Foundation.NSProcessInfo
import kotlin.coroutines.resume

/**
 * `-cacheBench` launch argument (`xcrun devicectl device process launch … com.fersaiyan.cyanbridge -cacheBench`): measures
 * the system-prompt cache on the phone with the selected model and the real on-device decision prompt, on the GPU and
 * on the CPU, and writes the report to Documents/cache-bench.txt (and the app log). Keep the screen on: iOS refuses
 * the GPU in the background.
 */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
internal object IosPromptCacheBench {
    private const val TAG = "PromptCacheBench"
    private const val ARGUMENT = "-cacheBench"
    private const val REPEATS = 3
    private const val QUESTION = "Quem descobriu o Brasil?"

    /** The app was launched for a bench (it owns the model: Keep AI ready stays out of its way). */
    val isRequested: Boolean
        get() = NSProcessInfo.processInfo.arguments.any { it == ARGUMENT || it == "-imageBench" || it == "-pipelineBench" }

    fun runIfRequested(scope: CoroutineScope) {
        val arguments = NSProcessInfo.processInfo.arguments
        val images = arguments.any { it == "-imageBench" }
        val pipeline = arguments.any { it == "-pipelineBench" }
        if (!isRequested) return
        scope.launch {
            delay(4_000) // the app finishes starting
            val report = StringBuilder()
            fun line(text: String) {
                PlatformLogger.i(TAG, text)
                report.appendLine(text)
                IosMediaPlatform.writeFile(path(), report.toString().encodeToByteArray())
            }
            val bridge = LocalModelRegistry.bridge ?: return@launch line("no local model runtime")
            val model = IosLocalModels.selectedModelPath() ?: return@launch line("no local model selected")
            val prompts = IosSpokenPrompts({ "pt-BR" }, { "português do Brasil" }, { "" })
            val system = prompts.localDecision()
            val audio = PlatformFilePaths.dataDirectory() + "/ble_question_last.wav"
            // `-cleanModelCache`: start without the runtime's compiled programs (does a load work from scratch?).
            if (NSProcessInfo.processInfo.arguments.any { it == "-cleanModelCache" }) {
                val removed = NSFileManager.defaultManager.removeItemAtPath(LocalModelCaches.liteRtLmDir(), null)
                line("model cache ${LocalModelCaches.liteRtLmDir()} removed=$removed")
            }
            line("model ${model.substringAfterLast('/')}, decision prompt ${system.length} chars, audio $audio")
            if (pipeline) {
                runPipeline(system, audio, ::line)
                line("DONE")
                return@launch
            }
            // `-imageBench`: photo questions at the glasses' sizes (Documents/bench_320.jpg… pushed by devicectl), with the
            // model and the image encoder each on the GPU or the CPU.
            val photos = listOf(320, 512, 640).map { PlatformFilePaths.dataDirectory() + "/bench_$it.jpg" }.joinToString(",")
            val configs = if (images) {
                listOf(true to false, true to true, false to false, false to true)
            } else {
                listOf(true to false, false to false)
            }
            for ((gpu, visionGpu) in configs) {
                if ((gpu || visionGpu) && !bridge.gpuAvailable()) continue
                val result = suspendCancellableCoroutine { continuation ->
                    bridge.runPromptCacheBench(
                        model, gpu, visionGpu, if (images) photos else "", 4096, LocalModelCaches.liteRtLmDir(), system,
                        QUESTION, audio, if (images) 2 else REPEATS,
                    ) { _, message -> if (continuation.isActive) continuation.resume(message) }
                }
                result.lines().forEach(::line)
            }
            IosLocalModels.forgetLoadedModel()
            line("DONE")
        }
    }

    /**
     * `-pipelineBench`: the app's own path (IosLocalModels.generateSpoken: load with the GPU warm-up when needed, the
     * shared cache rules, the spare primed after each answer), three rounds each of a text, a recorded and a photo
     * question.
     */
    private suspend fun runPipeline(system: String, audio: String, line: (String) -> Unit) {
        val arguments = NSProcessInfo.processInfo.arguments
        IosLocalModels.benchUseGpu = when {
            arguments.any { it == "-forceGpu" } -> true
            arguments.any { it == "-forceCpu" } -> false
            else -> null
        }
        IosLocalModels.forgetLoadedModel()
        val photo = PlatformFilePaths.dataDirectory() + "/bench_512.jpg"
        val cases = listOf(
            Triple("text", null as String?, null as String?),
            Triple("audio", audio, null),
            Triple("photo+audio", audio, photo),
        )
        for ((kind, audioPath, imagePath) in cases) {
            repeat(REPEATS) { round ->
                val started = kotlin.time.TimeSource.Monotonic.markNow()
                var first = -1L
                val reply = runCatching {
                    IosLocalModels.generateSpoken(
                        systemPrompt = system,
                        text = "O horário agora é 16:30.",
                        audioPath = audioPath,
                        imagePath = imagePath,
                        imageNote = if (imagePath != null) com.fersaiyan.cyanbridge.shared.assistant.SpokenDecisionInstructions.PHOTO_QUESTION_NOTE else null,
                        maxTokens = 24,
                    ) { if (first < 0) first = started.elapsedNow().inWholeMilliseconds }
                }
                val total = started.elapsedNow().inWholeMilliseconds
                line(
                    "$kind #${round + 1}: first token $first ms, total $total ms | " +
                        reply.fold({ it.replace('\n', ' ').take(50) }, { "FAILED ${it.message}" }) +
                        " | cache: ${LocalModelRegistry.bridge?.lastPromptCacheNote().orEmpty()}",
                )
                if (round == 0 && kind == "text") line("load: ${LocalModelRegistry.bridge?.loadedModelNote().orEmpty()}")
                delay(3_000) // the answer would be spoken now: the spare is primed meanwhile
            }
        }
        // The forced backend must not outlive the bench (2026-11-30: screen-off questions after it went to the relay).
        IosLocalModels.benchUseGpu = null
        IosLocalModels.forgetLoadedModel()
    }

    private fun path() = PlatformFilePaths.dataDirectory() + "/cache-bench.txt"
}
