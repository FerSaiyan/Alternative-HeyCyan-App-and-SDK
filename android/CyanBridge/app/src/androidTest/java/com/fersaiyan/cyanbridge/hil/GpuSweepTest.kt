package com.fersaiyan.cyanbridge.hil

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Which LiteRT 2.x GPU settings and model variants are fastest on this phone's GPU, and do they still agree with
 * the CPU? Runs each model through CompiledModel on the CPU (reference) and on the GPU under a matrix of
 * GpuOptions, for Google Device Run phones. Not part of CI: skips unless gs_models and gs_inputs point at files.
 *
 * Arguments:
 *   gs_models  model files, "|"-separated (paths under /data/local/tmp are staged into app storage).
 *   gs_inputs  input files or directories, ","-separated. A `.raw` file is used for every model whose input it fills
 *              exactly as float32 (already preprocessed); a `.rgb` file (raw uint8 pixels) for every model whose input
 *              has that many elements, as pixel / 255. Quantized inputs are quantized with the tensor's scale/zero.
 *   gs_ref     index of the reference model (default 0): other models whose outputs have the same sizes are also
 *              compared with its CPU outputs (fp32 graph vs its int8/fp16 variants).
 *   gs_configs ","-separated runs (default below). "cpu", or "gpu" plus ":"-separated tokens: a precision
 *              (FP32, FP16, FP16_WITH_FP32_ACCUM), q (allowSrcQuantizedFcConvOps), cl / gl (OpenCL / OpenGL backend),
 *              tex (TEXTURE_2D buffers), cache (program cache in a fresh dir: compiled twice, cold and warm).
 *   gs_count   inputs per model (default 8), gs_iters timed runs (default 20, after 3 warm-up runs).
 *   gs_out     JSONL (default <external files>/litert-eval/gpu_sweep.jsonl; a bare name goes in that directory).
 *
 * Per (model, config) one `GS {...}` line and JSONL row: create_ms (and create_warm_ms with cache), first_ms,
 * median/p90 of write+run+read and of run alone, the input buffer types the compiled model asks for (GPU-owned
 * types mean the accelerator holds the input), and per output vs its own CPU run: min cosine, max abs diff, and the
 * Jaccard overlap of values >= 0.35 (detections/text pixels kept) — plus the same against the reference model.
 */
