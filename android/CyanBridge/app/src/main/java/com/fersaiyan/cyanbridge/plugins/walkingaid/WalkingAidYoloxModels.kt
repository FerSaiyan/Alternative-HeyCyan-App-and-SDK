package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuModelFactory
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.localmodels.engine.NpuDType

/**
 * The default Walking Aid detector since 2026-12-04 (owner decision): YOLOX-S (Megvii, Apache-2.0) trained by us on a
 * 40-class walking taxonomy (ROD, WOTR, Open Images V7 subset, NavAble; 39,000 images). On the 6,086-image held-out
 * set it scores AP 0.456 / AP50 0.663 against 0.129 / 0.208 for YOLO11n COCO, and it adds 20 classes YOLO11n does not
 * have (stairs, pole, bollard, crosswalk, ...). Files in the public HF repo Fertroll10/cyanbridge-npu-models pinned
 * at [REVISION].
 *
 * Input [1, 416, 416, 3] RGB in [0, 1]: the frame letterboxed top-left (scaled to fit, the rest grey 114/255), the
 * preprocessing it was trained and evaluated with. Outputs, decoded in the graph: boxes [1, 3549, 4] (x0, y0, x1, y1
 * in input pixels) and scores [1, 3549, 40] (objectness x class probability). Post-processing: argmax class, score
 * threshold, per-class NMS at IoU [NMS_IOU].
 *
 * - NPU (int8 weights / int16 activations, LiteRT AOT, QAIRT 2.52, 339/339 ops on the NPU, int16 I/O): Qualcomm
 *   SM8450 / 8475 / 8550 / 8650 / 8750 / 8845 / 8850. AI Hub timings and HTP-emulation checks:
 *   docs/WALKING_AID_MODEL_TEST.md.
 * - NPU, MediaTek MT6989: the same w8a16 recipe and int16 I/O, with the box EXPs written as sigmoid(x)/sigmoid(-x)
 *   (MediaTek runs EXP on the CPU); checked on a Galaxy Tab S10+ (Device Run, 2026-12-04).
 * - NPU, Google Tensor G3 / G4 / G5 / G6: the float graph (fp16 truncation, float I/O); w8a16 drifted on Tensor.
 *   Checked on Pixel 8 / 9 Pro Fold / 10 / 11 in an app process (Device Run, 2026-12-04).
 * - GPU / CPU: the same graph in float with fp16 weights ([CPU_GPU]; LiteRtGpu checks the GPU against the CPU).
 *
 * Downloads pick their files from the HF manifest at download time ([WalkingAidRemoteModels]); this pinned list is
 * the built-in release used when the manifest is unreachable ([builtInRelease]) and for installs made before install
 * records existed. Which build an install runs comes from its [WalkingAidInstallRecords] record when there is one.
 */
internal object WalkingAidYoloxModels {
    const val REVISION = "d3abefb778eccb3deafc83848b9d4c8e4cd30bdc"
    const val INPUT_SIZE = 416
    const val CANDIDATES = 3549
    const val NMS_IOU = 0.65f

    /** Letterbox fill (YOLOX pads with 114 on the 0..255 scale). */
    const val PAD_VALUE = 114

    /** Model class order (taxonomy v1, research scripts/detector/taxonomy.py). */
    val CLASSES = listOf(
        "person", "bicycle", "car", "motorcycle", "bus", "truck", "dog", "traffic_light", "stop_sign", "traffic_sign",
        "fire_hydrant", "bench", "chair", "stairs", "door", "pole", "bollard", "tree", "trash_can", "traffic_cone",
        "road_barrier", "guard_rail", "manhole", "crosswalk", "tactile_paving", "plant_pot", "electrical_box",
        "bicycle_rack", "street_light", "bus_stop", "table", "couch", "bed", "toilet", "sink", "refrigerator", "tv",
        "elevator", "escalator", "handrail",
    )

