package com.fersaiyan.cyanbridge.localmodels.engine

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Float models (float32 inputs and outputs) on the phone's GPU through LiteRT 2.x CompiledModel, with the settings
 * the 2026-11-27 Device Run sweep (GpuSweepTest; S25, S24U, Tab S10+, S24 Exynos, Pixel 10) found best:
 * - backend: OpenCL on Snapdragon (Adreno: YOLO11n 6-11 ms vs 12-46 ms on OpenGL); OpenGL everywhere else (Mali,
 *   Xclipse, PowerVR: 19-26 ms vs 27-78 ms on OpenCL). If the preferred backend cannot compile a model, the other one
 *   is tried.
 * - program cache in noBackupFilesDir, per app version: compiling drops from 0.6-5 s to 14-58 ms after the first time.
 * - float files only: int8/int16 activations are wrong or slow on this GPU runtime on every phone tested.
 * [open] also checks the GPU against the same file on the CPU before anything relies on it.
 */
internal object LiteRtGpu {
    private const val TAG = "LiteRtGpu"
    private const val CACHE_DIR = "litert-gpu-cache"

    /** Tests override the backend/precision choice (null = the defaults above). */
    @VisibleForTesting @Volatile var backendOverride: CompiledModel.GpuOptions.Backend? = null
    @VisibleForTesting @Volatile var precisionOverride: CompiledModel.GpuOptions.Precision? = null

    /** Snapdragon (Adreno) prefers OpenCL; every other GPU family tested ran faster on OpenGL. */
    fun preferredBackend(): CompiledModel.GpuOptions.Backend {
        backendOverride?.let { return it }
        val manufacturer = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER.orEmpty() else ""
        val qualcomm = if (manufacturer.isNotEmpty()) {
            manufacturer.equals("QTI", ignoreCase = true) || manufacturer.contains("qualcomm", ignoreCase = true)
        } else {
            Build.HARDWARE.contains("qcom", ignoreCase = true) || Build.BOARD.contains("qcom", ignoreCase = true)
        }
        return if (qualcomm) CompiledModel.GpuOptions.Backend.OPENCL else CompiledModel.GpuOptions.Backend.OPENGL
    }

    /**
     * Opens [file] on the GPU and checks it against the same file on the CPU on [probe] (one float array per input).
     * Null when there is no GPU accelerator, neither backend compiles the model, or the GPU disagrees with the CPU.
     */
    fun open(
        context: Context,
        file: File,
        precision: CompiledModel.GpuOptions.Precision,
        probe: List<FloatArray>,
    ): GpuFloatModel? {
        val preferred = preferredBackend()
        val other = if (preferred == CompiledModel.GpuOptions.Backend.OPENCL) {
            CompiledModel.GpuOptions.Backend.OPENGL
        } else {
            CompiledModel.GpuOptions.Backend.OPENCL
        }
        val chosenPrecision = precisionOverride ?: precision
        for (backend in listOf(preferred, other)) {
            val model = runCatching { GpuFloatModel.create(context, file, backend, chosenPrecision) }
                .onFailure { Log.w(TAG, "${file.name} did not compile on the GPU ($backend): ${it.message}") }
                .getOrNull() ?: continue
            val disagreement = runCatching { cpuDisagreement(file, model, probe) }.getOrElse { "probe failed: ${it.message}" }
            if (disagreement == null) {
                Log.i(TAG, "${file.name} on the GPU: ${model.description}")
                return model
            }
            Log.w(TAG, "${file.name} on the GPU ($backend) disagrees with the CPU: $disagreement")
            model.close()
        }
        return null
    }

    /**
     * Null when every GPU output tracks the CPU's on the probe (cosine >= 0.98, or within 0.02 everywhere for
     * near-zero outputs such as class scores on a synthetic frame), else why not.
     */
    private fun cpuDisagreement(file: File, gpu: GpuFloatModel, probe: List<FloatArray>): String? {
        val env = Environment.create()
        try {
            val cpu = CompiledModel.create(file.path, CompiledModel.Options(Accelerator.CPU), env)
            try {
                return outputDisagreement(runFloat(cpu, probe), gpu.run(*probe.toTypedArray()))
            } finally {
                cpu.close()
            }
        } finally {
            env.close()
        }
    }

    /**
     * Null when every [got] output tracks [want] (cosine >= 0.98, or within 0.02 everywhere for near-zero outputs),
     * else why not. Non-finite GPU outputs (fp16 overflow gives NaN / Inf) always disagree: with NaN both comparisons
     * are false, so the old check let them through.
     */
    @VisibleForTesting
    internal fun outputDisagreement(want: List<FloatArray>, got: List<FloatArray>): String? {
        if (want.size != got.size) return "${got.size} outputs, CPU has ${want.size}"
        for (i in want.indices) {
            val w = want[i]
            val g = got[i]
            if (w.size != g.size) return "output $i has ${g.size} values, CPU ${w.size}"
            var dot = 0.0; var nw = 0.0; var ng = 0.0; var maxDiff = 0.0
            for (j in w.indices) {
                if (!g[j].isFinite()) return "output $i has a non-finite value at $j"
                dot += w[j].toDouble() * g[j]; nw += w[j].toDouble() * w[j]; ng += g[j].toDouble() * g[j]
                maxDiff = max(maxDiff, abs(w[j] - g[j]).toDouble())
            }
            val cos = if (nw == 0.0 && ng == 0.0) 1.0 else dot / (sqrt(nw) * sqrt(ng) + 1e-12)
            if (!cos.isFinite() || (cos < 0.98 && maxDiff > 0.02)) return "output $i cosine %.4f, max diff %.4f".format(cos, maxDiff)
        }
        return null
    }

