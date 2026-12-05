package com.fersaiyan.cyanbridge.plugins.walkingaid

data class WalkingAidModelCatalogEntry(
    val id: String,
    val displayName: String,
    val description: String,
    val sourceUrl: String,
    val sourcePageUrl: String,
    val expectedFilename: String,
    val sizeBytes: Long,
    val sha256: String,
    val licenseNote: String,
)

/** Public LiteRT/TFLite artifacts installed directly into Walking Aid's model directory. */
object WalkingAidModelCatalog {
    const val YOLOX_ID = "yolox-s-walking-416"
    const val YOLO11N_ID = "yolo11n-tflite"
    const val DEPTH_ID = "depth-anything-v2-small-252x336"
    const val YOLO_WORLD_ID = "yolo-world-tflite"

    val entries = listOf(
        WalkingAidModelCatalogEntry(
            id = YOLOX_ID,
            displayName = "YOLOX-S walking detector (LiteRT, 416)",
            description = "On-device recognition of people, vehicles and 40 street and indoor objects for walking: " +
                "stairs, poles, bollards, crosswalks, traffic lights, doors and more (NPU, GPU or CPU).",
            sourceUrl = "https://huggingface.co/Fertroll10/cyanbridge-npu-models/resolve/${WalkingAidYoloxModels.REVISION}/${WalkingAidYoloxModels.CPU_GPU.path}",
            sourcePageUrl = "https://huggingface.co/Fertroll10/cyanbridge-npu-models",
            expectedFilename = WalkingAidYoloxModels.CPU_GPU.localName,
            sizeBytes = WalkingAidYoloxModels.CPU_GPU.bytes,
            sha256 = WalkingAidYoloxModels.CPU_GPU.sha256,
            licenseNote = "YOLOX is Apache-2.0; trained on ROD, WOTR, Open Images (CC BY) and NavAble (CC BY 4.0) " +
                "data; attributions in the model repository manifest.",
        ),
        WalkingAidModelCatalogEntry(
            id = YOLO11N_ID,
            displayName = "YOLO11n (LiteRT/TFLite)",
            description = "Fast on-device recognition of common people, animals, vehicles, and objects.",
            sourceUrl = "https://huggingface.co/mehmetkeremturkcan/RubikPi.YOLO11x.Detection/resolve/8eddca915fdcd0e64d56846bf3f895980b526848/yolo11n.tflite",
            sourcePageUrl = "https://huggingface.co/mehmetkeremturkcan/RubikPi.YOLO11x.Detection",
            expectedFilename = "yolo11n_float16.tflite",
            sizeBytes = 2_971_416L,
            sha256 = "3bf2169140efb4f960132f57b454d4836e421a7eaa6e6f0b11748b8791dca8de",
            licenseNote = "Ultralytics YOLO11 is distributed under AGPL-3.0 terms.",
        ),
        WalkingAidModelCatalogEntry(
            id = DEPTH_ID,
            displayName = "Depth Anything V2 Small (LiteRT, 252x336)",
            description = "On-device relative depth for curb and step warnings (NPU, GPU or CPU).",
            sourceUrl = "https://huggingface.co/Fertroll10/cyanbridge-npu-models/resolve/${WalkingAidDepthModels.REVISION}/${WalkingAidDepthModels.CPU_GPU.path}",
            sourcePageUrl = "https://huggingface.co/Fertroll10/cyanbridge-npu-models",
            expectedFilename = WalkingAidDepthModels.CPU_GPU.localName,
            sizeBytes = WalkingAidDepthModels.CPU_GPU.bytes,
            sha256 = WalkingAidDepthModels.CPU_GPU.sha256,
            licenseNote = "Depth Anything V2 Small and this LiteRT conversion are Apache-2.0.",
        ),
        WalkingAidModelCatalogEntry(
            id = YOLO_WORLD_ID,
            displayName = "YOLO-World (LiteRT/TFLite)",
            description = "Larger on-device detector with a built-in vocabulary of common objects.",
            sourceUrl = "https://huggingface.co/wondervictor/YOLO-World/resolve/4340b03f4f59f46279a6581bbb818e0f77765d4d/yolo_world_x_coco_zeroshot_rep_integer_quant.tflite",
            sourcePageUrl = "https://huggingface.co/wondervictor/YOLO-World",
            expectedFilename = "yolo_world.tflite",
            sizeBytes = 73_490_408L,
            sha256 = "cbd5806fbecd5b33664597b9c8e9bb264f7ea0e295ddbf1f80560a131c48bfe0",
            licenseNote = "This YOLO-World export is distributed under GPL-3.0 terms.",
        ),
    )

    /**
     * GPU companions (not listed in the UI): the float YOLO11n graph (cpu_gpu/ANY yolo11n_640_fp32_v4noargmax, the
     * source of the per-SoC NPU builds) with fp16 weights, float32 I/O and the NPU builds' outputs. LiteRT 2.4's GPU
     * returns zeros or wrong values for the CPU model's UINT8 I/O, and int8 activations are wrong or slow on every
     * phone tested; this file ran at 6-26 ms on the GPU and matches its CPU run (GpuSweepTest, 2026-11-27).
     */
    val gpuCompanions = mapOf(
        YOLO11N_ID to WalkingAidModelCatalogEntry(
            id = "yolo11n-tflite-gpu-fp16w",
            displayName = "YOLO11n GPU (float graph, fp16 weights)",
            description = "YOLO11n float graph with fp16 weights for the LiteRT GPU accelerator.",
            sourceUrl = "https://huggingface.co/Fertroll10/cyanbridge-npu-models/resolve/22d594777ca4e5962daf59ce0f287efa4e3e2f4e/gpu/yolo11n_640_v4noargmax_fp16w.tflite",
            sourcePageUrl = "https://huggingface.co/Fertroll10/cyanbridge-npu-models",
            expectedFilename = "yolo11n_gpu_fp16w.tflite",
            sizeBytes = 5_444_412L,
            sha256 = "8b3058eeeec6d573e71a2599651e47ebca65d4fab4608ead050ee788f9d7b7ed",
            licenseNote = "Ultralytics YOLO11 is distributed under AGPL-3.0 terms.",
        ),
    )

    fun findById(id: String): WalkingAidModelCatalogEntry? = entries.firstOrNull { it.id == id }

    private fun byId(id: String): WalkingAidModelCatalogEntry = entries.first { it.id == id }

    /**
     * The detector offered for download: YOLOX for new installs (owner, 2026-12-04). Which one runs depends on the
     * files present ([WalkingAidModelInstaller.activeDetector]): installs that only have YOLO11n keep it until the
     * wearer downloads YOLOX (WalkingAidDetectorUpgrade offers it once).
     */
    val defaultDetector: WalkingAidModelCatalogEntry
        get() = byId(YOLOX_ID)

    /** YOLO11n: the detector of 2.5.1 and older installs (fallback code path). */
    val legacyDetector: WalkingAidModelCatalogEntry
        get() = byId(YOLO11N_ID)

    /** Detector entries that can run Walking Aid, preferred first. */
    val detectors: List<WalkingAidModelCatalogEntry>
        get() = listOf(defaultDetector, legacyDetector)

    /** The entry of a (legacy) model-type pref value: YOLO-World or YOLO11n. The default detector is [defaultDetector]. */
    fun detectorFor(type: String): WalkingAidModelCatalogEntry =
        if (type == WalkingAidPreferences.MODEL_TYPE_YOLO_WORLD) byId(YOLO_WORLD_ID) else legacyDetector

    val depth: WalkingAidModelCatalogEntry
        get() = byId(DEPTH_ID)
}