    /**
     * The label the rest of Walking Aid uses for each class: the COCO names where YOLO11n has the same class ("car",
     * "truck", "bus", "person", "traffic light", "potted plant", ...), so the reader, tracker, warnings and plurals keep
     * working; spaces instead of underscores for the new classes.
     */
    val LABELS: List<String> = CLASSES.map { name ->
        when (name) {
            "plant_pot" -> "potted plant"
            else -> name.replace('_', ' ')
        }
    }

    fun label(classIndex: Int): String = LABELS.getOrElse(classIndex) { "object" }

    class FileSpec(val path: String, val sha256: String, val bytes: Long) {
        val localName: String get() = path.substringAfterLast('/').removeSuffix("_apply_plugin.tflite").removeSuffix(".tflite") + ".tflite"

        /** [int16]: the w8a16 builds' int16 I/O; else float32 I/O (Google Tensor float builds). */
        fun artifact(vendor: LiteRtNpuSupport.Vendor?, soc: String, int16: Boolean = true): NpuArtifacts.Artifact {
            val dtype = if (int16) NpuDType.INT16 else NpuDType.FLOAT32
            val scale = { s: Float -> if (int16) s else 0f }
            return NpuArtifacts.Artifact(
                model = NpuArtifacts.Model.YOLOX_WALKING, vendor = vendor, soc = soc, localName = localName,
                url = NpuArtifacts.url(REVISION, path), sha256 = sha256, bytes = bytes,
                inputs = listOf(NpuArtifacts.TensorSpec("serving_default_args_0", intArrayOf(1, INPUT_SIZE, INPUT_SIZE, 3), dtype, scale(INPUT_SCALE))),
                outputs = listOf(
                    NpuArtifacts.TensorSpec("serving_default_output_0_output", intArrayOf(1, CANDIDATES, 4), dtype, scale(BOXES_SCALE)),
                    NpuArtifacts.TensorSpec("serving_default_output_1_output", intArrayOf(1, CANDIDATES, CLASSES.size), dtype, scale(SCORES_SCALE)),
                ),
            )
        }
    }

    // int16 I/O of the NPU builds (symmetric, zero point 0), from the quantized graph.
    private const val INPUT_SCALE = 3.0518509447574615e-05f
    private const val BOXES_SCALE = 0.02250494621694088f
    private const val SCORES_SCALE = 2.9753011403954588e-05f

    /** The GPU / CPU file (also the Walking Aid catalog's default detector entry). */
    val CPU_GPU = FileSpec("cpu_gpu/ANY/yolox_s_walking_416_fp16w.tflite",
        "4e6208712c9850ef3e220a3585bee59a1d9790f4f5475468ab0c3a89716a1c59", 18_189_392L)

    private fun qc(soc: String, sha256: String, bytes: Long) =
        soc to FileSpec("qualcomm/$soc/yolox_s_walking_416_w8a16_Qualcomm_${soc}_apply_plugin.tflite", sha256, bytes)

    private val QUALCOMM: Map<String, FileSpec> = mapOf(
        qc("SM8450", "73dade7a2910b6af6aff5536f5148c70d1b0d2ee3665fe235d834ff5fb31a4dd", 9_471_808L),
        qc("SM8475", "e15ffeec7efcd7d35cdf2327ddf63667c48622637ac0215b98a6d5a9444e57f7", 9_471_808L),
        qc("SM8550", "fbd5b43e905af0b30b099d3bdfb7b8943df2d670fde333cc2fcbcf48873e83fb", 9_570_112L),
        qc("SM8650", "f1fa6f54246c6657c0a990199b25bb3a42ee57183b3d005a1c75f4f90ee32f71", 9_570_112L),
        qc("SM8750", "8254b7d161a394b3354b599f6673b2a5d643eeeb01370aabfc44d2ec1fcc3d70", 9_578_304L),
        qc("SM8845", "89292c41e353cf9554ed1746342a8eae6cdb4889c9f3226ef67954bfc10d9892", 9_582_400L),
        qc("SM8850", "7259741d0d824148e5fba42da5a099be9c2f590eacd27dbfe6ba2d8180acc2ae", 9_623_360L),
    )