    internal fun runFloat(model: CompiledModel, inputs: List<FloatArray>): List<FloatArray> {
        val ins = model.createInputBuffers()
        val outs = model.createOutputBuffers()
        try {
            require(ins.size == inputs.size) { "model takes ${ins.size} inputs, got ${inputs.size}" }
            ins.zip(inputs).forEach { (buffer, values) -> buffer.writeFloat(values) }
            model.run(ins, outs)
            return outs.map(TensorBuffer::readFloat)
        } finally {
            (ins + outs).forEach { it.close() }
        }
    }

    /** Program cache for this app version; older versions' caches are deleted (they would never be read again). */
    fun cacheDir(context: Context): File {
        val version = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        }.getOrDefault(0L)
        val root = File(context.noBackupFilesDir, CACHE_DIR)
        val dir = File(root, "v$version")
        if (!dir.isDirectory) {
            root.listFiles()?.filter { it != dir }?.forEach { it.deleteRecursively() }
            dir.mkdirs()
        }
        return dir
    }
}

/**
 * One float model compiled for the GPU. Every LiteRT call (compile, run, close) runs on this model's own thread: an
 * OpenGL context only works on the thread that created it, and Walking Aid's frames arrive on coroutine worker
 * threads (on OpenGL phones the first frame hung, Device Run 2026-11-27). Callers still serialize [run].
 */
internal class GpuFloatModel private constructor(
    private val thread: java.util.concurrent.ExecutorService,
    private val env: Environment,
    private val model: CompiledModel,
    val description: String,
) : AutoCloseable {
    private val inputs = onThread(thread) { model.createInputBuffers() }
    private val outputs = onThread(thread) { model.createOutputBuffers() }

    /** Float inputs in signature order; float outputs in signature order. */
    fun run(vararg values: FloatArray): List<FloatArray> = onThread(thread) {
        require(values.size == inputs.size) { "model takes ${inputs.size} inputs, got ${values.size}" }
        inputs.zip(values).forEach { (buffer, v) -> buffer.writeFloat(v) }
        model.run(inputs, outputs)
        outputs.map(TensorBuffer::readFloat)
    }

    override fun close() {
        try {
            onThread(thread) {
                (inputs + outputs).forEach { it.close() }
                model.close()
                env.close()
            }
        } finally {
            thread.shutdown()
        }
    }

    companion object {
        /** Runs [block] on [thread] and waits; rethrows the block's own exception. */
        private fun <T> onThread(thread: java.util.concurrent.ExecutorService, block: () -> T): T =
            try {
                thread.submit(java.util.concurrent.Callable { block() }).get()
            } catch (error: java.util.concurrent.ExecutionException) {
                throw error.cause ?: error
            }

        /** Throws when LiteRT has no GPU accelerator here or the model does not compile on [backend]. */
        fun create(
            context: Context,
            file: File,
            backend: CompiledModel.GpuOptions.Backend,
            precision: CompiledModel.GpuOptions.Precision,
        ): GpuFloatModel {
            val thread = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "litert-gpu-${file.nameWithoutExtension}") }
            try {
                val cacheDir = LiteRtGpu.cacheDir(context).path
                return onThread(thread) {
                    val env = Environment.create()
                    try {
                        check(Accelerator.GPU in env.getAvailableAccelerators()) { "LiteRT reports no GPU accelerator" }
                        val options = CompiledModel.Options(Accelerator.GPU).apply {
                            gpuOptions = CompiledModel.GpuOptions(
                                precision = precision,
                                backend = backend,
                                serializationDir = cacheDir,
                                modelCacheKey = "${file.name}-${file.length()}-${backend.name}-${precision.name}",
                                serializeProgramCache = true,
                            )
                        }
                        val start = System.nanoTime()
                        val model = CompiledModel.create(file.path, options, env)
                        val ms = (System.nanoTime() - start) / 1_000_000
                        Triple(env, model, "LiteRT GPU ${backend.name} ${precision.name} (${file.name}, compiled in $ms ms)")
                    } catch (error: Throwable) {
                        env.close()
                        throw error
                    }
                }.let { (env, model, description) ->
                    try {
                        GpuFloatModel(thread, env, model, description)
                    } catch (error: Throwable) {
                        onThread(thread) { model.close(); env.close() }
                        throw error
                    }
                }
            } catch (error: Throwable) {
                thread.shutdown()
                throw error
            }
        }
    }
}
