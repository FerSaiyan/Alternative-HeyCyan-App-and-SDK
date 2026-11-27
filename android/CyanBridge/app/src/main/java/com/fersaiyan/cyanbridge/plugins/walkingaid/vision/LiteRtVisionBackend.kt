package com.fersaiyan.cyanbridge.plugins.walkingaid.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Tensor
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuModel
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuModelFactory
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifactDownloader
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.localmodels.engine.NpuFloatRunner
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class LiteRtVisionBackend(
    private val context: Context,
    private val computeBackend: LocalComputeBackend? = null,
    private val loadDepth: Boolean = true,
) : VisionBackend {

    private var detectorInterpreter: Interpreter? = null
    // Qualcomm NPU detector (AOT model for this SoC). detectorInterpreter stays loaded on CPU for
    // tensor metadata and as the fallback.
    @Volatile
    private var npuDetector: LiteRtNpuModel? = null
    // Per-SoC YOLO11n build from cyanbridge-npu-models (its own tensor layout, decoded by decodeCatalogNpuOutputs).
    @Volatile
    private var npuRunner: NpuFloatRunner? = null
    private var depthInterpreter: Interpreter? = null

    // Detector on the GPU (LiteRT 2.x CompiledModel). detectorInterpreter stays loaded on CPU for tensor metadata
    // and as the fallback, as with the NPU detector.
    @Volatile
    private var gpuDetector: GpuDetector? = null
    // The detector file in use, so an NPU that fails mid-session can hand over to the GPU.
    private var detectorModelFile: File? = null

    private var activeAcceleratorInfo: AcceleratorInfo = AcceleratorInfo(
        type = AcceleratorType.XNNPACK_CPU,
        delegatedOperators = 0,
        totalOperators = 0,
        details = "Initializing...",
    )

    var detectorInitError: String? = null
        private set
    var depthInitError: String? = null
        private set

    val isDetectorModelLoaded: Boolean
        get() = detectorInterpreter != null

    val isDepthModelLoaded: Boolean
        get() = depthInterpreter != null

    private var modelWidth = 640
    private var modelHeight = 640
    private var depthWidth = 518
    private var depthHeight = 518
    private var detectorInputNchw = false
    private var detectorInputType = DataType.FLOAT32
    private var detectorInputScale = 1f
    private var detectorInputZeroPoint = 0
    private var depthInputNchw = false

    init {
        initDetector()
        if (loadDepth) initDepthModel()
    }

    private fun initDetector() {
        try {
            val isYoloWorld = com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidPreferences.getYoloModelType(context) == com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidPreferences.MODEL_TYPE_YOLO_WORLD
            val modelFile = if (isYoloWorld) {
                locateModel("yolo_world.tflite")
                    ?: locateModel("yolo_world_v2_s.tflite")
                    ?: locateModel("yoloworld.tflite")
            } else {
                locateModel("yolo11n_float16.tflite") ?: locateModel("yolov11n.tflite")
            }
            if (modelFile == null) {
                detectorInitError = "YOLO TFLite model file missing or empty"
                Log.w(TAG, "YOLO TFLite model not found in app files or assets yet; vision detection will await model installation.")
                return
            }

            detectorModelFile = modelFile
            val modelBuffer = loadModelFile(modelFile)
            val options = Interpreter.Options()

            // An installed NPU build for this phone (downloaded with the detector) is the fastest and coolest path.
            val targetBackend = computeBackend
                ?: LocalComputeBackend.NPU_EXPERIMENTAL.takeIf {
                    catalogNpuFile(modelFile) != null || npuDetectorFile(modelFile) != null
                }
                ?: runCatching {
                    LocalModelSettingsRepository.getForModel(context, "default").computeBackend
                }.getOrDefault(LocalComputeBackend.CPU)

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
                LocalComputeBackend.CPU -> {
                    Log.i(TAG, "CPU compute backend explicitly selected for vision detection.")
                }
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
            if (gpuDetector != null && !verifyGpuDetector()) {
                accelType = AcceleratorType.XNNPACK_CPU
                details = "LiteRT XNNPACK CPU engine initialized (4 threads)"
                delegatedOps = 0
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

    /** The installed per-SoC YOLO11n build for this phone (WalkingAidModelInstaller fetches it with YOLO11n). */
    private fun catalogNpuFile(modelFile: File): Pair<NpuArtifacts.Artifact, File>? {
        if (!LiteRtNpuModelFactory.AVAILABLE || !modelFile.name.startsWith("yolo11n")) return null
        val artifact = NpuArtifacts.forDevice(context, NpuArtifacts.Model.YOLO11N) ?: return null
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
    private fun runCatalogNpuDetector(runner: NpuFloatRunner, pixels: IntArray): DetectorOutput {
        val input = FloatArray(pixels.size * 3)
        for ((i, pixel) in pixels.withIndex()) {
            input[i * 3] = ((pixel shr 16) and 0xFF) / 255f
            input[i * 3 + 1] = ((pixel shr 8) and 0xFF) / 255f
            input[i * 3 + 2] = (pixel and 0xFF) / 255f
        }
        return decodeCatalogNpuOutputs(runner.run(input))
    }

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
        )
    }

    /** `<detector stem>_<Vendor>_<SoC>.tflite` for this phone, when installed. */
    private fun npuDetectorFile(modelFile: File): File? {
        if (!LiteRtNpuModelFactory.AVAILABLE) return null
        val tag = runCatching { LiteRtNpuSupport.status(context).modelTag }.getOrNull() ?: return null
        return locateModel("${modelFile.nameWithoutExtension}_$tag.tflite")
    }

    /** LiteRT 2.x has no GpuDelegate for the Interpreter; the GPU runs the detector through CompiledModel. */
    private fun tryGpuDetector(modelFile: File): Triple<AcceleratorType, String, Int>? {
        // The float-I/O companion: LiteRT's mobile GPU returns zeros for this detector's UINT8 I/O. Without it the
        // original file is tried and the start-up CPU comparison sends Walking Aid back to the CPU.
        val gpuFile = com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidModelInstaller.gpuCompanionFile(context, modelFile)
            ?: modelFile.also { Log.i(TAG, "No float-I/O GPU build installed for ${it.name}; trying the original") }
        val opened = runCatching { GpuDetector.open(gpuFile.absolutePath) }
        opened.exceptionOrNull()?.let { gpuEx ->
            Log.w(TAG, "LiteRT GPU accelerator failed, falling back to CPU: ${gpuEx.message}")
            return null
        }
        val gpu = opened.getOrNull() ?: run {
            Log.i(TAG, "LiteRT reports no GPU accelerator on this device; using CPU")
            return null
        }
        gpuDetector = gpu
        val details = "LiteRT GPU accelerator (CompiledModel) initialized successfully (${gpuFile.name})"
        Log.i(TAG, details)
        return Triple(AcceleratorType.GPU_DELEGATE, details, 0)
    }

    /**
     * The GPU must reproduce the CPU's outputs on a patterned frame before frames depend on it: on phones the GPU path
     * once ran "successfully" and returned nothing usable (no detections at all, 2026-11-25). Closes the GPU detector
     * and returns false when it does not.
     */
    private fun verifyGpuDetector(): Boolean {
        val gpu = gpuDetector ?: return false
        val interpreter = detectorInterpreter ?: return false
        return runCatching {
            val probe = patternedInput(interpreter.getInputTensor(0))
            val cpu = runDetector(interpreter, probe)
            probe.rewind()
            val gpuOut = runGpuDetector(gpu, interpreter, probe)
            gpuAgreementFailure(cpu, gpuOut)?.let { throw IllegalStateException("GPU output disagrees with CPU: $it") }
        }.onFailure { error ->
            Log.w(TAG, "LiteRT GPU detector failed its first inference, falling back to CPU: ${error.message}", error)
            gpu.close()
            gpuDetector = null
        }.isSuccess
    }

    /** Same model on the GPU; the CPU interpreter supplies tensor types, shapes and quantization. */
    private fun runGpuDetector(gpu: GpuDetector, interpreter: Interpreter, input: ByteBuffer): DetectorOutput {
        val outputTensors = (0 until interpreter.outputTensorCount).map(interpreter::getOutputTensor)
        val outputBuffers = gpu.run(input, interpreter.getInputTensor(0), outputTensors)
        require(outputBuffers.size == outputTensors.size) {
            "GPU model has ${outputBuffers.size} outputs, expected ${outputTensors.size}"
        }
        outputTensors.zip(outputBuffers).forEach { (tensor, buffer) ->
            require(buffer.capacity() == tensor.numBytes()) {
                "GPU output ${tensor.name()} has ${buffer.capacity()} bytes, expected ${tensor.numBytes()}"
            }
        }
        return decodeDetectorOutputs(outputTensors, outputBuffers)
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

    private fun initDepthModel() {
        try {
            val depthFile = locateModel("depth_anything_3_small.tflite")
                ?: locateModel("depth_anything_v2_small.tflite")
                ?: run {
                    depthInitError = "Depth Anything TFLite model file missing or empty"
                    return
                }
            val buffer = loadModelFile(depthFile)
            val options = Interpreter.Options().apply {
                setUseXNNPACK(true)
                setNumThreads(3)
            }
            depthInterpreter = Interpreter(buffer, options)
            depthInterpreter?.getInputTensor(0)?.shape()?.let { shape ->
                if (shape.size == 4) {
                    depthInputNchw = shape[1] == 3
                    if (!depthInputNchw && shape[1] > 10 && shape[2] > 10) {
                        depthHeight = shape[1]
                        depthWidth = shape[2]
                    } else if (depthInputNchw && shape[2] > 10 && shape[3] > 10) {
                        depthHeight = shape[2]
                        depthWidth = shape[3]
                    }
                }
            }
            Log.i(TAG, "Relative depth model (${depthWidth}x${depthHeight}) initialized via LiteRT")
        } catch (e: Exception) {
            depthInitError = "Failed initializing Depth Anything model: ${e.message}"
            Log.e(TAG, "Failed initializing Depth model: ${e.message}", e)
        }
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

        // Preprocessing: Resize & normalize to float [0..1]
        val resized = Bitmap.createScaledBitmap(frame.bitmap, modelWidth, modelHeight, true)
        val inputBuffer = ByteBuffer.allocateDirect(interp.getInputTensor(0).numBytes()).apply {
            order(ByteOrder.nativeOrder())
        }
        val pixels = IntArray(modelWidth * modelHeight)
        resized.getPixels(pixels, 0, modelWidth, 0, 0, modelWidth, modelHeight)
        if (detectorInputNchw) {
            for (channel in 0..2) {
                for (pixel in pixels) {
                    putDetectorInputValue(inputBuffer, pixelChannel(pixel, channel))
                }
            }
        } else {
            for (pixel in pixels) {
                putDetectorInputValue(inputBuffer, pixelChannel(pixel, 0))
                putDetectorInputValue(inputBuffer, pixelChannel(pixel, 1))
                putDetectorInputValue(inputBuffer, pixelChannel(pixel, 2))
            }
        }
        val t1 = SystemClock.elapsedRealtime()
        val prepTime = t1 - t0

        inputBuffer.rewind()
        val output = try {
            npuRunner?.let { runner ->
                runCatching { runCatalogNpuDetector(runner, pixels) }
                    .onFailure { disableNpuDetector(it) }
                    .getOrNull()
            } ?: npuDetector?.let { npu ->
                runCatching { runNpuDetector(npu, interp, inputBuffer) }
                    .onFailure { disableNpuDetector(it) }
                    .getOrNull()
            } ?: gpuDetector?.let { gpu ->
                runCatching { runGpuDetector(gpu, interp, inputBuffer) }
                    .onFailure { disableGpuDetector(it) }
                    .getOrNull()
            } ?: runDetector(interp, inputBuffer.apply { rewind() })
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
                        normalizeCoordinate(rawLeft, modelWidth),
                        normalizeCoordinate(rawTop, modelHeight),
                        normalizeCoordinate(rawRight, modelWidth),
                        normalizeCoordinate(rawBottom, modelHeight),
                    )
                }
                val cx = (left + right) / 2f

                val box = RectF(left, top, right, bottom)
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

    private data class DetectorOutput(
        val channelCount: Int,
        val boxCount: Int,
        val values: FloatArray,
        val boxesAreCorners: Boolean = false,
        val classIndices: FloatArray? = null,
        val confidenceScores: FloatArray? = null,
        val boxesUseYoloWorldDistances: Boolean = false,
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

    private fun normalizeCoordinate(value: Float, dimension: Int): Float {
        val normalized = if (abs(value) > 1.5f) value / dimension.toFloat() else value
        return normalized.coerceIn(0f, 1f)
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

    /** A deterministic non-blank frame in the detector's input format (uint8/int8 codes or float in [0, 1]). */
    private fun patternedInput(tensor: Tensor): ByteBuffer {
        val shape = tensor.shape()
        val elements = shape.fold(1) { acc, d -> acc * d }
        val width = shape.getOrElse(2) { 1 }.coerceAtLeast(1)
        fun code(i: Int): Int {
            val pixel = i / 3
            val x = pixel % width
            val y = pixel / width
            return (x * 7 + y * 13 + (i % 3) * 61 + ((x / 32 + y / 32) % 2) * 96) and 0xFF
        }
        val buffer = ByteBuffer.allocateDirect(tensor.numBytes()).order(ByteOrder.nativeOrder())
        when (tensor.dataType()) {
            DataType.FLOAT32 -> for (i in 0 until elements) buffer.putFloat(code(i) / 255f)
            DataType.INT8 -> for (i in 0 until elements) buffer.put((code(i) - 128).toByte())
            else -> for (i in 0 until elements) buffer.put(code(i).toByte())
        }
        buffer.rewind()
        return buffer
    }

    /** Null when the GPU's decoded outputs track the CPU's (Pearson r >= 0.98), else why not. */
    private fun gpuAgreementFailure(cpu: DetectorOutput, gpu: DetectorOutput): String? {
        if (cpu.values.size != gpu.values.size) return "size ${gpu.values.size} != ${cpu.values.size}"
        val n = cpu.values.size
        if (n == 0) return "no outputs"
        val meanC = cpu.values.average()
        val meanG = gpu.values.average()
        var cov = 0.0; var varC = 0.0; var varG = 0.0
        for (i in 0 until n) {
            val dc = cpu.values[i] - meanC
            val dg = gpu.values[i] - meanG
            cov += dc * dg; varC += dc * dc; varG += dg * dg
        }
        if (varC == 0.0) return null // nothing to compare against on this frame
        if (varG == 0.0) return "GPU outputs are constant (${gpu.values[0]})"
        val r = cov / kotlin.math.sqrt(varC * varG)
        return if (r >= 0.98) null else "correlation %.3f".format(r)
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
            ?.takeIf { verifyGpuDetector() }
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

    private fun readDepthMap(buffer: ByteBuffer, tensor: Tensor): Array<FloatArray> {
        val shape = tensor.shape()
        val height: Int
        val width: Int
        when {
            shape.contentEquals(intArrayOf(1, depthHeight, depthWidth)) -> {
                height = shape[1]
                width = shape[2]
            }
            shape.contentEquals(intArrayOf(1, 1, depthHeight, depthWidth)) -> {
                height = shape[2]
                width = shape[3]
            }
            else -> throw IllegalStateException("Unsupported depth output shape: ${shape.contentToString()}")
        }
        val values = readTensorValues(buffer, tensor)
        require(values.size == height * width) {
            "Unsupported depth output size: ${values.size}"
        }
        return Array(height) { y -> FloatArray(width) { x -> values[y * width + x] } }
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

    private fun computeIoU(a: RectF, b: RectF): Float {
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

    override suspend fun estimateDepth(frame: VisionFrame): DepthResult? = withContext(Dispatchers.Default) {
        val interp = depthInterpreter
        val t0 = SystemClock.elapsedRealtime()

        if (interp == null) {
            // Heuristic fallback when Depth TFLite model is not loaded:
            // Analyze bottom-third pixel variance / horizontal gradients to detect sharp contrast lines (curbs/steps/drops)
            val groundBmp = Bitmap.createBitmap(
                frame.bitmap,
                0,
                (frame.bitmap.height * 0.65f).toInt().coerceIn(0, frame.bitmap.height - 1),
                frame.bitmap.width,
                (frame.bitmap.height * 0.35f).toInt().coerceAtLeast(1)
            )
            val scaledGround = Bitmap.createScaledBitmap(groundBmp, 128, 64, true)
            val pixels = IntArray(128 * 64)
            scaledGround.getPixels(pixels, 0, 128, 0, 0, 128, 64)

            var maxGrad = 0f
            var prevRowAvg = 0f
            for (y in 0 until 64) {
                var rowSum = 0f
                for (x in 0 until 128) {
                    val p = pixels[y * 128 + x]
                    val lum = (((p shr 16) and 0xFF) * 0.299f) + (((p shr 8) and 0xFF) * 0.587f) + ((p and 0xFF) * 0.114f)
                    rowSum += lum
                }
                val rowAvg = rowSum / 128f
                if (y > 0) {
                    val diff = kotlin.math.abs(rowAvg - prevRowAvg)
                    if (diff > maxGrad) maxGrad = diff
                }
                prevRowAvg = rowAvg
            }

            val discontinuity = maxGrad > 38f
            val t1 = SystemClock.elapsedRealtime()
            return@withContext DepthResult(
                relativeDepthSummary = if (discontinuity) "Potential ground discontinuity/step detected ahead" else "Ground floor trajectory uniform",
                groundDiscontinuityDetected = discontinuity,
                closestRegion = "center",
                inferenceTimeMs = t1 - t0,
            )
        }

        // 1. Preprocess bitmap for Depth Anything (depthWidth x depthHeight)
        val resized = Bitmap.createScaledBitmap(frame.bitmap, depthWidth, depthHeight, true)
        val inputBuffer = ByteBuffer.allocateDirect(interp.getInputTensor(0).numBytes()).apply {
            order(ByteOrder.nativeOrder())
        }
        val pixels = IntArray(depthWidth * depthHeight)
        resized.getPixels(pixels, 0, depthWidth, 0, 0, depthWidth, depthHeight)

        // Standard ImageNet normalization; the DA3 LiteRT export uses NCHW.
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        if (depthInputNchw) {
            for (channel in 0..2) {
                for (pixel in pixels) {
                    inputBuffer.putFloat((pixelChannel(pixel, channel) - mean[channel]) / std[channel])
                }
            }
        } else {
            for (pixel in pixels) {
                for (channel in 0..2) {
                    inputBuffer.putFloat((pixelChannel(pixel, channel) - mean[channel]) / std[channel])
                }
            }
        }

        val outputTensor = interp.getOutputTensor(0)
        val outputBuffer = ByteBuffer.allocateDirect(outputTensor.numBytes()).order(ByteOrder.nativeOrder())
        inputBuffer.rewind()
        interp.run(inputBuffer, outputBuffer)

        val t1 = SystemClock.elapsedRealtime()
        val depthMap = readDepthMap(outputBuffer, outputTensor)

        // 2. Postprocess Depth Map: calculate relative depth per region
        val colWidth = depthWidth / 3
        var minLeftDepth = Float.MAX_VALUE
        var minCenterDepth = Float.MAX_VALUE
        var minRightDepth = Float.MAX_VALUE

        val groundStartY = (depthHeight * 0.60f).toInt()
        var groundSum = 0f
        var groundCount = 0
        var groundMin = Float.MAX_VALUE
        var groundMax = -Float.MAX_VALUE

        for (y in groundStartY until depthHeight) {
            for (x in 0 until depthWidth) {
                val d = depthMap[y][x]
                if (d < groundMin) groundMin = d
                if (d > groundMax) groundMax = d
                groundSum += d
                groundCount++

                when {
                    x < colWidth -> if (d < minLeftDepth) minLeftDepth = d
                    x < 2 * colWidth -> if (d < minCenterDepth) minCenterDepth = d
                    else -> if (d < minRightDepth) minRightDepth = d
                }
            }
        }

        val closestRegion = when {
            minLeftDepth <= minCenterDepth && minLeftDepth <= minRightDepth -> "left"
            minRightDepth <= minCenterDepth && minRightDepth <= minLeftDepth -> "right"
            else -> "center"
        }

        // Ground discontinuity detection: sudden variance/drop in lower-center ground region relative depth
        val groundSpread = groundMax - groundMin
        val groundDiscontinuity = groundSpread > 0.35f || (groundCount > 0 && (groundMax - (groundSum / groundCount)) > 0.25f)

        DepthResult(
            relativeDepthSummary = "Relative depth map analyzed: closest surface in $closestRegion region (discontinuity: ${if (groundDiscontinuity) "YES" else "NONE"})",
            groundDiscontinuityDetected = groundDiscontinuity,
            closestRegion = closestRegion,
            inferenceTimeMs = t1 - t0,
        )
    }

    override fun acceleratorInfo(): AcceleratorInfo = activeAcceleratorInfo

    override fun close() {
        npuDetector?.close()
        npuDetector = null
        npuRunner?.close()
        npuRunner = null
        gpuDetector?.close()
        gpuDetector = null
        detectorInterpreter?.close()
        depthInterpreter?.close()
        detectorInterpreter = null
        depthInterpreter = null
    }

    companion object {
        private const val TAG = "LiteRtVisionBackend"
        private const val CONFIDENCE_THRESHOLD = 0.35f
        private const val IOU_THRESHOLD = 0.45f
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

/**
 * The detector on LiteRT's GPU accelerator (CompiledModel). Its model may be the float-I/O companion of the CPU model
 * (WalkingAidModelCatalog.gpuCompanions): [run] then dequantizes the CPU-format input and requantizes the float
 * outputs with the CPU tensors' scale / zero point, so the CPU decoder reads both paths the same way.
 */
private class GpuDetector private constructor(
    private val env: Environment,
    private val model: CompiledModel,
    private val inputType: DataType,
    private val outputTypes: List<DataType>,
) : AutoCloseable {
    private val inputs: List<TensorBuffer> = model.createInputBuffers()
    private val outputs: List<TensorBuffer> = model.createOutputBuffers()

    fun run(input: ByteBuffer, cpuInput: Tensor, cpuOutputs: List<Tensor>): List<ByteBuffer> {
        require(inputs.size == 1) { "Expected one input, model has ${inputs.size}" }
        require(cpuOutputs.size == outputs.size) { "Expected ${cpuOutputs.size} outputs, model has ${outputs.size}" }
        val source = input.duplicate().order(ByteOrder.nativeOrder()).apply { rewind() }
        val cpuIn = cpuInput.dataType()
        when {
            inputType == DataType.FLOAT32 && cpuIn == DataType.FLOAT32 ->
                inputs[0].writeFloat(FloatArray(source.remaining() / Float.SIZE_BYTES).also { source.asFloatBuffer().get(it) })
            inputType == DataType.FLOAT32 && (cpuIn == DataType.UINT8 || cpuIn == DataType.INT8) -> {
                val q = cpuInput.quantizationParams()
                val scale = q.scale.takeIf { it > 0f } ?: 1f
                val bytes = ByteArray(source.remaining()).also { source.get(it) }
                inputs[0].writeFloat(FloatArray(bytes.size) { i ->
                    val code = if (cpuIn == DataType.UINT8) bytes[i].toInt() and 0xFF else bytes[i].toInt()
                    (code - q.zeroPoint) * scale
                })
            }
            (inputType == DataType.UINT8 || inputType == DataType.INT8) && inputType == cpuIn ->
                inputs[0].writeInt8(ByteArray(source.remaining()).also { source.get(it) })
            else -> throw IllegalStateException("GPU input $inputType can't take CPU input $cpuIn")
        }
        model.run(inputs, outputs)
        return outputs.mapIndexed { index, output ->
            val cpu = cpuOutputs[index]
            val cpuType = cpu.dataType()
            val gpuType = outputTypes[index]
            when {
                gpuType == DataType.FLOAT32 && cpuType == DataType.FLOAT32 -> output.readFloat().let { values ->
                    ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
                        .also { it.asFloatBuffer().put(values) }
                }
                gpuType == DataType.FLOAT32 && (cpuType == DataType.UINT8 || cpuType == DataType.INT8) -> {
                    val q = cpu.quantizationParams()
                    val (lo, hi) = if (cpuType == DataType.UINT8) 0 to 255 else -128 to 127
                    val values = output.readFloat()
                    ByteBuffer.allocateDirect(values.size).order(ByteOrder.nativeOrder()).also { buffer ->
                        for (v in values) {
                            val code = if (q.scale > 0f) kotlin.math.round(v / q.scale).toInt() + q.zeroPoint else kotlin.math.round(v).toInt()
                            buffer.put(code.coerceIn(lo, hi).toByte())
                        }
                        buffer.rewind()
                    }
                }
                (gpuType == DataType.UINT8 || gpuType == DataType.INT8) && gpuType == cpuType ->
                    ByteBuffer.wrap(output.readInt8()).order(ByteOrder.nativeOrder())
                gpuType == DataType.INT32 && cpuType == DataType.INT32 -> output.readInt().let { values ->
                    ByteBuffer.allocateDirect(values.size * Int.SIZE_BYTES).order(ByteOrder.nativeOrder())
                        .also { it.asIntBuffer().put(values) }
                }
                gpuType == DataType.INT64 && cpuType == DataType.INT64 -> output.readLong().let { values ->
                    ByteBuffer.allocateDirect(values.size * Long.SIZE_BYTES).order(ByteOrder.nativeOrder())
                        .also { it.asLongBuffer().put(values) }
                }
                else -> throw IllegalStateException("GPU output $index is $gpuType, CPU expects $cpuType")
            }
        }
    }

    override fun close() {
        inputs.forEach { it.close() }
        outputs.forEach { it.close() }
        model.close()
        env.close()
    }

    companion object {
        /** Null when LiteRT finds no GPU accelerator on this device (the old CompatibilityList check). */
        fun open(modelPath: String): GpuDetector? {
            // The GPU model's own I/O types (a float-I/O companion differs from the CPU model).
            val (inType, outTypes) = Interpreter(File(modelPath)).use { itp ->
                itp.getInputTensor(0).dataType() to (0 until itp.outputTensorCount).map { itp.getOutputTensor(it).dataType() }
            }
            val env = Environment.create()
            try {
                if (Accelerator.GPU !in env.getAvailableAccelerators()) {
                    env.close()
                    return null
                }
                // FP32: on the S25 GPU, FP16 missed borderline people/objects the CPU finds (70/75 boxes matched,
                // score diff up to 0.17); FP32 reproduced the CPU outputs (Device Run, 2026-11-25).
                val options = CompiledModel.Options(Accelerator.GPU).apply {
                    gpuOptions = CompiledModel.GpuOptions(precision = CompiledModel.GpuOptions.Precision.FP32)
                }
                val model = CompiledModel.create(modelPath, options, env)
                return try {
                    GpuDetector(env, model, inType, outTypes)
                } catch (error: Throwable) {
                    model.close()
                    throw error
                }
            } catch (error: Throwable) {
                env.close()
                throw error
            }
        }
    }
}
