package com.fersaiyan.cyanbridge.hil

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidPreferences
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectionResult
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.LiteRtVisionBackend
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.VisionFrame
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtGpu
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tensorflow.lite.Interpreter
import java.io.File
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min

/**
 * Walking Aid detector (the production YOLO11n .tflite) through LiteRtVisionBackend on the GPU (LiteRT 2.x
 * CompiledModel, Accelerator.GPU FP16) vs the CPU (XNNPACK) on the same images, for Google Device Run phones.
 * Not part of CI: skips unless wg_model points at a file and wg_fixture at a directory with manifest.json.
 *
 * Inputs under /data/local/tmp (Device Run clears app storage) are copied in by the shell user. The model is
 * installed as files/yolo11n_float16.tflite only when absent and deleted afterwards if this test created it;
 * Walking Aid settings are not changed (skips when YOLO-World is the selected detector).
 *
 * Fixture: manifest.json {images: [{file, cpu?: [{label, score, box}]}]} with 640x640 raw RGB `.rgb` files
 * (tools/litert-npu/make_yolo_fixture.py) or any image BitmapFactory decodes. `cpu` (host LiteRT CPU detections)
 * is optional and only adds an informational device-CPU-vs-host check.
 *
 * Arguments: wg_model, wg_fixture, wg_count (first N images, default 20), wg_out (JSONL; default
 * <external files>/litert-eval/walkingaid_gpu.jsonl, a bare file name goes in that directory).
 * Each check is one JSON line in wg_out and a `WG {...}` line in the log; the last is `WG_SUMMARY`.
 * The GPU backend's AcceleratorType is recorded at init and after every frame (LiteRtVisionBackend silently
 * falls back to the CPU when the GPU fails); gpu_active is false if it ever reported anything but GPU_DELEGATE.
 * Only asserts that both backends produced detection results.
 */
