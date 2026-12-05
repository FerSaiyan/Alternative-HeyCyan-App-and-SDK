package com.fersaiyan.cyanbridge.hil

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.llama.UpstreamLlamaBridge
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * llama.cpp v1.0.0 through UpstreamLlamaBridge directly (no LlamaGpuGuard), CPU vs Vulkan, for Google Device Run
 * phones. Not part of CI: skips unless lv_model points at a GGUF file (Qwen3.5 0.8B Q4_0).
 *
 * Three loads of the same model, one greedy ChatML prompt each: CPU (gpuLayers 0), GPU (gpuLayers -1, all layers;
 * activeGpu is the Vulkan device or null when there was no usable GPU), then CPU again, which must not touch the GPU
 * (activeGpu == null, asserted). Records load ms, prompt tokens, time to first token, decode tok/s and the text, the
 * CPU backend variant (libggml-cpu-*.so mapped in this process) and whether the GPU text equals the CPU text
 * (informational). A `gpu_load_start` line is written before Vulkan is touched, so a driver crash that kills the
 * process still shows where it stopped.
 *
 * Inputs under /data/local/tmp (Device Run clears app storage) are copied in by the shell user.
 * Arguments: lv_model, lv_tokens (max new tokens, default 64), lv_threads (default 4), lv_context (default 1024),
 * lv_out (JSONL; default <external files>/litert-eval/llama_vulkan.jsonl, a bare file name goes in that directory).
 * Each check is one JSON line in lv_out and an `LV {...}` line in the log; the last is `LV_SUMMARY`.
 */
