package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuModelFactory
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.localmodels.engine.NpuDType
import java.util.Locale

/**
 * Depth Anything V2 Small (Apache-2.0) for Walking Aid's ground check, re-exported 2026-12-03 at 252x336 (4:3
 * landscape, the glasses' native aspect; 432 ViT tokens instead of the 2,304 of the old 896x504 DA3 file). Input NHWC
 * float32 [1, 252, 336, 3] RGB in [0, 1] (ImageNet normalisation is inside the graph); output [1, 252, 336] relative
 * disparity (bigger = closer). Files in the public HF repo Fertroll10/cyanbridge-npu-models pinned at [REVISION].
 *
 * - NPU (fp16, LiteRT AOT, QAIRT 2.52): Qualcomm Galaxy S23U SM8550 8.9 ms, S24U SM8650 6.3 ms, S25U SM8750 4.3 ms,
 *   S26U SM8850 3.5 ms (AI Hub medians, 2026-12-03; output cosine vs fp32 >= 0.99999); SM8450 / SM8475 / SM8845 builds
 *   match fp32 in HTP emulation (cos >= 0.99998) but were not run on a phone.
 * - GPU / CPU: the same graph with fp16 weights (LiteRtGpu checks the GPU against the CPU before using it).
 */
internal object WalkingAidDepthModels {
    const val REVISION = "c1e48042b61f5a2a51e7fb7373d4a3f12fcbce90"
    const val INPUT_HEIGHT = 252
    const val INPUT_WIDTH = 336

    class FileSpec(val path: String, val sha256: String, val bytes: Long) {
        val localName: String get() = path.substringAfterLast('/').removeSuffix("_apply_plugin.tflite").removeSuffix(".tflite") + ".tflite"

        fun artifact(vendor: LiteRtNpuSupport.Vendor?, soc: String): NpuArtifacts.Artifact = NpuArtifacts.Artifact(
            model = NpuArtifacts.Model.DEPTH_DA2S, vendor = vendor, soc = soc, localName = localName,
            url = NpuArtifacts.url(REVISION, path), sha256 = sha256, bytes = bytes,
            inputs = listOf(NpuArtifacts.TensorSpec("serving_default_args_0", intArrayOf(1, INPUT_HEIGHT, INPUT_WIDTH, 3), NpuDType.FLOAT32)),
            outputs = listOf(NpuArtifacts.TensorSpec("serving_default_output_0_output", intArrayOf(1, INPUT_HEIGHT, INPUT_WIDTH), NpuDType.FLOAT32)),
        )
    }

    /** The GPU / CPU file (also the Walking Aid catalog's depth entry). */
    val CPU_GPU = FileSpec("cpu_gpu/ANY/da2s_252x336_fp16w.tflite",
        "90409cc5e6475dd0a74882649f3cb24207a3c0222386f2d140c5eae136ba9ec7", 49_730_464L)

    private fun qc(soc: String, sha256: String, bytes: Long) =
        soc to FileSpec("qualcomm/$soc/da2s_252x336_fp32_Qualcomm_${soc}_apply_plugin.tflite", sha256, bytes)

    private val QUALCOMM: Map<String, FileSpec> = mapOf(
        qc("SM8450", "63700e01a879b15b54f16c093fdc2620c9b7d51c21e754941237375e5c3fcf35", 49_575_552L),
        qc("SM8475", "85daf54855aa1cf27bbe23aeb97be640a5650b8dfd6d610de507d467592554af", 49_579_648L),
        qc("SM8550", "65edd4fd56f5ee8c05f481c89f9ad5dbd44ea9d2f76c4fec7fccf68c4de1eda5", 50_386_560L),
        qc("SM8650", "34b4b27dfa8ad7b846a50064b0101bf4d112fea3bfdf2b917eb49098d7446c87", 50_390_656L),
        qc("SM8750", "e73bc01dcd6bf2d8f9fe57dc1e37897334024ae8ff65d88f9ceadd55cf9d42ea", 50_407_040L),
        qc("SM8845", "6d95c5de817d589a5554695b60e492bb22a3ed55e6736c94f5cff26410231818", 50_411_136L),
        qc("SM8850", "36a89a7f25379c37e4d9dc221f4999a5814a440afd4e5587c2b5f7958ea2b3b1", 50_480_768L),
    )

    /** This phone's NPU build, when there is one and its NPU runtime is (or can be) installed. */
    fun npuArtifact(context: Context): NpuArtifacts.Artifact? {
        if (!LiteRtNpuModelFactory.AVAILABLE) return null
        val npu = runCatching { LiteRtNpuSupport.status(context) }.getOrNull() ?: return null
        if (!npu.available && !npu.skelDownloadable) return null
        return npuArtifactFor(npu.vendor, npu.socModel)
    }

    internal fun npuArtifactFor(vendor: LiteRtNpuSupport.Vendor?, socModel: String?): NpuArtifacts.Artifact? {
        if (vendor != LiteRtNpuSupport.Vendor.QUALCOMM || socModel == null) return null
        val soc = socModel.uppercase(Locale.ROOT)
        return QUALCOMM[soc]?.artifact(vendor, soc)
    }
}
