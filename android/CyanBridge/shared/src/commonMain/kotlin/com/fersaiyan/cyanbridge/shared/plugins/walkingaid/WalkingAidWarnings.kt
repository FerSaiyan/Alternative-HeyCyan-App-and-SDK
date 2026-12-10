package com.fersaiyan.cyanbridge.shared.plugins.walkingaid

import com.fersaiyan.cyanbridge.shared.vision.Detection
import com.fersaiyan.cyanbridge.shared.vision.Yolo11Decoder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A detected object in a frame, in normalized coordinates (0..1), with its third of the view. */
data class WalkingAidObject(
    val label: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val approaching: Boolean = false,
) {
    val centerX: Float get() = (left + right) / 2f
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    /** Android LiteRtVisionBackend: the box centre's third of the view. */
    val position: String get() = when {
        centerX < 0.33f -> "left"
        centerX > 0.67f -> "right"
        else -> "center"
    }
}

/** A Walking-mode warning to say: "approaching" or "obstacle", with the object's [label], [position] and [centerX]. */
data class WalkingAidWarning(val kind: String, val label: String, val position: String, val centerX: Float)

/**
 * Walking mode's warnings from on-device detections, ported from the Android app's WalkingAidWarningEngine (priorities
 * 1 and 2: an approaching critical object straight ahead, 2.5 s cooldown; a large critical object in the path, 6 s
 * cooldown) with a small tracker in place of WalkingAidHazardTracker: an object approaches when the same class in the
 * same place grew by [APPROACH_GROWTH] since the frame before. No depth (ground) warnings: depth is off by default on
 * Android too.
 */
class WalkingAidWarnings(private val maxFrameGapMs: Long = MAX_FRAME_GAP_MS) {
    private val lastAlert = mutableMapOf<String, Long>()
    private var previous: List<WalkingAidObject> = emptyList()
    private var previousAtMs = Long.MIN_VALUE

    /** The YOLO detections of a [width] x [height] frame as objects, with their approach marked. */
    fun objects(detections: List<Detection>, width: Int, height: Int, nowMs: Long): List<WalkingAidObject> {
        val current = detections.map { d ->
            WalkingAidObject(
                label = Yolo11Decoder.COCO_CLASSES.getOrElse(d.classId) { "object" },
                left = d.left / width,
                top = d.top / height,
                right = d.right / width,
                bottom = d.bottom / height,
            )
        }
        val recent = nowMs - previousAtMs <= maxFrameGapMs
        val marked = current.map { obj ->
            val before = previous.takeIf { recent }?.filter { it.label == obj.label }?.maxByOrNull { iou(it, obj) }
            val grew = before != null && iou(before, obj) >= MIN_TRACK_IOU && area(obj) >= area(before) * (1f + APPROACH_GROWTH)
            obj.copy(approaching = grew)
        }
        previous = current
        previousAtMs = nowMs
        return marked
    }

    /** The warning for this frame, or null (nothing critical, or still cooling down). */
    fun evaluate(objects: List<WalkingAidObject>, nowMs: Long): WalkingAidWarning? {
        for (obj in objects) {
            if (obj.label in CRITICAL_CLASSES && obj.position == "center" && obj.approaching) {
                val key = "approaching:${obj.label}:${obj.position}"
                if (canTrigger(key, nowMs, URGENT_COOLDOWN_MS)) {
                    lastAlert[key] = nowMs
                    return WalkingAidWarning("approaching", obj.label, obj.position, obj.centerX)
                }
            }
        }
        for (obj in objects) {
            if (obj.approaching) continue
            val largeInPath = obj.position == "center" && (obj.height > LARGE_IN_PATH || obj.width > LARGE_IN_PATH)
            if (obj.label in CRITICAL_CLASSES && largeInPath) {
                val key = "obstacle:${obj.label}:${obj.position}"
                if (canTrigger(key, nowMs, DEFAULT_COOLDOWN_MS)) {
                    lastAlert[key] = nowMs
                    return WalkingAidWarning("obstacle", obj.label, obj.position, obj.centerX)
                }
            }
        }
        return null
    }

    fun reset() {
        lastAlert.clear()
        previous = emptyList()
        previousAtMs = Long.MIN_VALUE
    }

    private fun canTrigger(key: String, nowMs: Long, cooldownMs: Long): Boolean =
        lastAlert[key]?.let { nowMs - it >= cooldownMs } ?: true

    private fun area(o: WalkingAidObject) = max(0f, o.width) * max(0f, o.height)

    private fun iou(a: WalkingAidObject, b: WalkingAidObject): Float {
        val w = min(a.right, b.right) - max(a.left, b.left)
        val h = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (w <= 0f || h <= 0f) return 0f
        val inter = w * h
        return inter / (area(a) + area(b) - inter)
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS = 6_000L
        const val URGENT_COOLDOWN_MS = 2_500L
        const val MAX_FRAME_GAP_MS = 4_000L
        const val APPROACH_GROWTH = 0.2f
        const val MIN_TRACK_IOU = 0.3f
        const val LARGE_IN_PATH = 0.35f

        /** Android WalkingAidWarningEngine.CRITICAL_NAVIGATION_CLASSES among the COCO classes. */
        val CRITICAL_CLASSES = setOf(
            "bicycle", "motorcycle", "car", "bus", "truck", "dog", "bench",
            "person", "traffic light", "fire hydrant", "stop sign", "chair",
        )

        /**
         * Clock hour for a box centred at [centerX] (Android WalkingAidDirections.clockHour): 12 = ahead, 1-3 on the
         * right, 9-11 on the left; [fovDegrees] defaults to Android's unverified 100 degrees.
         */
        fun clockHour(centerX: Float, fovDegrees: Float = 100f): Int {
            if (!centerX.isFinite() || !fovDegrees.isFinite()) return 12
            val angle = (centerX.coerceIn(0f, 1f) - 0.5f) * fovDegrees
            val offset = (angle / 30f).roundToInt().coerceIn(-3, 3)
            return if (offset <= 0) 12 + offset else offset
        }
    }
}