    private val MEDIATEK: Map<String, FileSpec> = mapOf(
        "MT6989" to FileSpec("mediatek/MT6989/yolox_s_walking_416_w8a16_expsig_MediaTek_MT6989_apply_plugin.tflite",
            "d58b425678700d1aaa43cad7e8e0ac3d2437e1a4a73a0570dee00e372317c477", 10_141_248L),
    )

    private fun tensor(g: String, sha256: String, bytes: Long) = "Tensor_$g" to
        FileSpec("google_tensor/Tensor_$g/yolox_s_walking_416_fp32_Google_Tensor_${g}_apply_plugin.tflite", sha256, bytes)

    private val GOOGLE_TENSOR: Map<String, FileSpec> = mapOf(
        tensor("G3", "2e05e4c7cab27661de77fc9b71e63cb8b6d767b8bc09f667a0ac648b0112ff41", 19_906_096L),
        tensor("G4", "88940f3c04bb3845dfd8f1a44eba555fe567e1fbd37e4d2a057cb35271d6e913", 19_906_096L),
        tensor("G5", "db6844b84f334185122999913232649957658e504a4aca7e6abcf6462d729734", 19_424_944L),
        tensor("G6", "0ba830a0725b2fd0d2c70cc26ff663d1b096e85e8f574622ad6c128daedebc2c", 19_820_976L),
    )

    /**
     * This phone's NPU build, when there is one and its NPU runtime is (or can be) installed: the one recorded at
     * download time ([WalkingAidInstallRecords]; null when that download picked none), else the built-in list.
     */
    fun npuArtifact(context: Context): NpuArtifacts.Artifact? {
        if (!LiteRtNpuModelFactory.AVAILABLE) return null
        val npu = runCatching { LiteRtNpuSupport.status(context) }.getOrNull() ?: return null
        if (!npu.available && !npu.skelDownloadable) return null
        WalkingAidInstallRecords.read(context, WalkingAidModelCatalog.YOLOX_ID)?.let { record ->
            return WalkingAidInstallRecords.npuFor(record, npu.vendor, npu.socModel)
        }
        return npuArtifactFor(npu.vendor, npu.socModel)
    }

    /** The built-in list's build for [vendor] / [socModel]. */
    internal fun npuArtifactFor(vendor: LiteRtNpuSupport.Vendor?, socModel: String?): NpuArtifacts.Artifact? =
        WalkingAidRemoteModels.pickNpu(builtInRelease(), WalkingAidRemoteModels.Device(vendor, socModel, npuUsable = true))

    /** The pinned files shipped in the app, as a release (used when the HF manifest cannot be fetched). */
    fun builtInRelease(): WalkingAidRemoteModels.Release = WalkingAidRemoteModels.Release(
        modelId = WalkingAidModelCatalog.YOLOX_ID,
        revision = REVISION,
        source = WalkingAidRemoteModels.Source.BUILT_IN,
        contract = 1,
        fallback = WalkingAidRemoteModels.RemoteFile(CPU_GPU.path, CPU_GPU.sha256, CPU_GPU.bytes),
        npu = QUALCOMM.map { (soc, spec) ->
            WalkingAidRemoteModels.NpuBuild(spec.artifact(LiteRtNpuSupport.Vendor.QUALCOMM, soc), minLiteRt = "2.4.0", minQairt = "2.52.0")
        } + MEDIATEK.map { (soc, spec) ->
            WalkingAidRemoteModels.NpuBuild(spec.artifact(LiteRtNpuSupport.Vendor.MEDIATEK, soc))
        } + GOOGLE_TENSOR.map { (soc, spec) ->
            WalkingAidRemoteModels.NpuBuild(spec.artifact(LiteRtNpuSupport.Vendor.GOOGLE_TENSOR, soc, int16 = false))
        },
    )

    /** Whether [fileName] is this detector's CPU / GPU file. */
    fun isDetectorFile(fileName: String): Boolean = fileName == CPU_GPU.localName
}
