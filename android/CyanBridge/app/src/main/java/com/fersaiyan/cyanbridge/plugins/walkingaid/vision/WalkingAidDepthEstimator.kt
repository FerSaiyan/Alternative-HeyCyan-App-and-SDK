package com.fersaiyan.cyanbridge.plugins.walkingaid.vision

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.engine.GpuFloatModel
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtGpu
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifactDownloader
import com.fersaiyan.cyanbridge.localmodels.engine.NpuFloatRunner
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidDepthModels
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs.WalkingAid
import com.fersaiyan.cyanbridge.shared.prefs.edit
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.google.ai.edge.litert.CompiledModel
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Where the depth model runs. */
enum class DepthAccelerator { NPU, GPU, CPU }

/**
 * Walking Aid's relative-depth model and the ground check on its output.
 *
 * Model: Depth Anything V2 Small at 252x336 ([WalkingAidDepthModels]); this phone's NPU build when installed, else the
 * GPU (OpenCL on Snapdragon, OpenGL elsewhere, checked against the CPU first), else the CPU. Older installs that only
 * have the 896x504 Depth Anything 3 file (or a DA-V2 file named depth_anything_v2_small.tflite) keep working on the
 * CPU; the service only uses the CPU in photo mode. DA3 outputs depth (bigger = farther), DA-V2 disparity (bigger =
 * closer): everything after [run] works on disparity.
 *
 * The frame is centre-cropped to the model's aspect (4:3 landscape for the 252x336 graph) instead of squeezed, then
 * resized. Opens lazily on the first call so starting Walking Aid (and YOLO) never waits for it.
 */
