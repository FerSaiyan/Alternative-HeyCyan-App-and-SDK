package com.fersaiyan.cyanbridge.plugins.walkingaid.vision

import com.fersaiyan.cyanbridge.shared.vision.ImageResize

/**
 * The YOLOX-S walking detector's contract, the same on every platform and processor (which files run where: Android
 * WalkingAidYoloxModels, iOS WalkingAidIosModels). Input [1, 416, 416, 3] RGB in [0, 1], the frame letterboxed top-left
 * on grey; outputs boxes [1, 3549, 4] in input pixels and class scores [1, 3549, 40].
 */
object WalkingAidYolox {
    const val INPUT_SIZE = 416
    const val CANDIDATES = 3549
    const val NMS_IOU = 0.65f
    const val CONFIDENCE_THRESHOLD = 0.35f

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

    /**
     * The model's outputs for a frame letterboxed as [letterbox], as objects in fractions of that frame. [labels] are the
     * model's classes in order.
     */
    fun objects(outputs: List<FloatArray>, letterbox: YoloxDecoder.Letterbox, labels: List<String> = LABELS): List<DetectedObject> =
        YoloxDecoder.decode(outputs, letterbox, labels.size, CONFIDENCE_THRESHOLD, NMS_IOU).map { d ->
            DetectedObject(
                label = labels.getOrElse(d.classIndex) { "object" },
                confidence = d.score,
                boundingBox = NormalizedBox(d.left, d.top, d.right, d.bottom),
                position = position((d.left + d.right) / 2f),
            )
        }

    /** The third of the view a box centred at [centerX] is in. */
    fun position(centerX: Float): String = when {
        centerX < 0.33f -> "left"
        centerX > 0.66f -> "right"
        else -> "center"
    }

    /** The model input of an ARGB frame ([ImageResize] resampling; Android builds its own from a Bitmap). */
    fun input(argb: IntArray, width: Int, height: Int): Pair<FloatArray, YoloxDecoder.Letterbox> {
        val box = YoloxDecoder.letterbox(width, height, INPUT_SIZE)
        val scaled = ImageResize.bilinearArgb(argb, width, height, box.contentWidth, box.contentHeight)
        val input = FloatArray(INPUT_SIZE * INPUT_SIZE * 3) { PAD_VALUE / 255f }
        for (y in 0 until box.contentHeight) for (x in 0 until box.contentWidth) {
            val pixel = scaled[y * box.contentWidth + x]
            val o = (y * INPUT_SIZE + x) * 3
            input[o] = ((pixel shr 16) and 0xFF) / 255f
            input[o + 1] = ((pixel shr 8) and 0xFF) / 255f
            input[o + 2] = (pixel and 0xFF) / 255f
        }
        return input to box
    }
}