@RunWith(AndroidJUnit4::class)
class WalkingAidGpuBackendTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private lateinit var out: File
    private var currentPrecision = "default"

    @Test fun walkingAidGpuVsCpu() = runBlocking {
        val modelArg = args.getString("wg_model").orEmpty()
        val fixtureArg = args.getString("wg_fixture").orEmpty()
        assumeTrue("pass -e wg_model and -e wg_fixture", modelArg.isNotBlank() && fixtureArg.isNotBlank())
        val modelSource = stageFile(modelArg)
        val fixtureDir = stageDir(fixtureArg)
        assumeTrue("wg_model $modelArg is not a file", modelSource.isFile)
        assumeTrue("wg_fixture $fixtureArg has no manifest.json", File(fixtureDir, "manifest.json").isFile)
        assumeTrue("YOLO-World is the selected detector; not changing Walking Aid settings",
            WalkingAidPreferences.getYoloModelType(context) == WalkingAidPreferences.MODEL_TYPE_YOLO11)

        val evalDir = File(context.getExternalFilesDir(null), "litert-eval").apply { mkdirs() }
        out = args.getString("wg_out")?.let { if (it.startsWith("/")) File(it) else File(evalDir, it) }
            ?: File(evalDir, "walkingaid_gpu.jsonl")
        out.parentFile?.mkdirs()
        val soc = if (android.os.Build.VERSION.SDK_INT >= 31) {
            "${android.os.Build.SOC_MANUFACTURER}|${android.os.Build.SOC_MODEL}"
        } else {
            android.os.Build.HARDWARE
        }
        log("device", "model" to android.os.Build.MODEL, "soc" to soc, "board" to android.os.Build.BOARD,
            "sdk" to android.os.Build.VERSION.SDK_INT)

        val count = args.getString("wg_count")?.toInt() ?: 20
        val manifest = JSONObject(File(fixtureDir, "manifest.json").readText())
        val rows = manifest.getJSONArray("images").let { a -> (0 until min(count, a.length())).map(a::getJSONObject) }
        assumeTrue("fixture has no images", rows.isNotEmpty())

        // Install the detector where LiteRtVisionBackend looks for it; never replace an existing copy.
        val target = File(context.filesDir, "yolo11n_float16.tflite")
        val created = !target.exists()
        if (created) modelSource.copyTo(target)
        log("model", "source" to modelArg, "installed" to target.path, "created_by_test" to created,
            "bytes" to target.length(), "sha256" to sha256(target))
        // Optional GPU companion (wg_gpu_model): installed where WalkingAidModelInstaller puts it, same rules.
        val gpuTarget = File(context.filesDir, "yolo11n_gpu_fp16w.tflite")
        val gpuCreated = args.getString("wg_gpu_model")?.takeIf { it.isNotBlank() && !gpuTarget.exists() }?.let { arg ->
            stageFile(arg).copyTo(gpuTarget); true
        } ?: false
        log("gpu_model", "installed" to gpuTarget.exists(), "created_by_test" to gpuCreated,
            "sha256" to gpuTarget.takeIf { it.isFile }?.let(::sha256))
        try {
            acceleratorProbe(target)
            // Raw CompiledModel outputs per model file (|-separated; staged like wg_model) on CPU / GPU fp16 / GPU fp32.
            args.getString("wg_raw_models")?.split('|')?.map(String::trim)?.filter(String::isNotEmpty)?.forEach { path ->
                runCatching { rawProbe(stageFile(path), fixtureDir) }.onFailure { log("raw", "model" to path, "error" to it.toString()) }
            }

            // wg_gpu_precisions (e.g. "FP16,FP16_WITH_FP32_ACCUM,FP32"): the whole comparison once per GPU precision
            // (LiteRtGpu.precisionOverride); unset = the app's default. wg_gpu_backend forces OPENCL / OPENGL.
            LiteRtGpu.backendOverride = args.getString("wg_gpu_backend")?.let { CompiledModel.GpuOptions.Backend.valueOf(it) }
            val precisions = args.getString("wg_gpu_precisions")?.split(',')?.map(String::trim)?.filter(String::isNotEmpty)
                ?.map { CompiledModel.GpuOptions.Precision.valueOf(it) } ?: listOf(null)
            for (precision in precisions) {
                LiteRtGpu.precisionOverride = precision
                currentPrecision = precision?.name ?: "default"
                val tCpu = System.nanoTime()
                val cpu = LiteRtVisionBackend(context, LocalComputeBackend.CPU, loadDepth = false)
                val cpuInitMs = (System.nanoTime() - tCpu) / 1e6
                val tGpu = System.nanoTime()
                val gpu = LiteRtVisionBackend(context, LocalComputeBackend.GPU, loadDepth = false)
                val gpuInitMs = (System.nanoTime() - tGpu) / 1e6
                val cpuInfo = cpu.acceleratorInfo()
                val gpuInfo = gpu.acceleratorInfo()
                log("init", "backend" to "cpu", "init_ms" to cpuInitMs, "accelerator" to cpuInfo.type.name,
                    "details" to cpuInfo.details, "error" to cpu.detectorInitError)
                log("init", "backend" to "gpu", "init_ms" to gpuInitMs, "accelerator" to gpuInfo.type.name,
                    "details" to gpuInfo.details, "error" to gpu.detectorInitError)
                var gpuActive = gpuInfo.type.name == "GPU_DELEGATE"

                val cpuMs = mutableListOf<Double>()
                val gpuMs = mutableListOf<Double>()
                val cpuInferMs = mutableListOf<Long>()
                val gpuInferMs = mutableListOf<Long>()
                var cpuOk = 0
                var gpuOk = 0
                var cpuBoxes = 0
                var matched = 0
                var hostBoxes = 0
                var hostMatched = 0
                var maxScoreDiff = 0.0
                var anyScoreDiff = false
                try {
                    for (row in rows) {
                        val file = File(fixtureDir, row.getString("file"))
                        val bitmap = loadBitmap(file)
                        val frame = VisionFrame(bitmap = bitmap)
                        val (c, cWall) = timed { cpu.detect(frame) }
                        val (g, gWall) = timed { gpu.detect(frame) }
                        bitmap.recycle()
                        val gpuType = gpu.acceleratorInfo().type.name
                        if (gpuType != "GPU_DELEGATE") gpuActive = false
                        if (!c.isError) { cpuOk++; cpuMs += cWall; cpuInferMs += c.inferenceTimeMs }
                        if (!g.isError) { gpuOk++; gpuMs += gWall; gpuInferMs += g.inferenceTimeMs }
                        val m = if (!c.isError && !g.isError) matchCount(c.objects, g.objects) else 0
                        if (!c.isError && !g.isError) {
                            cpuBoxes += c.objects.size
                            matched += m
                            scoreDiff(c.objects, g.objects)?.let { d ->
                                maxScoreDiff = max(maxScoreDiff, d)
                                if (d > 0.0) anyScoreDiff = true
                            }
                        }
                        val host = row.optJSONArray("cpu")?.let(::hostObjects)
                        val hostMatch = if (host != null && !c.isError) matchCount(host, c.objects) else null
                        if (host != null && hostMatch != null) { hostBoxes += host.size; hostMatched += hostMatch }
                        log("image", "file" to file.name,
                            "cpu_ms" to cWall, "cpu_infer_ms" to c.inferenceTimeMs, "cpu_n" to c.objects.size, "cpu_error" to c.errorMessage,
                            "gpu_ms" to gWall, "gpu_infer_ms" to g.inferenceTimeMs, "gpu_n" to g.objects.size, "gpu_error" to g.errorMessage,
                            "gpu_accelerator" to gpuType,
                            "agreement" to if (c.objects.isEmpty()) null else m.toDouble() / c.objects.size,
                            "cpu_vs_host" to if (host.isNullOrEmpty() || hostMatch == null) null else hostMatch.toDouble() / host.size,
                            "cpu_labels" to JSONArray(c.objects.map { it.label }), "gpu_labels" to JSONArray(g.objects.map { it.label }))
                    }
                } finally {
                    val finalGpu = gpu.acceleratorInfo()
                    log("gpu_final", "accelerator" to finalGpu.type.name, "details" to finalGpu.details)
                    cpu.close()
                    gpu.close()
                }
                val agreement = if (cpuBoxes > 0) matched.toDouble() / cpuBoxes else null
                val cpuVsHost = if (hostBoxes > 0) hostMatched.toDouble() / hostBoxes else null
                val summary = mapOf(
                    "images" to rows.size, "cpu_ok" to cpuOk, "gpu_ok" to gpuOk,
                    "cpu_init_ms" to cpuInitMs, "gpu_init_ms" to gpuInitMs,
                    "cpu_median_ms" to median(cpuMs), "gpu_median_ms" to median(gpuMs),
                    "cpu_median_infer_ms" to median(cpuInferMs.map(Long::toDouble)),
                    "gpu_median_infer_ms" to median(gpuInferMs.map(Long::toDouble)),
                    "cpu_boxes" to cpuBoxes, "matched" to matched, "agreement" to agreement,
                    "max_matched_score_diff" to maxScoreDiff, "gpu_scores_differ" to anyScoreDiff,
                    "cpu_vs_host" to cpuVsHost, "gpu_active" to gpuActive,
                )
                log("summary", *summary.toList().toTypedArray())
                println("WG_SUMMARY precision=$currentPrecision gpu_active=$gpuActive cpu_median_ms=${fmt(median(cpuMs))} gpu_median_ms=${fmt(median(gpuMs))} " +
                    "cpu_infer_ms=${fmt(median(cpuInferMs.map(Long::toDouble)))} gpu_infer_ms=${fmt(median(gpuInferMs.map(Long::toDouble)))} " +
                    "agreement=${agreement?.let(::fmt)} ($matched/$cpuBoxes) cpu_vs_host=${cpuVsHost?.let(::fmt)} " +
                    "gpu_init_ms=${fmt(gpuInitMs)} cpu_init_ms=${fmt(cpuInitMs)} images=${rows.size} out=${out.path}")
                assertTrue("CPU backend produced no detection results (${cpu.detectorInitError})", cpuOk > 0)
                assertTrue("GPU backend produced no detection results (${gpu.detectorInitError})", gpuOk > 0)
            }
            LiteRtGpu.precisionOverride = null
            LiteRtGpu.backendOverride = null
        } finally {
            if (created) target.delete()
            if (gpuCreated) gpuTarget.delete()
        }
    }

    /**
     * What LiteRT itself reports, independent of LiteRtVisionBackend: available accelerators, and the input buffer
     * types a GPU CompiledModel of the same file asks for (OpenCL/GL/AHWB types mean the GPU accelerator owns the
     * input; HostMemory only suggests the CPU took the graph over).
     */
    /** First fixture image through CompiledModel on CPU and GPU: per-output min/max/mean and scores >= 0.35. */
    private fun rawProbe(model: File, fixtureDir: File) {
        val rgb = fixtureDir.listFiles { f -> f.name.endsWith(".rgb") }!!.minByOrNull { it.name }!!
        val bytes = rgb.readBytes()
        val meta = Interpreter(model).use { itp ->
            val input = itp.getInputTensor(0)
            Triple(input.dataType(), (0 until itp.outputTensorCount).map { i ->
                val t = itp.getOutputTensor(i)
                listOf(t.name(), t.dataType(), t.quantizationParams().scale, t.quantizationParams().zeroPoint)
            }, input.shape().contentToString())
        }
        val (inType, outs, inShape) = meta
        val runs = listOf(
            "cpu" to CompiledModel.Options(Accelerator.CPU),
            "gpu_fp16" to CompiledModel.Options(Accelerator.GPU).apply {
                gpuOptions = CompiledModel.GpuOptions(precision = CompiledModel.GpuOptions.Precision.FP16)
            },
            "gpu_fp32" to CompiledModel.Options(Accelerator.GPU).apply {
                gpuOptions = CompiledModel.GpuOptions(precision = CompiledModel.GpuOptions.Precision.FP32)
            },
        )
        for ((label, options) in runs) {
            val env = Environment.create()
            try {
                val compiled = CompiledModel.create(model.path, options, env)
                try {
                    val ins = compiled.createInputBuffers()
                    val outBufs = compiled.createOutputBuffers()
                    if (inType == org.tensorflow.lite.DataType.FLOAT32) {
                        ins[0].writeFloat(FloatArray(bytes.size) { (bytes[it].toInt() and 0xFF) / 255f })
                    } else {
                        ins[0].writeInt8(bytes)
                    }
                    compiled.run(ins, outBufs)
                    val stats = JSONArray()
                    outBufs.forEachIndexed { i, buf ->
                        val (name, type, scale, zero) = outs[i]
                        val values: FloatArray = if (type == org.tensorflow.lite.DataType.FLOAT32) {
                            buf.readFloat()
                        } else {
                            val sc = scale as Float; val zp = zero as Int
                            buf.readInt8().let { raw ->
                                FloatArray(raw.size) { j ->
                                    val q = if (type == org.tensorflow.lite.DataType.UINT8) raw[j].toInt() and 0xFF else raw[j].toInt()
                                    if (sc == 0f) q.toFloat() else (q - zp) * sc
                                }
                            }
                        }
                        stats.put(JSONObject(mapOf("name" to name, "type" to type.toString(), "n" to values.size,
                            "min" to (values.minOrNull() ?: 0f).toDouble(), "max" to (values.maxOrNull() ?: 0f).toDouble(),
                            "mean" to values.average(), "ge035" to values.count { it >= 0.35f })))
                    }
                    log("raw", "model" to model.name, "run" to label, "input" to "$inType $inShape", "image" to rgb.name,
                        "outputs" to stats)
                    ins.forEach { it.close() }; outBufs.forEach { it.close() }
                } finally {
                    compiled.close()
                }
            } catch (t: Throwable) {
                log("raw", "model" to model.name, "run" to label, "error" to t.toString())
            } finally {
                env.close()
            }
        }
    }

    private fun acceleratorProbe(model: File) {
        val env = runCatching { Environment.create() }.getOrElse {
            log("probe", "error" to it.toString())
            return
        }
        try {
            val available = runCatching { env.getAvailableAccelerators().map { it.name }.sorted() }
            var requirements: String? = null
            var error: String? = null
            if (available.getOrNull()?.contains(Accelerator.GPU.name) == true) {
                runCatching {
                    val options = CompiledModel.Options(Accelerator.GPU).apply {
                        gpuOptions = CompiledModel.GpuOptions(precision = CompiledModel.GpuOptions.Precision.FP16)
                    }
                    val inputName = Interpreter(model).use { it.getInputTensor(0).name() }
                    val compiled = CompiledModel.create(model.path, options, env)
                    try {
                        requirements = compiled.getInputBufferRequirements(inputName).supportedTypes.joinToString("|") { it.name }
                    } finally {
                        compiled.close()
                    }
                }.onFailure { error = it.toString() }
            }
            log("probe", "available" to available.getOrNull()?.let(::JSONArray), "available_error" to available.exceptionOrNull()?.toString(),
                "gpu_input_buffer_types" to requirements, "gpu_compile_error" to error)
        } finally {
            env.close()
        }
    }

    /** CPU boxes matched by a GPU box of the same label with IoU >= 0.5 (each GPU box used once). */
    private fun matchCount(reference: List<DetectedObject>, other: List<DetectedObject>): Int {
        val used = mutableSetOf<Int>()
        var matched = 0
        for (r in reference) {
            val j = other.indices.filter { it !in used && other[it].label == r.label }
                .maxByOrNull { iou(other[it].boundingBox, r.boundingBox) }
            if (j != null && iou(other[j].boundingBox, r.boundingBox) >= 0.5f) {
                used += j
                matched++
            }
        }
        return matched
    }

    /** Largest confidence difference over greedily matched pairs (FP16 GPU scores should differ slightly). */
    private fun scoreDiff(reference: List<DetectedObject>, other: List<DetectedObject>): Double? {
        val used = mutableSetOf<Int>()
        var worst: Double? = null
        for (r in reference) {
            val j = other.indices.filter { it !in used && other[it].label == r.label }
                .maxByOrNull { iou(other[it].boundingBox, r.boundingBox) } ?: continue
            if (iou(other[j].boundingBox, r.boundingBox) < 0.5f) continue
            used += j
            val d = kotlin.math.abs((other[j].confidence - r.confidence).toDouble())
            worst = max(worst ?: 0.0, d)
        }
        return worst
    }

    private fun hostObjects(array: JSONArray): List<DetectedObject> = (0 until array.length()).map { i ->
        val d = array.getJSONObject(i)
        val b = d.getJSONArray("box")
        DetectedObject(
            label = COCO_CLASSES.getOrElse(d.getInt("label")) { "object" },
            confidence = d.getDouble("score").toFloat(),
            boundingBox = NormalizedBox(b.getDouble(0).toFloat(), b.getDouble(1).toFloat(), b.getDouble(2).toFloat(), b.getDouble(3).toFloat()),
            position = "center",
        )
    }

    private fun loadBitmap(file: File): Bitmap {
        if (file.name.endsWith(".rgb")) {
            val rgb = file.readBytes()
            require(rgb.size == 640 * 640 * 3) { "${file.name}: expected 640x640 RGB bytes, got ${rgb.size}" }
            val pixels = IntArray(640 * 640) { i ->
                (0xFF shl 24) or ((rgb[3 * i].toInt() and 0xFF) shl 16) or
                    ((rgb[3 * i + 1].toInt() and 0xFF) shl 8) or (rgb[3 * i + 2].toInt() and 0xFF)
            }
            return Bitmap.createBitmap(pixels, 640, 640, Bitmap.Config.ARGB_8888)
        }
        return requireNotNull(BitmapFactory.decodeFile(file.path)) { "Cannot decode ${file.name}" }
    }

    private suspend fun timed(block: suspend () -> DetectionResult): Pair<DetectionResult, Double> {
        val t = System.nanoTime()
        val result = block()
        return result to (System.nanoTime() - t) / 1e6
    }

    private fun median(values: List<Double>): Double? = values.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }

    private fun fmt(value: Double?): String = value?.let { "%.2f".format(it) } ?: "null"

    private fun iou(a: NormalizedBox, b: NormalizedBox): Float {
        val w = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val h = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val inter = w * h
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union > 0f) inter / union else 0f
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Device Run clears app storage first: /data/local/tmp inputs are copied in by the shell user. */
    private fun stageFile(path: String): File {
        if (!path.startsWith("/data/local/tmp/")) return File(path)
        val dst = File(File(context.getExternalFilesDir(null), "walkingaid-gpu-in").apply { mkdirs() }, File(path).name)
        if (!dst.isFile) shell("cp $path ${dst.absolutePath}")
        return dst
    }

    private fun stageDir(path: String): File {
        if (!path.startsWith("/data/local/tmp/")) return File(path)
        val dst = File(File(context.getExternalFilesDir(null), "walkingaid-gpu-in"), File(path).name).apply { mkdirs() }
        shell("cp -r $path/. ${dst.absolutePath}/")
        return dst
    }

    private fun shell(command: String) {
        val t = System.nanoTime()
        instrumentation.uiAutomation.executeShellCommand(command).use { pfd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        }
        println("WG_STAGE $command s=${"%.1f".format((System.nanoTime() - t) / 1e9)}")
    }

    private fun log(event: String, vararg fields: Pair<String, Any?>) {
        val json = JSONObject()
        json.put("event", event)
        json.put("gpu_precision", currentPrecision)
        for ((k, v) in fields) json.put(k, v ?: JSONObject.NULL)
        val line = json.toString()
        println("WG $line")
        out.appendText(line + "\n")
    }

    private companion object {
        val COCO_CLASSES = arrayOf(
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck",
            "boat", "traffic light", "fire hydrant", "stop sign", "parking meter", "bench",
            "bird", "cat", "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra",
            "giraffe", "backpack", "umbrella", "handbag", "tie", "suitcase", "frisbee",
            "skis", "snowboard", "sports ball", "kite", "baseball bat", "baseball glove",
            "skateboard", "surfboard", "tennis racket", "bottle", "wine glass", "cup",
            "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich", "orange",
            "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch",
            "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse",
            "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
            "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier",
            "toothbrush",
        )
    }
}