@RunWith(AndroidJUnit4::class)
class LlamaVulkanSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private lateinit var out: File

    private class Run(
        val loadMs: Double, val gpu: String?, val promptTokens: Int, val tokens: Int, val firstTokenMs: Double?,
        val decodeTokPerS: Double?, val totalMs: Double, val text: String,
    )

    @Test fun llamaCpuVsVulkan() {
        val modelArg = args.getString("lv_model").orEmpty()
        assumeTrue("pass -e lv_model", modelArg.isNotBlank())
        val model = stageFile(modelArg)
        assumeTrue("lv_model $modelArg is not a file", model.isFile)
        val maxTokens = args.getString("lv_tokens")?.toInt() ?: 64
        val threads = args.getString("lv_threads")?.toInt() ?: 4
        val contextSize = args.getString("lv_context")?.toInt() ?: 1024

        val evalDir = File(context.getExternalFilesDir(null), "litert-eval").apply { mkdirs() }
        out = args.getString("lv_out")?.let { if (it.startsWith("/")) File(it) else File(evalDir, it) }
            ?: File(evalDir, "llama_vulkan.jsonl")
        out.parentFile?.mkdirs()
        val soc = if (android.os.Build.VERSION.SDK_INT >= 31) {
            "${android.os.Build.SOC_MANUFACTURER}|${android.os.Build.SOC_MODEL}"
        } else {
            android.os.Build.HARDWARE
        }
        log("device", "model" to android.os.Build.MODEL, "soc" to soc, "board" to android.os.Build.BOARD,
            "sdk" to android.os.Build.VERSION.SDK_INT, "llama_revision" to UpstreamLlamaBridge.REVISION,
            "gguf" to model.name, "gguf_bytes" to model.length(), "max_tokens" to maxTokens, "threads" to threads,
            "context" to contextSize)

        val cpu = pass("cpu", model, 0, threads, contextSize, maxTokens)
        log("gpu_load_start", "gpu_layers" to -1)
        val gpu = pass("gpu", model, -1, threads, contextSize, maxTokens)
        val again = pass("cpu_after_gpu", model, 0, threads, contextSize, maxTokens)

        val prefix = 48
        val sameText = gpu.text == cpu.text
        val samePrefix = gpu.text.take(prefix) == cpu.text.take(prefix)
        val firstDiff = cpu.text.indices.firstOrNull { it >= gpu.text.length || gpu.text[it] != cpu.text[it] }
            ?: if (gpu.text.length > cpu.text.length) cpu.text.length else null
        log("summary", "gpu_device" to gpu.gpu, "gpu_active" to (gpu.gpu != null),
            "cpu_load_ms" to cpu.loadMs, "gpu_load_ms" to gpu.loadMs,
            "cpu_decode_tok_s" to cpu.decodeTokPerS, "gpu_decode_tok_s" to gpu.decodeTokPerS,
            "cpu_first_token_ms" to cpu.firstTokenMs, "gpu_first_token_ms" to gpu.firstTokenMs,
            "cpu_after_gpu_device" to again.gpu, "text_equal" to sameText, "text_equal_first_$prefix" to samePrefix,
            "first_diff_char" to firstDiff, "cpu_variant" to cpuVariants(), "vulkan_mapped" to vulkanMapped())
        println("LV_SUMMARY gpu=${gpu.gpu} cpu_tok_s=${fmt(cpu.decodeTokPerS)} gpu_tok_s=${fmt(gpu.decodeTokPerS)} " +
            "cpu_load_ms=${fmt(cpu.loadMs)} gpu_load_ms=${fmt(gpu.loadMs)} cpu_ttft_ms=${fmt(cpu.firstTokenMs)} " +
            "gpu_ttft_ms=${fmt(gpu.firstTokenMs)} text_equal=$sameText first${prefix}_equal=$samePrefix " +
            "cpu_after_gpu=${again.gpu} cpu_variant=${cpuVariants()} out=${out.path}")
        assertTrue("CPU generation was empty", cpu.tokens > 0)
        assertNull("A CPU load after the GPU load used the GPU (${again.gpu})", again.gpu)
    }

    private fun pass(label: String, model: File, gpuLayers: Int, threads: Int, contextSize: Int, maxTokens: Int): Run {
        val t0 = System.nanoTime()
        val handle = UpstreamLlamaBridge.load(model.path, null, contextSize, threads, false, gpuLayers)
        val loadMs = (System.nanoTime() - t0) / 1e6
        try {
            val gpu = UpstreamLlamaBridge.activeGpu(handle)
            log("load", "pass" to label, "gpu_layers" to gpuLayers, "load_ms" to loadMs, "active_gpu" to gpu,
                "cpu_variant" to cpuVariants(), "vulkan_mapped" to vulkanMapped())
            val promptBytes = PROMPT.toByteArray(Charsets.UTF_8)
            val promptTokens = UpstreamLlamaBridge.tokenCount(handle, promptBytes)
            val streamed = ByteArrayOutputStream()
            val tokenTimes = mutableListOf<Long>()
            val stats = IntArray(2)
            val start = System.nanoTime()
            val reply = UpstreamLlamaBridge.generate(handle, promptBytes, emptyArray(), null, maxTokens,
                0f, 1f, 1, 1f, 0, null, UpstreamLlamaBridge.TokenSink { bytes ->
                    tokenTimes += System.nanoTime()
                    streamed.write(bytes)
                }, stats)
            val totalMs = (System.nanoTime() - start) / 1e6
            val text = String(reply, Charsets.UTF_8)
            val firstTokenMs = tokenTimes.firstOrNull()?.let { (it - start) / 1e6 }
            // Tokens after the first, over the time between the first and last streamed token.
            val decodeTokPerS = if (tokenTimes.size >= 2) {
                (tokenTimes.size - 1) / ((tokenTimes.last() - tokenTimes.first()) / 1e9)
            } else null
            val run = Run(loadMs, gpu, promptTokens, stats[0], firstTokenMs, decodeTokPerS, totalMs, text)
            log("generate", "pass" to label, "active_gpu" to gpu, "prompt_tokens" to promptTokens, "tokens" to stats[0],
                "capped" to (stats[1] != 0), "first_token_ms" to firstTokenMs, "decode_tok_s" to decodeTokPerS,
                "total_ms" to totalMs, "stream_matches" to reply.contentEquals(streamed.toByteArray()), "text" to text)
            return run
        } finally {
            UpstreamLlamaBridge.release(handle)
        }
    }

    /** The llama.cpp CPU backend variant(s) mapped into this process (backends.cpp keeps only the best one loaded). */
    private fun cpuVariants(): JSONArray? = runCatching {
        JSONArray(File("/proc/self/maps").readLines().mapNotNull { line ->
            Regex("libggml-cpu-[^/\\s]+\\.so").find(line)?.value
        }.distinct())
    }.getOrNull()

    private fun vulkanMapped(): Boolean? = runCatching {
        File("/proc/self/maps").readLines().any { "libggml-vulkan.so" in it }
    }.getOrNull()

    private fun fmt(value: Double?): String = value?.let { "%.2f".format(it) } ?: "null"

    /** Device Run clears app storage first: /data/local/tmp inputs are copied in by the shell user. */
    private fun stageFile(path: String): File {
        if (!path.startsWith("/data/local/tmp/")) return File(path)
        val dst = File(File(context.getExternalFilesDir(null), "llama-vulkan-in").apply { mkdirs() }, File(path).name)
        if (!dst.isFile) {
            val t = System.nanoTime()
            instrumentation.uiAutomation.executeShellCommand("cp $path ${dst.absolutePath}").use { pfd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
            }
            println("LV_STAGE $path -> $dst bytes=${dst.length()} s=${"%.1f".format((System.nanoTime() - t) / 1e9)}")
        }
        return dst
    }

    private fun log(event: String, vararg fields: Pair<String, Any?>) {
        val json = JSONObject()
        json.put("event", event)
        for ((k, v) in fields) json.put(k, v ?: JSONObject.NULL)
        val line = json.toString()
        println("LV $line")
        out.appendText(line + "\n")
    }

    private companion object {
        /** ChatML with Qwen3's empty think block (thinking off), so the reply starts within lv_tokens. */
        const val PROMPT = "<|im_start|>system\nYou are a helpful assistant. Answer briefly.<|im_end|>\n" +
            "<|im_start|>user\nName three primary colors and say why the sky looks blue, in two sentences.<|im_end|>\n" +
            "<|im_start|>assistant\n<think>\n\n</think>\n\n"
    }
}
