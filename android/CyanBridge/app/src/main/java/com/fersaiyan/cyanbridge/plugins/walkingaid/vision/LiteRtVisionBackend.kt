package com.fersaiyan.cyanbridge.plugins.walkingaid.vision

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.google.ai.edge.litert.CompiledModel
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Tensor
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.localmodels.engine.GpuFloatModel
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtGpu
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuModel
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuModelFactory
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifactDownloader
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.localmodels.engine.NpuFloatRunner
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidYoloxModels
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class LiteRtVisionBackend(
    private val context: Context,
    private val computeBackend: LocalComputeBackend? = null,
    private val loadDepth: Boolean = true,
    /** Tests: run this detector file (e.g. "yolo11n_float16.tflite") instead of the preferred installed one. */
    private val detectorFileName: String? = null,
    /**
     * The processor the wearer chose for the detector in Walking Aid settings (null = automatic). Falls back down the
     * NPU -> GPU -> CPU list when it cannot run; a chosen GPU is kept even where the CPU would be a little faster.
     */
    private val detectorBackend: LocalComputeBackend? = null,
) : VisionBackend {

    private var detectorInterpreter: Interpreter? = null
    // Qualcomm NPU detector (AOT model for this SoC). detectorInterpreter stays loaded on CPU for
    // tensor metadata and as the fallback.
    @Volatile
    private var npuDetector: LiteRtNpuModel? = null
    // Per-SoC YOLO11n build from cyanbridge-npu-models (its own tensor layout, decoded by decodeCatalogNpuOutputs).
    @Volatile
    private var npuRunner: NpuFloatRunner? = null
    // Depth Anything V2 (NPU -> GPU -> CPU), opened on first use so YOLO never waits for it.
    private val depthEstimator: WalkingAidDepthEstimator? = if (loadDepth) WalkingAidDepthEstimator(context, computeBackend) else null

    // Detector on the GPU (LiteRT 2.x CompiledModel). detectorInterpreter stays loaded on CPU for tensor metadata
    // and as the fallback, as with the NPU detector.
    @Volatile
    private var gpuDetector: GpuFloatModel? = null
    // The detector file in use, so an NPU that fails mid-session can hand over to the GPU.
    private var detectorModelFile: File? = null
    // The YOLOX walking detector (WalkingAidYoloxModels, the default since 2026-12-04): 416 letterbox input, decoded
    // boxes + 40 class scores. Otherwise YOLO11n (installs that only have it) or YOLO-World.
    private var isYolox = false
    private var yoloxLabels: List<String> = WalkingAidYoloxModels.LABELS

    private var activeAcceleratorInfo: AcceleratorInfo = AcceleratorInfo(
        type = AcceleratorType.XNNPACK_CPU,
        delegatedOperators = 0,
        totalOperators = 0,
        details = "Initializing...",
    )

    var detectorInitError: String? = null
        private set
    val depthInitError: String?
        get() = depthEstimator?.initError

    val isDetectorModelLoaded: Boolean
        get() = detectorInterpreter != null

    val isDepthModelLoaded: Boolean
        get() = depthEstimator?.accelerator != null

    private var modelWidth = 640
    private var modelHeight = 640
    private var detectorInputNchw = false
    private var detectorInputType = DataType.FLOAT32
    private var detectorInputScale = 1f
    private var detectorInputZeroPoint = 0

    init {
        initDetector()
    }

    private fun initDetector() {
        try {
            val isYoloWorld = com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidPreferences.getYoloModelType(context) == com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidPreferences.MODEL_TYPE_YOLO_WORLD
            val modelFile = if (detectorFileName != null) {
                locateModel(detectorFileName)
            } else if (isYoloWorld) {
                locateModel("yolo_world.tflite")
                    ?: locateModel("yolo_world_v2_s.tflite")
                    ?: locateModel("yoloworld.tflite")
            } else {
                // The YOLOX walking detector when it is installed; installs that only have YOLO11n keep using it.
                WalkingAidYoloxModels.ORIGINAL_TEST_FILE.takeIf { BuildConfig.DEBUG }?.let(::locateModel)
                    ?: locateModel(WalkingAidYoloxModels.CPU_GPU.localName)
                    ?: locateModel("yolo11n_float16.tflite") ?: locateModel("yolov11n.tflite")
            }
            if (modelFile == null) {
                detectorInitError = "YOLO TFLite model file missing or empty"
                Log.w(TAG, "YOLO TFLite model not found in app files or assets yet; vision detection will await model installation.")
                return
            }

            detectorModelFile = modelFile
            val original = modelFile.name == WalkingAidYoloxModels.ORIGINAL_TEST_FILE
            isYolox = original || WalkingAidYoloxModels.isDetectorFile(modelFile.name)
            yoloxLabels = if (original) COCO_CLASSES.asList() else WalkingAidYoloxModels.LABELS
            Log.i(TAG, "Detector file: ${modelFile.name}")
            if (isYolox) {
                // Known before the CPU interpreter is read: the NPU and GPU builds are checked against this size.
                modelWidth = WalkingAidYoloxModels.INPUT_SIZE
                modelHeight = WalkingAidYoloxModels.INPUT_SIZE
            }
            val modelBuffer = loadModelFile(modelFile)
            val options = Interpreter.Options()

            val chosen = detectorBackend ?: computeBackend
            val targetBackend = chosen
                ?: automaticBackend(npuInstalled = catalogNpuFile(modelFile) != null || npuDetectorFile(modelFile) != null)
            Log.i(TAG, "Detector processor: ${chosen?.let { "$it, chosen in the settings" } ?: "automatic, trying $targetBackend first"}")

            var accelType = AcceleratorType.XNNPACK_CPU
            var details = "Defaulting to XNNPACK CPU acceleration"
            var delegatedOps = 0
            when (targetBackend) {
                LocalComputeBackend.NPU_EXPERIMENTAL -> openCatalogNpuDetector(modelFile)?.let { runner ->
                    npuRunner = runner
                    accelType = AcceleratorType.NPU_ON_DEVICE
                    details = "${runner.artifact.vendor?.label} NPU via LiteRT CompiledModel (${runner.artifact.localName})"
                    Log.i(TAG, details)
                } ?: openNpuDetector(modelFile)?.let { (npu, aotName) ->
                    npuDetector = npu
                    accelType = AcceleratorType.NPU_ON_DEVICE
                    details = "Qualcomm NPU via LiteRT CompiledModel ($aotName)"
                    Log.i(TAG, details)
                } ?: run {
                    // NNAPI is gone from LiteRT 2.x: without an NPU build for this phone, the GPU is next.
                    Log.i(TAG, "No NPU detector for this phone, falling back to GPU")
                    tryGpuDetector(modelFile)?.let { (acc, det, ops) ->
                        accelType = acc
                        details = det
                        delegatedOps = ops
                    }
                }
                LocalComputeBackend.GPU -> {
                    tryGpuDetector(modelFile)?.let { (acc, det, ops) ->
                        accelType = acc
                        details = det
                        delegatedOps = ops
                    }
                }
                LocalComputeBackend.CPU -> Unit
            }

            if (detectorInterpreter == null) {
                options.setUseXNNPACK(true)
                options.setNumThreads(4)
                detectorInterpreter = Interpreter(modelBuffer, options)
                if (npuDetector == null && npuRunner == null && gpuDetector == null) {
                    accelType = AcceleratorType.XNNPACK_CPU
                    details = "LiteRT XNNPACK CPU engine initialized (4 threads)"
                    Log.i(TAG, details)
                }
            }

            // Read model dimensions if available
            detectorInterpreter?.getInputTensor(0)?.shape()?.let { shape ->
                if (shape.size == 4) {
                    detectorInputNchw = shape[1] == 3
                    modelHeight = if (detectorInputNchw) shape[2] else shape[1]
                    modelWidth = if (detectorInputNchw) shape[3] else shape[2]
                }
            }
            detectorInterpreter?.getInputTensor(0)?.let { tensor ->
                detectorInputType = tensor.dataType()
                detectorInputScale = tensor.quantizationParams().scale.takeIf { it > 0f } ?: 1f
                detectorInputZeroPoint = tensor.quantizationParams().zeroPoint
            }
            gpuDetector?.takeIf { detectorBackend != LocalComputeBackend.GPU }?.let { gpu ->
                val interpreter = detectorInterpreter ?: return@let
                runCatching { cpuBeatsGpu(gpu, interpreter) }
                    .onFailure { Log.w(TAG, "Detector speed check failed; keeping the GPU: ${it.message}") }
                    .getOrNull()?.let { reason ->
                        Log.i(TAG, reason)
                        gpu.close()
                        gpuDetector = null
                        accelType = AcceleratorType.XNNPACK_CPU
                        details = "LiteRT XNNPACK CPU engine initialized (4 threads); $reason"
                        delegatedOps = 0
                    }
            }
            val tensorSummary = detectorInterpreter?.let { interpreter ->
                val input = interpreter.getInputTensor(0)
                val outputs = (0 until interpreter.outputTensorCount).joinToString { index ->
                    val tensor = interpreter.getOutputTensor(index)
                    "${tensor.name()}=${tensor.shape().contentToString()}:${tensor.dataType()}" +
                        "(scale=${tensor.quantizationParams().scale},zero=${tensor.quantizationParams().zeroPoint})"
                }
                "input=${input.shape().contentToString()}:${input.dataType()}" +
                    "(scale=${input.quantizationParams().scale},zero=${input.quantizationParams().zeroPoint}), " +
                    "outputs=[$outputs]"
            }.orEmpty()
            activeAcceleratorInfo = AcceleratorInfo(
                type = accelType,
                delegatedOperators = delegatedOps,
                totalOperators = 0,
                details = "$details; $tensorSummary",
            )
            Log.i(TAG, "YOLO tensor layout: $tensorSummary")
        } catch (e: Exception) {
            detectorInitError = "Failed initializing YOLO detector in LiteRT: ${e.message}"
            Log.e(TAG, "Failed initializing YOLO detector in LiteRT: ${e.message}", e)
        }
    }

    /**
     * The NPU detector is `<detector name>_<Vendor>_<SoC>.tflite` (e.g. `_Qualcomm_SM8650`, `_MediaTek_MT6989`)
     * next to the plain model, compiled for this phone's SoC with the QAIRT version the app ships (docs/NPU_ON_DEVICE.md).
     */
    private fun openNpuDetector(modelFile: File): Pair<LiteRtNpuModel, String>? {
        if (!LiteRtNpuModelFactory.AVAILABLE) return null
        val npu = LiteRtNpuSupport.status(context)
        if (!npu.available) {
            Log.i(TAG, "NPU detector skipped: ${npu.reason}")
            return null
        }
        val aotName = "${modelFile.nameWithoutExtension}_${npu.modelTag}.tflite"
        val aotFile = npuDetectorFile(modelFile) ?: run {
            Log.i(TAG, "NPU detector skipped: $aotName is not installed")
            return null
        }
        return runCatching { LiteRtNpuModelFactory.open(context, aotFile.absolutePath) to aotName }
            .onFailure { Log.w(TAG, "NPU detector failed to load; using GPU/CPU: ${it.message}", it) }
            .getOrNull()
    }

    /**
     * The installed per-SoC build of the detector for this phone (WalkingAidModelInstaller fetches it with the
     * detector): YOLOX from WalkingAidYoloxModels, YOLO11n from the generated NPU list.
     */
    private fun catalogNpuFile(modelFile: File): Pair<NpuArtifacts.Artifact, File>? {
        if (!LiteRtNpuModelFactory.AVAILABLE) return null
        val artifact = when {
            WalkingAidYoloxModels.isDetectorFile(modelFile.name) -> WalkingAidYoloxModels.npuArtifact(context)
            modelFile.name.startsWith("yolo11n") -> NpuArtifacts.forDevice(context, NpuArtifacts.Model.YOLO11N)
            else -> null
        } ?: return null
        val file = File(context.filesDir, artifact.localName)
        return if (NpuArtifactDownloader.isInstalled(file, artifact)) artifact to file else null
    }

    private fun openCatalogNpuDetector(modelFile: File): NpuFloatRunner? {
        val (artifact, file) = catalogNpuFile(modelFile) ?: return null
        val npu = LiteRtNpuSupport.status(context)
        if (!npu.available) {
            Log.i(TAG, "NPU detector skipped: ${npu.reason}")
            return null
        }
        val input = artifact.inputs.singleOrNull()
        if (input == null || !input.shape.contentEquals(intArrayOf(1, modelHeight, modelWidth, 3))) {
            Log.w(TAG, "NPU detector ${artifact.localName} input ${input?.shape?.contentToString()} does not fit; skipped")
            return null
        }
        return runCatching { NpuFloatRunner.open(context, artifact, file.absolutePath) }
            .onFailure { Log.w(TAG, "NPU detector failed to load; using GPU/CPU: ${it.message}", it) }
            .getOrNull()
    }

    /** RGB in [0, 1], NHWC, from the resized frame's pixels (the layout every catalog YOLO11n build takes). */
    private fun catalogInput(pixels: IntArray): FloatArray {
        val input = FloatArray(pixels.size * 3)
        for ((i, pixel) in pixels.withIndex()) {
            input[i * 3] = ((pixel shr 16) and 0xFF) / 255f
            input[i * 3 + 1] = ((pixel shr 8) and 0xFF) / 255f
            input[i * 3 + 2] = (pixel and 0xFF) / 255f
        }
        return input
    }

    private fun runCatalogNpuDetector(runner: NpuFloatRunner, pixels: IntArray): DetectorOutput =
        decodeCatalogNpuOutputs(runner.run(catalogInput(pixels)))

    /**
     * Catalog YOLO11n builds output corner boxes [1, N, 4] in input pixels plus either (max score [1, N], class
     * probabilities [1, N, C]) or two [1, N] tensors, class index and score (told apart by range: indices exceed 1).
     */
    private fun decodeCatalogNpuOutputs(outputs: List<FloatArray>): DetectorOutput {
        val boxesFlat = outputs.firstOrNull { it.size % 4 == 0 && outputs.any { o -> o.size * 4 == it.size } }
            ?: error("No [1, N, 4] boxes among NPU outputs ${outputs.map { it.size }}")
        val n = boxesFlat.size / 4
        val perBox = outputs.filter { it !== boxesFlat && it.size == n }
        val probs = outputs.firstOrNull { it !== boxesFlat && it.size > n && it.size % n == 0 }
        val (classIdx, scores) = if (probs != null) {
            val classes = probs.size / n
            val idx = FloatArray(n)
            val best = FloatArray(n)
            for (i in 0 until n) {
                var bc = 0
                var bs = probs[i * classes]
                for (c in 1 until classes) {
                    val v = probs[i * classes + c]
                    if (v > bs) { bs = v; bc = c }
                }
                idx[i] = bc.toFloat()
                best[i] = bs
            }
            idx to (perBox.firstOrNull() ?: best)
        } else {
            require(perBox.size == 2) { "Expected class and score outputs, got ${outputs.map { it.size }}" }
            val (a, b) = perBox
            if ((a.maxOrNull() ?: 0f) > 1.5f) a to b else b to a
        }
        val values = FloatArray(4 * n)
        for (i in 0 until n) for (c in 0 until 4) values[c * n + i] = boxesFlat[i * 4 + c]
        return DetectorOutput(
            channelCount = 4,
            boxCount = n,
            values = values,
            boxesAreCorners = true,
            classIndices = classIdx,
            confidenceScores = scores,
            boxesInPixels = true,
        )
    }

    /** `<detector stem>_<Vendor>_<SoC>.tflite` for this phone, when installed. */
    private fun npuDetectorFile(modelFile: File): File? {
        if (!LiteRtNpuModelFactory.AVAILABLE) return null
        val tag = runCatching { LiteRtNpuSupport.status(context).modelTag }.getOrNull() ?: return null
        return locateModel("${modelFile.nameWithoutExtension}_$tag.tflite")
    }

    /**
     * The detector on the GPU: its GPU companion (WalkingAidModelCatalog.gpuCompanions, the float YOLO11n graph with
     * fp16 weights, the same outputs as the catalog NPU builds) through [LiteRtGpu]: OpenCL on Snapdragon, OpenGL
     * elsewhere, program cache, and a check against the same file on the CPU before frames depend on it. The CPU
     * model itself is never tried on the GPU: its UINT8 I/O came back as zeros or wrong values on every phone
     * (Device Run 2026-11-25/27).
     */
    private fun tryGpuDetector(modelFile: File): Triple<AcceleratorType, String, Int>? {
        val gpuFile = com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidModelInstaller.gpuCompanionFile(context, modelFile)
            ?: run {
                Log.i(TAG, "No GPU build installed for ${modelFile.name}; using the CPU")
                return null
            }
        val probe = FloatArray(modelWidth * modelHeight * 3) { i ->
            val pixel = i / 3
            val x = pixel % modelWidth
            val y = pixel / modelWidth
            ((x * 7 + y * 13 + (i % 3) * 61 + ((x / 32 + y / 32) % 2) * 96) and 0xFF) / 255f
        }
        val gpu = runCatching { LiteRtGpu.open(context, gpuFile, GPU_PRECISION, listOf(probe)) }
            .onFailure { Log.w(TAG, "LiteRT GPU failed, falling back to CPU: ${it.message}", it) }
            .getOrNull() ?: return null
        gpuDetector = gpu
        Log.i(TAG, gpu.description)
        return Triple(AcceleratorType.GPU_DELEGATE, gpu.description, 0)
    }

    private fun runGpuDetector(gpu: GpuFloatModel, pixels: IntArray): DetectorOutput =
        decodeCatalogNpuOutputs(gpu.run(catalogInput(pixels)))

    /** The CPU model's input buffer (its layout, type and quantization) from the resized frame's pixels. */
    private fun cpuInput(interpreter: Interpreter, pixels: IntArray): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(interpreter.getInputTensor(0).numBytes()).order(ByteOrder.nativeOrder())
        if (detectorInputNchw) {
            for (channel in 0..2) for (pixel in pixels) putDetectorInputValue(buffer, pixelChannel(pixel, channel))
        } else {
            for (pixel in pixels) {
                putDetectorInputValue(buffer, pixelChannel(pixel, 0))
                putDetectorInputValue(buffer, pixelChannel(pixel, 1))
                putDetectorInputValue(buffer, pixelChannel(pixel, 2))
            }
        }
        buffer.rewind()
        return buffer
    }

    /**
     * Keeps the GPU only where it beats the CPU model, decoding included: on the Pixel 10 the GPU path took 93 ms per
     * frame against 45 ms for the CPU int8 model, while Snapdragon / MediaTek / Exynos GPUs were faster (Device Run
     * 2026-11-27). Times two runs of each after a warm-up on a patterned frame. Returns the reason when the CPU wins.
     */
    private fun cpuBeatsGpu(gpu: GpuFloatModel, interpreter: Interpreter): String? {
        val pixels = IntArray(modelWidth * modelHeight) { i ->
            val x = i % modelWidth
            val y = i / modelWidth
            val v = (x * 7 + y * 13 + ((x / 32 + y / 32) % 2) * 96) and 0xFF
            (0xFF shl 24) or (v shl 16) or (((v + 61) and 0xFF) shl 8) or ((v + 122) and 0xFF)
        }
        fun best(block: () -> Unit): Long {
            block()
            return (0 until 2).minOf {
                val t = SystemClock.elapsedRealtimeNanos()
                block()
                SystemClock.elapsedRealtimeNanos() - t
            } / 1_000_000
        }
        val gpuMs = best { if (isYolox) gpu.run(catalogInput(pixels)) else runGpuDetector(gpu, pixels) }
        val cpuMs = best { if (isYolox) runRaw(interpreter, cpuInput(interpreter, pixels)) else runDetector(interpreter, cpuInput(interpreter, pixels)) }
        Log.i(TAG, "Detector speed check: GPU $gpuMs ms, CPU $cpuMs ms per frame")
        return if (gpuMs > cpuMs) "CPU faster than the GPU here ($cpuMs vs $gpuMs ms per frame)" else null
    }

    private fun disableGpuDetector(error: Throwable) {
        Log.w(TAG, "GPU detector failed; continuing on CPU: ${error.message}", error)
        gpuDetector?.close()
        gpuDetector = null
        activeAcceleratorInfo = activeAcceleratorInfo.copy(
            type = AcceleratorType.XNNPACK_CPU,
            details = "GPU failed (${error.message}); LiteRT XNNPACK CPU",
        )
    }

    private fun locateModel(fileName: String): File? {
        val file = File(context.filesDir, fileName)
        if (file.exists() && file.length() > 0L) return file
        val external = File(context.getExternalFilesDir(null), fileName)
        if (external.exists() && external.length() > 0L) return external
        return null
    }

    private fun loadModelFile(file: File): ByteBuffer {
        FileInputStream(file).use { fis ->
            val channel = fis.channel
            return channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length()).apply {
                order(ByteOrder.nativeOrder())
            }
        }
    }

    override suspend fun detect(frame: VisionFrame): DetectionResult = withContext(Dispatchers.Default) {
        val interp = detectorInterpreter
        if (interp == null) {
            val err = detectorInitError ?: "LiteRT detector interpreter unavailable"
            return@withContext DetectionResult(
                objects = emptyList(),
                acquisitionTimeMs = System.currentTimeMillis() - frame.timestampMs,
                isError = true,
                errorMessage = err,
            )
        }

        val t0 = SystemClock.elapsedRealtime()
        val acqTime = max(0L, System.currentTimeMillis() - frame.timestampMs)
        if (isYolox) return@withContext detectYolox(frame, interp, t0, acqTime)

        // Preprocessing: resize; each path builds its own input from the pixels (the CPU model's buffer only when a
        // path needs it: building it costs a per-value loop over 1.2 M values).
        val resized = Bitmap.createScaledBitmap(frame.bitmap, modelWidth, modelHeight, true)
        val pixels = IntArray(modelWidth * modelHeight)
        resized.getPixels(pixels, 0, modelWidth, 0, 0, modelWidth, modelHeight)
        val t1 = SystemClock.elapsedRealtime()
        val prepTime = t1 - t0

        val output = try {
            npuRunner?.let { runner ->
                runCatching { runCatalogNpuDetector(runner, pixels) }
                    .onFailure { disableNpuDetector(it) }
                    .getOrNull()
            } ?: npuDetector?.let { npu ->
                runCatching { runNpuDetector(npu, interp, cpuInput(interp, pixels)) }
                    .onFailure { disableNpuDetector(it) }
                    .getOrNull()
            } ?: gpuDetector?.let { gpu ->
                runCatching { runGpuDetector(gpu, pixels) }
                    .onFailure { disableGpuDetector(it) }
                    .getOrNull()
            } ?: runDetector(interp, cpuInput(interp, pixels))
        } catch (error: Exception) {
            val message = "YOLO detector output is unsupported: ${error.message ?: error.javaClass.simpleName}"
            Log.e(TAG, message, error)
            return@withContext DetectionResult(
                objects = emptyList(),
                acquisitionTimeMs = acqTime,
                preprocessTimeMs = prepTime,
                isError = true,
                errorMessage = message,
            )
        }
        val t2 = SystemClock.elapsedRealtime()
        val infTime = t2 - t1

        // Postprocessing: Decode bounding boxes, filter by confidence (>0.35), run NMS
        val rawCandidates = mutableListOf<DetectedObject>()
        val numBoxes = output.boxCount
        val numChannels = output.channelCount
        // Pixel or normalised coordinates: decided once for the whole output (DetectorBoxes).
        val boxesInPixels = output.boxesInPixels ?: DetectorBoxes.inPixels(output.values, numBoxes)

        for (i in 0 until numBoxes) {
            val directClassIndices = output.classIndices
            val directScores = output.confidenceScores
            val classIdx: Int
            val maxScore: Float
            if (directClassIndices != null && directScores != null) {
                classIdx = directClassIndices[i].roundToInt()
                maxScore = directScores[i]
            } else {
                var bestScore = 0f
                var bestClass = -1
                for (c in 4 until numChannels) {
                    val score = output.values[c * numBoxes + i]
                    if (score > bestScore) {
                        bestScore = score
                        bestClass = c - 4
                    }
                }
                classIdx = bestClass
                maxScore = bestScore
            }
            if (maxScore >= CONFIDENCE_THRESHOLD) {
                val labelName = if (classIdx in COCO_CLASSES.indices) {
                    COCO_CLASSES[classIdx]
                } else {
                    "object"
                }

                val first = output.values[i]
                val second = output.values[numBoxes + i]
                val third = output.values[2 * numBoxes + i]
                val fourth = output.values[3 * numBoxes + i]
                val (left, top, right, bottom) = if (output.boxesUseYoloWorldDistances) {
                    decodeYoloWorldBox(i, first, second, third, fourth)
                } else {
                    val rawLeft = if (output.boxesAreCorners) first else first - third / 2f
                    val rawTop = if (output.boxesAreCorners) second else second - fourth / 2f
                    val rawRight = if (output.boxesAreCorners) third else first + third / 2f
                    val rawBottom = if (output.boxesAreCorners) fourth else second + fourth / 2f
                    listOf(
                        DetectorBoxes.normalize(rawLeft, modelWidth, boxesInPixels),
                        DetectorBoxes.normalize(rawTop, modelHeight, boxesInPixels),
                        DetectorBoxes.normalize(rawRight, modelWidth, boxesInPixels),
                        DetectorBoxes.normalize(rawBottom, modelHeight, boxesInPixels),
                    )
                }
                val cx = (left + right) / 2f

                val box = NormalizedBox(left, top, right, bottom)
                val pos = when {
                    cx < 0.33f -> "left"
                    cx > 0.66f -> "right"
                    else -> "center"
                }

                rawCandidates.add(
                    DetectedObject(
                        label = labelName,
                        confidence = maxScore,
                        boundingBox = box,
                        position = pos,
                    )
                )
            }
        }

        // Non-Maximum Suppression (NMS)
        val nmsResults = nonMaxSuppression(rawCandidates, IOU_THRESHOLD)

        val t3 = SystemClock.elapsedRealtime()
        val postTime = t3 - t2

        DetectionResult(
            objects = nmsResults,
            acquisitionTimeMs = acqTime,
            preprocessTimeMs = prepTime,
            inferenceTimeMs = infTime,
            postprocessTimeMs = postTime,
        )
    }

    /**
     * YOLOX: letterbox (as trained), run on the NPU / GPU / CPU (each falls back to the next), argmax class, score
     * threshold, per-class NMS ([YoloxDecoder]); boxes normalised to the frame.
     */
    private fun detectYolox(frame: VisionFrame, interp: Interpreter, t0: Long, acqTime: Long): DetectionResult {
        val size = WalkingAidYoloxModels.INPUT_SIZE
        val box = YoloxDecoder.letterbox(frame.bitmap.width, frame.bitmap.height, size)
        val scaled = Bitmap.createScaledBitmap(frame.bitmap, box.contentWidth, box.contentHeight, true)
        val pad = WalkingAidYoloxModels.PAD_VALUE
        val pixels = IntArray(size * size) { (0xFF shl 24) or (pad shl 16) or (pad shl 8) or pad }
        // Row stride = input width: the scaled frame lands in the top-left corner, the rest stays grey.
        scaled.getPixels(pixels, 0, size, 0, 0, box.contentWidth, box.contentHeight)
        if (scaled !== frame.bitmap) scaled.recycle()
        val t1 = SystemClock.elapsedRealtime()
        val outputs = try {
            npuRunner?.let { runner ->
                runCatching { runner.run(catalogInput(pixels)) }.onFailure { disableNpuDetector(it) }.getOrNull()
            } ?: gpuDetector?.let { gpu ->
                runCatching { gpu.run(catalogInput(pixels)) }.onFailure { disableGpuDetector(it) }.getOrNull()
            } ?: runRaw(interp, cpuInput(interp, pixels))
        } catch (error: Exception) {
            val message = "YOLOX detector failed: ${error.message ?: error.javaClass.simpleName}"
            Log.e(TAG, message, error)
            return DetectionResult(objects = emptyList(), acquisitionTimeMs = acqTime, preprocessTimeMs = t1 - t0,
                isError = true, errorMessage = message)
        }
        val t2 = SystemClock.elapsedRealtime()
        val objects = WalkingAidYolox.objects(outputs, box, yoloxLabels)
        return DetectionResult(
            objects = objects,
            acquisitionTimeMs = acqTime,
            preprocessTimeMs = t1 - t0,
            inferenceTimeMs = t2 - t1,
            postprocessTimeMs = SystemClock.elapsedRealtime() - t2,
        )
    }

    /** The CPU model's outputs as floats, in output order (dequantized when quantized). */
    private fun runRaw(interpreter: Interpreter, input: ByteBuffer): List<FloatArray> {
        val outputTensors = (0 until interpreter.outputTensorCount).map(interpreter::getOutputTensor)
        val outputBuffers = outputTensors.mapIndexed { index, tensor ->
            index to ByteBuffer.allocateDirect(tensor.numBytes()).order(ByteOrder.nativeOrder())
        }.toMap()
        interpreter.runForMultipleInputsOutputs(arrayOf(input), outputBuffers)
        return outputTensors.mapIndexed { index, tensor -> readTensorValues(outputBuffers.getValue(index), tensor) }
    }

    private data class DetectorOutput(
        val channelCount: Int,
        val boxCount: Int,
        val values: FloatArray,
        val boxesAreCorners: Boolean = false,
        val classIndices: FloatArray? = null,
        val confidenceScores: FloatArray? = null,
        val boxesUseYoloWorldDistances: Boolean = false,
        /** Null: decide from the values (DetectorBoxes.inPixels). */
        val boxesInPixels: Boolean? = null,
    )

    private fun decodeYoloWorldBox(
        candidateIndex: Int,
        leftDistance: Float,
        topDistance: Float,
        rightDistance: Float,
        bottomDistance: Float,
    ): List<Float> {
        val (levelOffset, gridSize, stride) = when {
            candidateIndex < 80 * 80 -> Triple(0, 80, 8f)
            candidateIndex < 80 * 80 + 40 * 40 -> Triple(80 * 80, 40, 16f)
            else -> Triple(80 * 80 + 40 * 40, 20, 32f)
        }
        val levelIndex = candidateIndex - levelOffset
        val anchorX = (levelIndex % gridSize + 0.5f) * stride
        val anchorY = (levelIndex / gridSize + 0.5f) * stride
        return listOf(
            ((anchorX - leftDistance * stride) / modelWidth).coerceIn(0f, 1f),
            ((anchorY - topDistance * stride) / modelHeight).coerceIn(0f, 1f),
            ((anchorX + rightDistance * stride) / modelWidth).coerceIn(0f, 1f),
            ((anchorY + bottomDistance * stride) / modelHeight).coerceIn(0f, 1f),
        )
    }

    private fun pixelChannel(pixel: Int, channel: Int): Float = when (channel) {
        0 -> ((pixel shr 16) and 0xFF) / 255f
        1 -> ((pixel shr 8) and 0xFF) / 255f
        else -> (pixel and 0xFF) / 255f
    }

    private fun putDetectorInputValue(buffer: ByteBuffer, value: Float) {
        when (detectorInputType) {
            DataType.FLOAT32 -> buffer.putFloat(value)
            DataType.UINT8 -> buffer.put(
                (value / detectorInputScale + detectorInputZeroPoint)
                    .roundToInt()
                    .coerceIn(0, 255)
                    .toByte(),
            )
            DataType.INT8 -> buffer.put(
                (value / detectorInputScale + detectorInputZeroPoint)
                    .roundToInt()
                    .coerceIn(-128, 127)
                    .toByte(),
            )
            else -> throw IllegalStateException("Unsupported YOLO input type: $detectorInputType")
        }
    }

    private fun runDetector(interpreter: Interpreter, input: ByteBuffer): DetectorOutput {
        val outputTensors = (0 until interpreter.outputTensorCount).map(interpreter::getOutputTensor)
        val outputBuffers = outputTensors.mapIndexed { index, tensor ->
            index to ByteBuffer.allocateDirect(tensor.numBytes()).order(ByteOrder.nativeOrder())
        }.toMap()
        interpreter.runForMultipleInputsOutputs(arrayOf(input), outputBuffers)
        return decodeDetectorOutputs(outputTensors, outputTensors.indices.map(outputBuffers::getValue))
    }

    /** Same model on the NPU; the CPU interpreter supplies output shapes and quantization. */
    private fun runNpuDetector(npu: LiteRtNpuModel, interpreter: Interpreter, input: ByteBuffer): DetectorOutput {
        val outputTensors = (0 until interpreter.outputTensorCount).map(interpreter::getOutputTensor)
        val outputBuffers = npu.run(
            input,
            inputIsFloat = detectorInputType == DataType.FLOAT32,
            outputIsFloat = outputTensors.map { it.dataType() == DataType.FLOAT32 },
        )
        outputTensors.zip(outputBuffers).forEach { (tensor, buffer) ->
            require(buffer.capacity() == tensor.numBytes()) {
                "NPU output ${tensor.name()} has ${buffer.capacity()} bytes, expected ${tensor.numBytes()}"
            }
        }
        return decodeDetectorOutputs(outputTensors, outputBuffers)
    }

    /** An NPU that fails mid-session hands over to the GPU (checked against the CPU first), else to the CPU. */
    private fun disableNpuDetector(error: Throwable) {
        Log.w(TAG, "NPU detector failed; trying the GPU: ${error.message}", error)
        npuDetector?.close()
        npuDetector = null
        npuRunner?.close()
        npuRunner = null
        val gpu = detectorModelFile
            ?.let { file -> runCatching { tryGpuDetector(file) }.getOrNull() }
        activeAcceleratorInfo = if (gpu != null) {
            activeAcceleratorInfo.copy(type = gpu.first, details = "NPU failed (${error.message}); ${gpu.second}")
        } else {
            activeAcceleratorInfo.copy(
                type = AcceleratorType.XNNPACK_CPU,
                details = "NPU failed (${error.message}); LiteRT XNNPACK CPU",
            )
        }
    }

    private fun decodeDetectorOutputs(outputTensors: List<Tensor>, outputBuffers: List<ByteBuffer>): DetectorOutput {
        val decodedOutputs = outputTensors.indices.map { index ->
            outputTensors[index] to readDetectorOutput(outputTensors[index], outputBuffers[index])
        }
        val primaryEntry = decodedOutputs.firstOrNull { (tensor, output) ->
            tensor.name().contains("box", ignoreCase = true) && output.channelCount == 4
        } ?: decodedOutputs.first()
        val primary = primaryEntry.second
        if (primary.channelCount >= 5) return primary

        require(primary.channelCount == 4) {
            "Unsupported YOLO boxes shape: ${primaryEntry.first.shape().contentToString()}"
        }

        // Qualcomm AI Hub YOLO exports expose decoded boxes, one class index, and one score
        // per candidate instead of the usual [1, 84, 8400] tensor.
        val classIds = decodedOutputs.firstOrNull { (tensor, output) ->
            tensor !== primaryEntry.first &&
                tensor.name().contains("class", ignoreCase = true) &&
                output.boxCount == primary.boxCount
        }?.second
        val confidenceScores = decodedOutputs.firstOrNull { (tensor, output) ->
            tensor !== primaryEntry.first &&
                (tensor.name().contains("score", ignoreCase = true) ||
                    tensor.name().contains("confidence", ignoreCase = true)) &&
                output.boxCount == primary.boxCount
        }?.second
        if (classIds != null && confidenceScores != null) {
            return DetectorOutput(
                channelCount = 4,
                boxCount = primary.boxCount,
                values = primary.values,
                boxesAreCorners = true,
                classIndices = classIds.values,
                confidenceScores = confidenceScores.values,
            )
        }

        // Other split exports expose boxes plus a complete class-score tensor.
        val scores = decodedOutputs.asSequence()
            .filter { it.first !== primaryEntry.first }
            .map { it.second }
            .firstOrNull { it.boxCount == primary.boxCount && it.channelCount > 1 }
            ?: throw IllegalArgumentException(
                "YOLO boxes have no matching scores/classes; outputs=" +
                    outputTensors.joinToString { "${it.name()}=${it.shape().contentToString()}" },
            )

        val channels = primary.channelCount + scores.channelCount
        val values = FloatArray(channels * primary.boxCount)
        decodeAnchorDistancesIfNeeded(primary.values, primary.boxCount).copyInto(values)
        scores.values.copyInto(
            destination = values,
            destinationOffset = primary.channelCount * primary.boxCount,
        )
        // This YOLO-World split [1,N,4] + [1,N,C] export emits left/top/right/bottom
        // distances from the 80x80, 40x40, and 20x20 grid anchors. Only the Qualcomm
        // boxes/classes/scores export above emits decoded corners directly.
        val isYoloWorldDistanceOutput = primary.boxCount == YOLO_WORLD_CANDIDATE_COUNT &&
            scores.channelCount == COCO_CLASSES.size
        return DetectorOutput(
            channelCount = channels,
            boxCount = primary.boxCount,
            values = values,
            boxesAreCorners = false,
            boxesUseYoloWorldDistances = isYoloWorldDistanceOutput,
        )
    }

    /**
     * Some YOLO-World exports (the catalog's `yolo_world_x_coco_zeroshot_rep_integer_quant`)
     * output undecoded left/top/right/bottom distances in stride units (at most reg_max 16)
     * instead of boxes; read as corners they collapse into the top-left corner. Converts them
     * to pixel corners on the stride 8/16/32 anchor grid. Pixel boxes always exceed 16 somewhere
     * on the grid and normalised boxes stay below 1.5, so other formats pass through unchanged.
     */
    private fun decodeAnchorDistancesIfNeeded(boxes: FloatArray, boxCount: Int): FloatArray {
        val strides = intArrayOf(8, 16, 32)
        if (strides.sumOf { (modelWidth / it) * (modelHeight / it) } != boxCount) return boxes
        val maxValue = boxes.maxOrNull() ?: return boxes
        if (maxValue <= 1.5f || maxValue > 16.5f || boxes.any { it < 0f }) return boxes
        val decoded = FloatArray(boxes.size)
        var anchor = 0
        for (stride in strides) {
            for (row in 0 until modelHeight / stride) {
                for (column in 0 until modelWidth / stride) {
                    val centerX = column + 0.5f
                    val centerY = row + 0.5f
                    decoded[anchor] = (centerX - boxes[anchor]) * stride
                    decoded[boxCount + anchor] = (centerY - boxes[boxCount + anchor]) * stride
                    decoded[2 * boxCount + anchor] = (centerX + boxes[2 * boxCount + anchor]) * stride
                    decoded[3 * boxCount + anchor] = (centerY + boxes[3 * boxCount + anchor]) * stride
                    anchor++
                }
            }
        }
        return decoded
    }

    private fun readDetectorOutput(tensor: Tensor, rawOutput: ByteBuffer): DetectorOutput {
        val shape = tensor.shape()
        if (shape.size == 2 && shape[0] == 1 && shape[1] > 0) {
            rawOutput.rewind()
            return DetectorOutput(
                channelCount = 1,
                boxCount = shape[1],
                values = readTensorValues(rawOutput, tensor),
            )
        }
        require(shape.size == 3 && shape[0] == 1) {
            "Unsupported YOLO output shape: ${shape.contentToString()}"
        }
        val channelsFirst = shape[1] <= shape[2]
        val channels = if (channelsFirst) shape[1] else shape[2]
        val boxes = if (channelsFirst) shape[2] else shape[1]
        require(channels >= 4 && boxes > 0) {
            "Unsupported YOLO output shape: ${shape.contentToString()}"
        }
        rawOutput.rewind()
        val flatValues = readTensorValues(rawOutput, tensor)
        val values = FloatArray(channels * boxes)
        for (channel in 0 until channels) {
            for (box in 0 until boxes) {
                val sourceIndex = if (channelsFirst) channel * boxes + box else box * channels + channel
                values[channel * boxes + box] = flatValues[sourceIndex]
            }
        }
        return DetectorOutput(channels, boxes, values)
    }

    private fun readTensorValues(buffer: ByteBuffer, tensor: Tensor): FloatArray {
        buffer.rewind()
        val values = FloatArray(tensor.numBytes() / tensor.dataType().byteSize())
        // Class-index tensors can be unquantized UINT8 (scale=0). They contain
        // literal IDs; multiplying them by zero silently labels every box "person".
        val scale = tensor.quantizationParams().scale.takeIf { it > 0f } ?: 1f
        val zeroPoint = tensor.quantizationParams().zeroPoint
        // Scale 0 means "not quantized" (e.g. the uint8 class_idx output): keep the raw value.
        val quantized = scale != 0f
        for (index in values.indices) {
            values[index] = when (tensor.dataType()) {
                DataType.FLOAT32 -> buffer.float
                DataType.UINT8 -> (buffer.get().toInt() and 0xFF).let { if (quantized) (it - zeroPoint) * scale else it.toFloat() }
                DataType.INT8 -> buffer.get().toInt().let { if (quantized) (it - zeroPoint) * scale else it.toFloat() }
                DataType.INT32 -> buffer.int.toFloat()
                DataType.INT64 -> buffer.long.toFloat()
                else -> throw IllegalStateException("Unsupported YOLO output type: ${tensor.dataType()}")
            }
        }
        return values
    }

    private fun nonMaxSuppression(boxes: List<DetectedObject>, iouThreshold: Float): List<DetectedObject> {
        if (boxes.isEmpty()) return emptyList()
        val sorted = boxes.sortedByDescending { it.confidence }.toMutableList()
        val selected = mutableListOf<DetectedObject>()

        while (sorted.isNotEmpty()) {
            val best = sorted.removeAt(0)
            selected.add(best)
            sorted.removeAll { other ->
                best.label == other.label && computeIoU(best.boundingBox, other.boundingBox) >= iouThreshold
            }
        }
        return selected
    }

    private fun computeIoU(a: NormalizedBox, b: NormalizedBox): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        if (interRight <= interLeft || interBottom <= interTop) return 0f

        val interArea = (interRight - interLeft) * (interBottom - interTop)
        val areaA = (a.right - a.left) * (a.bottom - a.top)
        val areaB = (b.right - b.left) * (b.bottom - b.top)
        return interArea / (areaA + areaB - interArea)
    }

    /**
     * Depth Anything V2 + the ground check ([WalkingAidDepthEstimator]); null without a depth model. The old
     * no-model fallback (a row-mean luminance jump) is gone: it fired on painted lines, shadows and tile seams.
     */
    override suspend fun estimateDepth(frame: VisionFrame, objects: List<DetectedObject>): DepthResult? =
        withContext(Dispatchers.Default) { depthEstimator?.estimate(frame, objects) }

    override fun acceleratorInfo(): AcceleratorInfo = activeAcceleratorInfo

    override fun depthAccelerator(): DepthAccelerator? = depthEstimator?.accelerator

    override fun close() {
        npuDetector?.close()
        npuDetector = null
        npuRunner?.close()
        npuRunner = null
        gpuDetector?.close()
        gpuDetector = null
        detectorInterpreter?.close()
        detectorInterpreter = null
        depthEstimator?.close()
    }

    companion object {
        private const val TAG = "LiteRtVisionBackend"
        /**
         * Automatic: an NPU build made for this phone, the fastest and coolest; else the GPU, which has to beat the CPU in
         * [cpuBeatsGpu] and hands over to it when it cannot run. (It once followed a chat model's setting: always the CPU.)
         */
        internal fun automaticBackend(npuInstalled: Boolean): LocalComputeBackend =
            if (npuInstalled) LocalComputeBackend.NPU_EXPERIMENTAL else LocalComputeBackend.GPU

        private const val CONFIDENCE_THRESHOLD = 0.35f
        private const val IOU_THRESHOLD = 0.45f
        // FP16: same detections as FP16_WITH_FP32_ACCUM and FP32 on 20 COCO images (S25, S24U; WalkingAidGpuBackendTest
        // wg_gpu_precisions, 2026-11-27) and the fastest of the three.
        private val GPU_PRECISION = CompiledModel.GpuOptions.Precision.FP16
        private const val YOLO_WORLD_CANDIDATE_COUNT = 8_400

        private val COCO_CLASSES = arrayOf(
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
            "toothbrush"
        )
    }
}