@RunWith(AndroidJUnit4::class)
class GpuSweepTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private lateinit var out: File

    private class Meta(
        val inputName: String, val inputType: DataType, val inputElements: Int, val inputScale: Float, val inputZero: Int,
        val outputs: List<OutMeta>,
    )
    private class OutMeta(val name: String, val type: DataType, val elements: Int, val scale: Float, val zero: Int)
    private class Input(val name: String, val values: FloatArray)

    @Test fun gpuSweep() {
        val models = args.getString("gs_models").orEmpty().split('|').map(String::trim).filter(String::isNotEmpty).map(::stage)
        val inputSources = args.getString("gs_inputs").orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).map(::stage)
        assumeTrue("pass -e gs_models and -e gs_inputs", models.isNotEmpty() && models.all(File::isFile) && inputSources.isNotEmpty())
        val evalDir = File(context.getExternalFilesDir(null), "litert-eval").apply { mkdirs() }
        out = args.getString("gs_out")?.let { if (it.startsWith("/")) File(it) else File(evalDir, it) } ?: File(evalDir, "gpu_sweep.jsonl")
        val soc = if (android.os.Build.VERSION.SDK_INT >= 31) "${android.os.Build.SOC_MANUFACTURER}|${android.os.Build.SOC_MODEL}" else android.os.Build.HARDWARE
        val available = runCatching {
            val env = Environment.create()
            try { env.getAvailableAccelerators().map { it.name } } finally { env.close() }
        }
        log("device", "model" to android.os.Build.MODEL, "soc" to soc, "board" to android.os.Build.BOARD,
            "accelerators" to available.getOrNull()?.let(::JSONArray), "accelerators_error" to available.exceptionOrNull()?.toString())

        val inputFiles = inputSources.flatMap { f -> if (f.isDirectory) f.listFiles().orEmpty().sortedBy { it.name } else listOf(f) }
            .filter { it.name.endsWith(".raw") || it.name.endsWith(".rgb") }
        val count = args.getString("gs_count")?.toInt() ?: 8
        val iters = args.getString("gs_iters")?.toInt() ?: 20
        val configs = (args.getString("gs_configs") ?: DEFAULT_CONFIGS).split(',').map(String::trim).filter(String::isNotEmpty)
        val refIndex = args.getString("gs_ref")?.toInt() ?: 0

        // The test process has a 256 MB Java heap: go model by model, share decoded inputs between models, and keep
        // only the reference model's CPU outputs across models.
        val metas = models.map(::meta)
        val cache = HashMap<String, Input>()
        fun inputsOf(i: Int) = inputsFor(metas[i], inputFiles, cache).take(count)
        fun cpuOf(i: Int, inputs: List<Input>) =
            runCatching { runAll(models[i], metas[i], inputs, CompiledModel.Options(Accelerator.CPU)) }
                .onFailure { log("cpu_ref", "model" to models[i].name, "error" to it.toString()) }.getOrNull()
        val refInputs = inputsOf(refIndex)
        val ref = cpuOf(refIndex, refInputs)
        for ((i, model) in models.withIndex()) {
            val meta = metas[i]
            val inputs = inputsOf(i)
            log("model", "model" to model.name, "bytes" to model.length(), "input" to "${meta.inputType} ${meta.inputElements}",
                "inputs" to JSONArray(inputs.map { it.name }),
                "outputs" to JSONArray(meta.outputs.map { "${it.name}:${it.type}:${it.elements}" }))
            if (inputs.isEmpty()) continue
            val sameAsRef = i != refIndex && ref != null && inputs.map { it.name } == refInputs.map { it.name } &&
                metas[refIndex].outputs.map { it.elements } == meta.outputs.map { it.elements }
            val ownCpu = if (i == refIndex) ref else cpuOf(i, inputs)
            for (config in configs) {
                runCatching { sweepOne(model, meta, inputs, config, iters, ownCpu, if (sameAsRef) ref else null) }
                    .onFailure { log("run", "model" to model.name, "config" to config, "error" to it.toString()) }
            }
        }
        println("GS_DONE out=${out.path}")
    }

    private fun sweepOne(
        model: File, meta: Meta, inputs: List<Input>, config: String, iters: Int,
        ownCpu: List<List<FloatArray>>?, refCpu: List<List<FloatArray>>?,
    ) {
        val tokens = config.split(':')
        val cacheDir = if ("cache" in tokens) File(context.noBackupFilesDir, "gs-cache/${model.nameWithoutExtension}-${config.replace(':', '_')}")
            .apply { deleteRecursively(); mkdirs() } else null
        val options = optionsFor(tokens, model, cacheDir)
        val env = Environment.create()
        try {
            var t = System.nanoTime()
            var compiled = CompiledModel.create(model.path, options, env)
            val createMs = ms(t)
            var createWarmMs: Double? = null
            if (cacheDir != null) {
                compiled.close()
                t = System.nanoTime()
                compiled = CompiledModel.create(model.path, options, env)
                createWarmMs = ms(t)
            }
            try {
                val bufferTypes = runCatching { compiled.getInputBufferRequirements(meta.inputName).supportedTypes.joinToString("|") { it.name } }.getOrNull()
                val ins = compiled.createInputBuffers()
                val outs = compiled.createOutputBuffers()
                try {
                    // Numerics on every input; the first run of the first input is timed as "first".
                    val results = mutableListOf<List<FloatArray>>()
                    var firstMs = 0.0
                    for ((k, input) in inputs.withIndex()) {
                        t = System.nanoTime()
                        write(ins[0], meta, input.values)
                        compiled.run(ins, outs)
                        results += read(outs, meta)
                        if (k == 0) firstMs = ms(t)
                    }
                    // Timing on the first input: warm-up, then write+run+read and run alone.
                    val x = inputs[0].values
                    repeat(3) { write(ins[0], meta, x); compiled.run(ins, outs); read(outs, meta) }
                    val total = mutableListOf<Double>()
                    val runOnly = mutableListOf<Double>()
                    repeat(iters) {
                        val t0 = System.nanoTime()
                        write(ins[0], meta, x)
                        val t1 = System.nanoTime()
                        compiled.run(ins, outs)
                        val t2 = System.nanoTime()
                        read(outs, meta)
                        total += (System.nanoTime() - t0) / 1e6
                        runOnly += (t2 - t1) / 1e6
                    }
                    val row = linkedMapOf<String, Any?>(
                        "model" to model.name, "config" to config, "create_ms" to createMs, "create_warm_ms" to createWarmMs,
                        "first_ms" to firstMs, "median_ms" to pct(total, 50), "p90_ms" to pct(total, 90),
                        "run_median_ms" to pct(runOnly, 50), "run_p90_ms" to pct(runOnly, 90),
                        "input_buffer_types" to bufferTypes, "inputs" to inputs.size,
                    )
                    ownCpu?.let { row["vs_cpu"] = compare(meta, results, it) }
                    refCpu?.let { row["vs_ref"] = compare(meta, results, it) }
                    log("run", *row.toList().toTypedArray())
                } finally {
                    (ins + outs).forEach { it.close() }
                }
            } finally {
                compiled.close()
            }
        } finally {
            env.close()
            cacheDir?.deleteRecursively()
        }
    }

    private fun optionsFor(tokens: List<String>, model: File, cacheDir: File?): CompiledModel.Options {
        if (tokens.first() == "cpu") return CompiledModel.Options(Accelerator.CPU)
        val precision = tokens.firstNotNullOfOrNull { tok -> CompiledModel.GpuOptions.Precision.entries.firstOrNull { it.name == tok } }
            ?: CompiledModel.GpuOptions.Precision.DEFAULT
        val backend = when {
            "gl" in tokens -> CompiledModel.GpuOptions.Backend.OPENGL
            "cl" in tokens -> CompiledModel.GpuOptions.Backend.OPENCL
            else -> null
        }
        return CompiledModel.Options(Accelerator.GPU).apply {
            gpuOptions = CompiledModel.GpuOptions(
                precision = precision,
                allowSrcQuantizedFcConvOps = if ("q" in tokens) true else null,
                backend = backend,
                bufferStorageType = if ("tex" in tokens) CompiledModel.GpuOptions.BufferStorageType.TEXTURE_2D else null,
                serializationDir = cacheDir?.path,
                modelCacheKey = cacheDir?.let { "${model.name}-${model.length()}" },
                serializeProgramCache = if (cacheDir != null) true else null,
            )
        }
    }

    private fun runAll(model: File, meta: Meta, inputs: List<Input>, options: CompiledModel.Options): List<List<FloatArray>> {
        val env = Environment.create()
        try {
            val compiled = CompiledModel.create(model.path, options, env)
            try {
                val ins = compiled.createInputBuffers()
                val outs = compiled.createOutputBuffers()
                try {
                    return inputs.map { input ->
                        write(ins[0], meta, input.values)
                        compiled.run(ins, outs)
                        read(outs, meta)
                    }
                } finally {
                    (ins + outs).forEach { it.close() }
                }
            } finally {
                compiled.close()
            }
        } finally {
            env.close()
        }
    }

    /** Per output: min cosine over inputs, max abs diff, mean Jaccard of the >= 0.35 sets (only for [0, 1] outputs). */
    private fun compare(meta: Meta, got: List<List<FloatArray>>, want: List<List<FloatArray>>): JSONArray {
        val arr = JSONArray()
        for (o in meta.outputs.indices) {
            var minCos = 1.0
            var maxDiff = 0.0
            var jaccardSum = 0.0
            var jaccardN = 0
            for (k in got.indices) {
                val g = got[k][o]
                val w = want.getOrNull(k)?.getOrNull(o) ?: continue
                if (g.size != w.size) continue
                minCos = minOf(minCos, cosine(g, w))
                for (j in g.indices) maxDiff = max(maxDiff, abs(g[j] - w[j]).toDouble())
                if (w.all { it in -1e-3f..1.001f }) {
                    var inter = 0
                    var union = 0
                    for (j in g.indices) {
                        val a = g[j] >= 0.35f
                        val b = w[j] >= 0.35f
                        if (a && b) inter++
                        if (a || b) union++
                    }
                    jaccardSum += if (union == 0) 1.0 else inter.toDouble() / union
                    jaccardN++
                }
            }
            arr.put(JSONObject(mapOf("output" to meta.outputs[o].name, "min_cos" to minCos, "max_abs_diff" to maxDiff,
                "jaccard035" to if (jaccardN > 0) jaccardSum / jaccardN else null)))
        }
        return arr
    }

    private fun meta(model: File): Meta = Interpreter(model).use { itp ->
        val input = itp.getInputTensor(0)
        Meta(
            input.name(), input.dataType(), input.numElements(),
            input.quantizationParams().scale, input.quantizationParams().zeroPoint,
            (0 until itp.outputTensorCount).map { i ->
                val t = itp.getOutputTensor(i)
                OutMeta(t.name(), t.dataType(), t.numElements(), t.quantizationParams().scale, t.quantizationParams().zeroPoint)
            },
        )
    }

    private fun inputsFor(meta: Meta, files: List<File>, cache: MutableMap<String, Input>): List<Input> = files.mapNotNull { f ->
        when {
            f.name.endsWith(".raw") && f.length() == meta.inputElements * 4L -> cache.getOrPut(f.name) {
                val fb = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                Input(f.name, FloatArray(meta.inputElements).also { fb.get(it) })
            }
            f.name.endsWith(".rgb") && f.length() == meta.inputElements.toLong() -> cache.getOrPut(f.name) {
                val bytes = f.readBytes()
                Input(f.name, FloatArray(bytes.size) { (bytes[it].toInt() and 0xFF) / 255f })
            }
            else -> null
        }
    }

    private fun write(buffer: TensorBuffer, meta: Meta, x: FloatArray) {
        when (meta.inputType) {
            DataType.FLOAT32 -> buffer.writeFloat(x)
            DataType.INT8, DataType.UINT8 -> {
                val (lo, hi) = if (meta.inputType == DataType.INT8) -128 to 127 else 0 to 255
                val scale = if (meta.inputScale > 0f) meta.inputScale else 1f
                buffer.writeInt8(ByteArray(x.size) { ((x[it] / scale).roundToInt() + meta.inputZero).coerceIn(lo, hi).toByte() })
            }
            DataType.INT16 -> {
                val scale = if (meta.inputScale > 0f) meta.inputScale else 1f
                buffer.writeInt16(ShortArray(x.size) { ((x[it] / scale).roundToInt() + meta.inputZero).coerceIn(-32768, 32767).toShort() })
            }
            else -> error("unsupported input type ${meta.inputType}")
        }
    }

    private fun read(buffers: List<TensorBuffer>, meta: Meta): List<FloatArray> = buffers.mapIndexed { i, buf ->
        val o = meta.outputs[i]
        when (o.type) {
            DataType.FLOAT32 -> buf.readFloat()
            DataType.INT8, DataType.UINT8 -> buf.readInt8().let { raw ->
                FloatArray(raw.size) { j ->
                    val q = if (o.type == DataType.UINT8) raw[j].toInt() and 0xFF else raw[j].toInt()
                    if (o.scale == 0f) q.toFloat() else (q - o.zero) * o.scale
                }
            }
            DataType.INT16 -> buf.readInt16().let { raw -> FloatArray(raw.size) { j -> if (o.scale == 0f) raw[j].toFloat() else (raw[j] - o.zero) * o.scale } }
            DataType.INT32 -> buf.readInt().let { raw -> FloatArray(raw.size) { raw[it].toFloat() } }
            else -> error("unsupported output type ${o.type}")
        }
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i].toDouble() * b[i]
            na += a[i].toDouble() * a[i]
            nb += b[i].toDouble() * b[i]
        }
        return if (na == 0.0 && nb == 0.0) 1.0 else dot / (sqrt(na) * sqrt(nb) + 1e-12)
    }

    private fun pct(values: List<Double>, p: Int): Double? =
        values.sorted().let { if (it.isEmpty()) null else it[((it.size - 1) * p / 100.0).roundToInt()] }

    private fun ms(start: Long) = (System.nanoTime() - start) / 1e6

    private fun log(event: String, vararg fields: Pair<String, Any?>) {
        val obj = JSONObject().put("event", event)
        fields.forEach { (k, v) -> obj.put(k, v ?: JSONObject.NULL) }
        out.appendText(obj.toString() + "\n")
        println("GS $obj")
    }

    /** Device Run clears app storage first: /data/local/tmp inputs are copied in by the shell user. */
    private fun stage(path: String): File {
        if (!path.startsWith("/data/local/tmp/")) return File(path)
        val dst = File(File(context.getExternalFilesDir(null), "gpu-sweep-in").apply { mkdirs() }, File(path).name)
        if (!dst.exists()) {
            instrumentation.uiAutomation.executeShellCommand("cp -r $path ${dst.absolutePath}").use { pfd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
            }
        }
        return dst
    }

    private companion object {
        const val DEFAULT_CONFIGS = "cpu,gpu:FP32,gpu:FP16,gpu:FP16_WITH_FP32_ACCUM,gpu:FP32:q,gpu:FP16:q,gpu:FP16:gl,gpu:FP16:tex,gpu:FP16:cache"
    }
}
