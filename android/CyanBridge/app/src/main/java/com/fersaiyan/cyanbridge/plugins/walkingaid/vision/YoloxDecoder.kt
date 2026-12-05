package com.fersaiyan.cyanbridge.plugins.walkingaid.vision

import kotlin.math.max
import kotlin.math.min

/**
 * Pre- and post-processing geometry of the YOLOX walking detector (WalkingAidYoloxModels), without Android types so
 * it is unit-tested on the JVM.
 *
 * The frame is letterboxed top-left into the square input: scaled by `min(S / width, S / height)` to
 * `(width * scale) x (height * scale)` (truncated, as cv2 in the training / evaluation code), the rest filled grey. Boxes
 * come back as corners in input pixels; dividing by the scaled content size gives coordinates normalised to the frame,
 * which is what the rest of Walking Aid uses (positions, tracking, warnings).
 */
internal object YoloxDecoder {
    data class Letterbox(val contentWidth: Int, val contentHeight: Int)

    /** One candidate: frame-normalised corners in 0..1. */
    data class Detection(
        val classIndex: Int,
        val score: Float,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val area: Float get() = max(0f, right - left) * max(0f, bottom - top)
    }

    fun letterbox(frameWidth: Int, frameHeight: Int, inputSize: Int): Letterbox {
        require(frameWidth > 0 && frameHeight > 0) { "Empty frame ${frameWidth}x$frameHeight" }
        val scale = min(inputSize.toFloat() / frameWidth, inputSize.toFloat() / frameHeight)
        return Letterbox(
            contentWidth = (frameWidth * scale).toInt().coerceIn(1, inputSize),
            contentHeight = (frameHeight * scale).toInt().coerceIn(1, inputSize),
        )
    }

    /**
     * [outputs]: the model's two outputs in any order, boxes [N, 4] (x0, y0, x1, y1 in input pixels) and scores
     * [N, classCount] (told apart by size). Keeps each candidate's best class when its score reaches [threshold], then
     * per-class NMS at [iouThreshold]; returns the kept detections, best first.
     */
    fun decode(
        outputs: List<FloatArray>,
        letterbox: Letterbox,
        classCount: Int,
        threshold: Float,
        iouThreshold: Float,
    ): List<Detection> {
        require(outputs.size == 2) { "YOLOX has 2 outputs, got ${outputs.size}" }
        val (boxes, scores) = if (outputs[0].size * classCount == outputs[1].size * 4) {
            outputs[0] to outputs[1]
        } else {
            outputs[1] to outputs[0]
        }
        val n = boxes.size / 4
        require(boxes.size == n * 4 && scores.size == n * classCount) {
            "YOLOX outputs ${outputs.map { it.size }} do not match [N,4] + [N,$classCount]"
        }
        val sx = 1f / letterbox.contentWidth
        val sy = 1f / letterbox.contentHeight
        val candidates = ArrayList<Detection>()
        for (i in 0 until n) {
            var best = 0
            var bestScore = scores[i * classCount]
            for (c in 1 until classCount) {
                val v = scores[i * classCount + c]
                if (v > bestScore) { bestScore = v; best = c }
            }
            if (!(bestScore >= threshold)) continue // also drops NaN
            val left = (boxes[i * 4] * sx).coerceIn(0f, 1f)
            val top = (boxes[i * 4 + 1] * sy).coerceIn(0f, 1f)
            val right = (boxes[i * 4 + 2] * sx).coerceIn(0f, 1f)
            val bottom = (boxes[i * 4 + 3] * sy).coerceIn(0f, 1f)
            // Boxes entirely in the grey padding (or degenerate after clamping) describe nothing in the frame.
            if (right <= left || bottom <= top) continue
            candidates += Detection(best, bestScore, left, top, right, bottom)
        }
        return perClassNms(candidates, iouThreshold)
    }

    fun perClassNms(detections: List<Detection>, iouThreshold: Float): List<Detection> {
        val sorted = detections.sortedByDescending { it.score }.toMutableList()
        val kept = ArrayList<Detection>()
        while (sorted.isNotEmpty()) {
            val best = sorted.removeAt(0)
            kept += best
            sorted.removeAll { it.classIndex == best.classIndex && iou(best, it) > iouThreshold }
        }
        return kept
    }

    fun iou(a: Detection, b: Detection): Float {
        val w = min(a.right, b.right) - max(a.left, b.left)
        val h = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (w <= 0f || h <= 0f) return 0f
        val inter = w * h
        return inter / (a.area + b.area - inter)
    }
}
