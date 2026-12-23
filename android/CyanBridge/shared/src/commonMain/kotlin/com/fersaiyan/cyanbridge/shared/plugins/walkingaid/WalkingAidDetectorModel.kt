package com.fersaiyan.cyanbridge.shared.plugins.walkingaid

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.WalkingAidYolox
import com.fersaiyan.cyanbridge.shared.litert.LiteRtAccelerator
import com.fersaiyan.cyanbridge.shared.litert.LiteRtGpuPrecision
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelFile
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelKind
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelRunner
import com.fersaiyan.cyanbridge.shared.litert.LiteRtRunHint
import com.fersaiyan.cyanbridge.shared.litert.LiteRtSelfTest
import com.fersaiyan.cyanbridge.shared.litert.LiteRtSession
import com.fersaiyan.cyanbridge.shared.litert.LiteRtTensorSpec

/** The walking detector for platforms on the shared LiteRT bridge (iOS): the file Android runs on its GPU and CPU. */
object WalkingAidDetectorModel {
    private const val REVISION = "d3abefb778eccb3deafc83848b9d4c8e4cd30bdc"
    private const val PATH = "cpu_gpu/ANY/yolox_s_walking_416_fp16w.tflite"

    /** Below this agreement with the CPU the GPU's output is not trusted (Android LiteRtGpu makes the same check). */
    const val MIN_GPU_COSINE = 0.99

    val YOLOX = LiteRtModelFile(
        kind = LiteRtModelKind.YOLOX_WALKING,
        modelId = "yolox-s-walking-416",
        path = PATH,
        url = "https://huggingface.co/Fertroll10/cyanbridge-npu-models/resolve/$REVISION/$PATH",
        sha256 = "4e6208712c9850ef3e220a3585bee59a1d9790f4f5475468ab0c3a89716a1c59",
        bytes = 18_189_392L,
        inputs = listOf(LiteRtTensorSpec("serving_default_args_0", listOf(1, WalkingAidYolox.INPUT_SIZE, WalkingAidYolox.INPUT_SIZE, 3), "float32")),
        outputs = listOf(
            LiteRtTensorSpec("serving_default_output_0_output", listOf(1, WalkingAidYolox.CANDIDATES, 4), "float32"),
            LiteRtTensorSpec("serving_default_output_1_output", listOf(1, WalkingAidYolox.CANDIDATES, WalkingAidYolox.CLASSES.size), "float32"),
        ),
        embeddingVariant = null,
        // Not measured on an iPhone yet (minCosVsCpu null): [open] compares the GPU with the CPU on the phone itself.
        ios = LiteRtRunHint(LiteRtAccelerator.GPU, LiteRtGpuPrecision.FP16, LiteRtAccelerator.CPU, programCache = true, minCosVsCpu = null, preferred = true),
        iosSupportFile = false,
    )

    /**
     * Opens the detector at [path]: on the GPU when it gives the same result as the CPU for a patterned picture, else
     * on the CPU. A GPU that silently returns wrong boxes would leave the wearer without warnings. Blocking.
     */
    fun open(runner: LiteRtModelRunner, path: String, cacheDir: String?, gpuAllowed: Boolean = true, log: (String) -> Unit = {}): LiteRtSession {
        val cpu = runner.open(path, LiteRtAccelerator.CPU, null, null)
        if (!gpuAllowed || !runner.gpuAvailable) return cpu
        val gpu = runCatching { runner.open(path, LiteRtAccelerator.GPU, LiteRtGpuPrecision.FP16, cacheDir) }
            .onFailure { log("GPU did not open: ${it.message}") }.getOrNull() ?: return cpu
        val agreement = runCatching {
            check(gpu.accelerator == LiteRtAccelerator.GPU) { "fell back to the CPU" }
            val probe = probe()
            val expected = cpu.run(probe)
            val actual = gpu.run(probe)
            check(expected.size == actual.size && actual.all { out -> out.all(Float::isFinite) }) { "output is not usable" }
            expected.indices.minOf { LiteRtSelfTest.cosine(expected[it], actual[it]) }
        }.onFailure { log("GPU check failed: ${it.message}") }.getOrNull()
        log("GPU agreement with the CPU: $agreement")
        val keep = if (agreement != null && agreement >= MIN_GPU_COSINE) gpu else cpu
        (if (keep === gpu) cpu else gpu).close()
        return keep
    }

    private fun probe(): FloatArray {
        val size = WalkingAidYolox.INPUT_SIZE
        return FloatArray(size * size * 3) { i ->
            val x = i / 3 % size
            val y = i / 3 / size
            ((x * 7 + y * 13 + (i % 3) * 61 + ((x / 32 + y / 32) % 2) * 96) and 0xFF) / 255f
        }
    }
}