internal class WalkingAidDepthEstimator(
    private val context: Context,
    /** An explicitly chosen processor (as for the detector): CPU = CPU only, GPU = no NPU; null = fastest available. */
    private val preferred: LocalComputeBackend? = null,
) : AutoCloseable {
    private enum class Layout { NHWC_UNIT, NHWC_IMAGENET, NCHW_IMAGENET }

    private class Engine(
        val accelerator: DepthAccelerator,
        val width: Int,
        val height: Int,
        val layout: Layout,
        /** True when the output is depth (bigger = farther) rather than disparity. */
        val outputIsDepth: Boolean,
        val description: String,
        val run: (FloatArray) -> FloatArray,
        val release: () -> Unit,
    )

    @Volatile private var engine: Engine? = null
    @Volatile private var opened = false
    var initError: String? = null
        private set

    val accelerator: DepthAccelerator? get() = open()?.accelerator
    val description: String? get() = open()?.description

    @Synchronized
    private fun open(): Engine? {
        if (opened) return engine
        opened = true
        engine = runCatching { openEngine() }
            .onFailure { initError = "Depth model failed to load: ${it.message}"; Log.e(TAG, initError!!, it) }
            .getOrNull()
        engine?.let { Log.i(TAG, "Depth: ${it.description}") }
        return engine
    }

    private fun openEngine(): Engine? {
        val da2 = locate(WalkingAidDepthModels.CPU_GPU.localName)
        if (da2 != null) {
            if (preferred == null || preferred == LocalComputeBackend.NPU_EXPERIMENTAL) openNpu()?.let { return it }
            if (preferred != LocalComputeBackend.CPU) openGpu(da2)?.let { return it }
            return openCpu(da2, outputIsDepth = false)
        }
        // Installs from before 2.5.2: CPU only (the 896x504 DA3 file is ~30x slower than the 252x336 graph).
        locate(LEGACY_DA3)?.let { return openCpu(it, outputIsDepth = true) }
        locate(LEGACY_DA2)?.let { return openCpu(it, outputIsDepth = false) }
        initError = "Depth model missing (${WalkingAidDepthModels.CPU_GPU.localName})"
        return null
    }

    private fun openNpu(): Engine? {
        val artifact = WalkingAidDepthModels.npuArtifact(context) ?: return null
        val file = File(context.filesDir, artifact.localName)
        if (!NpuArtifactDownloader.isInstalled(file, artifact)) return null
        if (!LiteRtNpuSupport.status(context).available) return null
        val runner = runCatching { NpuFloatRunner.open(context, artifact, file.absolutePath) }
            .onFailure { Log.w(TAG, "Depth NPU build failed to load; trying the GPU: ${it.message}", it) }
            .getOrNull() ?: return null
        return Engine(
            accelerator = DepthAccelerator.NPU,
            width = WalkingAidDepthModels.INPUT_WIDTH,
            height = WalkingAidDepthModels.INPUT_HEIGHT,
            layout = Layout.NHWC_UNIT,
            outputIsDepth = false,
            description = "${artifact.vendor?.label} NPU (${artifact.localName})",
            run = { input -> runner.run(input)[0] },
            release = runner::close,
        )
    }

    /**
     * GPU at [GPU_PRECISION] after the CPU-agreement probe. A process killed while the GPU compiles (LMK; Parakeet's
     * 1.2 GB graph did that on 8 GB phones) leaves the "opening" mark behind, and the GPU is not tried again for depth.
     */
    private fun openGpu(file: File): Engine? {
        if (WalkingAid.depthGpuOpening[context] || WalkingAid.depthGpuBroken[context]) {
            WalkingAid.edit(context, commit = true) {
                this[WalkingAid.depthGpuOpening] = false
                this[WalkingAid.depthGpuBroken] = true
            }
            Log.w(TAG, "Depth GPU did not finish opening before; using the CPU")
            return null
        }
        WalkingAid.edit(context, commit = true) { this[WalkingAid.depthGpuOpening] = true }
        val w = WalkingAidDepthModels.INPUT_WIDTH
        val h = WalkingAidDepthModels.INPUT_HEIGHT
        val probe = FloatArray(w * h * 3) { i ->
            val p = i / 3
            val x = p % w
            val y = p / w
            ((x * 7 + y * 13 + (i % 3) * 61 + ((x / 24 + y / 24) % 2) * 96) and 0xFF) / 255f
        }
        val gpu: GpuFloatModel? = try {
            runCatching { LiteRtGpu.open(context, file, GPU_PRECISION, listOf(probe)) }
                .onFailure { Log.w(TAG, "Depth GPU failed; using the CPU: ${it.message}", it) }
                .getOrNull()
        } finally {
            WalkingAid.edit(context, commit = true) { this[WalkingAid.depthGpuOpening] = false }
        }
        gpu ?: return null
        return Engine(
            accelerator = DepthAccelerator.GPU,
            width = w,
            height = h,
            layout = Layout.NHWC_UNIT,
            outputIsDepth = false,
            description = gpu.description,
            run = { input -> gpu.run(input)[0] },
            release = gpu::close,
        )
    }

    private fun openCpu(file: File, outputIsDepth: Boolean): Engine {
        val interpreter = Interpreter(map(file), Interpreter.Options().apply { setUseXNNPACK(true); setNumThreads(CPU_THREADS) })
        val shape = interpreter.getInputTensor(0).shape()
        require(shape.size == 4 && interpreter.getInputTensor(0).dataType() == DataType.FLOAT32) {
            "Unsupported depth input ${shape.contentToString()}"
        }
        val nchw = shape[1] == 3
        val height = if (nchw) shape[2] else shape[1]
        val width = if (nchw) shape[3] else shape[2]
        // The 252x336 graph normalises inside; the older files take ImageNet-normalised input.
        val layout = when {
            file.name == WalkingAidDepthModels.CPU_GPU.localName -> Layout.NHWC_UNIT
            nchw -> Layout.NCHW_IMAGENET
            else -> Layout.NHWC_IMAGENET
        }
        val output = interpreter.getOutputTensor(0)
        require(output.shape().fold(1) { a, d -> a * d } == width * height) {
            "Unsupported depth output ${output.shape().contentToString()}"
        }
        val inBuffer = ByteBuffer.allocateDirect(interpreter.getInputTensor(0).numBytes()).order(ByteOrder.nativeOrder())
        val outBuffer = ByteBuffer.allocateDirect(output.numBytes()).order(ByteOrder.nativeOrder())
        return Engine(
            accelerator = DepthAccelerator.CPU,
            width = width,
            height = height,
            layout = layout,
            outputIsDepth = outputIsDepth,
            description = "XNNPACK CPU, $CPU_THREADS threads (${file.name}, ${width}x$height)",
            run = { input ->
                inBuffer.rewind()
                inBuffer.asFloatBuffer().put(input)
                outBuffer.rewind()
                interpreter.run(inBuffer, outBuffer)
                outBuffer.rewind()
                FloatArray(width * height).also { outBuffer.asFloatBuffer().get(it) }
            },
            release = interpreter::close,
        )
    }

    /** Depth for [frame] plus the ground check; [objects] (normalised to the frame) are left out of the check. */
    fun estimate(frame: VisionFrame, objects: List<DetectedObject>): DepthResult? {
        val e = open() ?: return null
        val t0 = SystemClock.elapsedRealtime()
        val src = frame.bitmap
        val crop = centerCrop(src.width, src.height, e.width, e.height)
        val cropped = if (crop.isFull(src.width, src.height)) src else Bitmap.createBitmap(src, crop.x, crop.y, crop.w, crop.h)
        val scaled = Bitmap.createScaledBitmap(cropped, e.width, e.height, true)
        val pixels = IntArray(e.width * e.height)
        scaled.getPixels(pixels, 0, e.width, 0, 0, e.width, e.height)
        if (scaled !== cropped && scaled !== src) scaled.recycle()
        if (cropped !== src) cropped.recycle()
        val input = input(pixels, e.layout)
        val tModel = SystemClock.elapsedRealtime()
        val raw = e.run(input)
        val modelMs = SystemClock.elapsedRealtime() - tModel
        val disparity = if (e.outputIsDepth) FloatArray(raw.size) { 1f / max(raw[it], 1e-3f) } else raw
        val boxes = objects.filterNot { it.label in WalkingAidGroundCheck.GROUND_SURFACE_LABELS }
            .mapNotNull { mapBox(it, src.width, src.height, crop) }
        val bands = WalkingAidGroundCheck.check(disparity, e.height, e.width, boxes)
        val closest = closestRegion(disparity, e.height, e.width)
        val strongest = bands.filterNotNull().filter { it.kind != null }.maxByOrNull { kotlin.math.abs(it.jump) }
        return DepthResult(
            relativeDepthSummary = "Relative depth (${e.accelerator}): closest surface $closest; ground " +
                bands.mapIndexed { i, b -> "${WalkingAidGroundCheck.bandPosition(i)}=${b?.kind ?: "flat"}" }.joinToString(","),
            groundDiscontinuityDetected = false,
            closestRegion = closest,
            inferenceTimeMs = SystemClock.elapsedRealtime() - t0,
            modelTimeMs = modelMs,
            accelerator = e.accelerator,
            groundBands = bands,
            groundHazard = strongest,
        )
    }

    private fun input(pixels: IntArray, layout: Layout): FloatArray {
        val n = pixels.size
        val out = FloatArray(n * 3)
        for (i in 0 until n) {
            val p = pixels[i]
            val r = ((p shr 16) and 0xFF) / 255f
            val g = ((p shr 8) and 0xFF) / 255f
            val b = (p and 0xFF) / 255f
            when (layout) {
                Layout.NHWC_UNIT -> { out[i * 3] = r; out[i * 3 + 1] = g; out[i * 3 + 2] = b }
                Layout.NHWC_IMAGENET -> { out[i * 3] = (r - MEAN[0]) / STD[0]; out[i * 3 + 1] = (g - MEAN[1]) / STD[1]; out[i * 3 + 2] = (b - MEAN[2]) / STD[2] }
                Layout.NCHW_IMAGENET -> { out[i] = (r - MEAN[0]) / STD[0]; out[n + i] = (g - MEAN[1]) / STD[1]; out[2 * n + i] = (b - MEAN[2]) / STD[2] }
            }
        }
        return out
    }

    override fun close() {
        synchronized(this) {
            engine?.release?.invoke()
            engine = null
            opened = true
        }
    }

    private fun locate(name: String): File? =
        listOf(File(context.filesDir, name), File(context.getExternalFilesDir(null), name))
            .firstOrNull { it.isFile && it.length() > 0L }

    private fun map(file: File): ByteBuffer = FileInputStream(file).use { fis ->
        fis.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length()).apply { order(ByteOrder.nativeOrder()) }
    }

    internal data class Crop(val x: Int, val y: Int, val w: Int, val h: Int) {
        fun isFull(width: Int, height: Int) = x == 0 && y == 0 && w == width && h == height
    }

    companion object {
        private const val TAG = "WalkingAidDepth"
        const val LEGACY_DA3 = "depth_anything_3_small.tflite"
        const val LEGACY_DA2 = "depth_anything_v2_small.tflite"
        private const val CPU_THREADS = 3
        // FP16: the whole graph runs on LiteRT 2.4's GPU engine with cos 0.99999 vs CPU and no overflow (host WebGPU check,
        // 2026-12-03); LiteRtGpu still compares it with the CPU (non-finite outputs rejected) before use.
        private val GPU_PRECISION = CompiledModel.GpuOptions.Precision.FP16
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

        /** The largest centred region of the frame with the model's aspect (no squeezing). */
        internal fun centerCrop(srcW: Int, srcH: Int, modelW: Int, modelH: Int): Crop {
            val target = modelW.toDouble() / modelH
            return if (srcW.toDouble() / srcH > target) {
                val w = min(srcW, (srcH * target).roundToInt())
                Crop((srcW - w) / 2, 0, w, srcH)
            } else {
                val h = min(srcH, (srcW / target).roundToInt())
                Crop(0, (srcH - h) / 2, srcW, h)
            }
        }

        /** A detection box (normalised to the frame) in the crop's normalised coordinates; null when outside it. */
        internal fun mapBox(obj: DetectedObject, srcW: Int, srcH: Int, crop: Crop): WalkingAidGroundCheck.Box? {
            val b = obj.boundingBox
            val l = ((b.left * srcW - crop.x) / crop.w).coerceIn(0f, 1f)
            val r = ((b.right * srcW - crop.x) / crop.w).coerceIn(0f, 1f)
            val t = ((b.top * srcH - crop.y) / crop.h).coerceIn(0f, 1f)
            val bt = ((b.bottom * srcH - crop.y) / crop.h).coerceIn(0f, 1f)
            return if (r > l && bt > t) WalkingAidGroundCheck.Box(l, t, r, bt) else null
        }

        /** Third of the lower frame (left / center / right) holding the closest surface (largest disparity). */
        internal fun closestRegion(disparity: FloatArray, height: Int, width: Int): String {
            val best = FloatArray(3) { -Float.MAX_VALUE }
            for (y in (height * 0.6f).toInt() until height) {
                for (x in 0 until width) {
                    val third = min(2, x * 3 / width)
                    val d = disparity[y * width + x]
                    if (d > best[third]) best[third] = d
                }
            }
            return when (best.indices.maxBy { best[it] }) {
                0 -> "left"
                2 -> "right"
                else -> "center"
            }
        }
    }
}
