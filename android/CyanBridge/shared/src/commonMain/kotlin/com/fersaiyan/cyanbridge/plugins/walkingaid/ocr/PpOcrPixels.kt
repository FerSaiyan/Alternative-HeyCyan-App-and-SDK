package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox
import com.fersaiyan.cyanbridge.shared.vision.ImageResize
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** An image as packed ARGB pixels, row-major. */
class PixelImage(val argb: IntArray, val width: Int, val height: Int) {
    fun resized(toWidth: Int, toHeight: Int): IntArray = ImageResize.bilinearArgb(argb, width, height, toWidth, toHeight)

    fun crop(left: Int, top: Int, cropWidth: Int, cropHeight: Int): PixelImage {
        val out = IntArray(cropWidth * cropHeight)
        for (y in 0 until cropHeight) {
            val from = (top + y) * width + left
            argb.copyInto(out, y * cropWidth, from, from + cropWidth)
        }
        return PixelImage(out, cropWidth, cropHeight)
    }

    /** The [box] part; null when it is too small to read. */
    fun crop(box: NormalizedBox): PixelImage? {
        val left = (box.left * width).toInt().coerceIn(0, width - 1)
        val top = (box.top * height).toInt().coerceIn(0, height - 1)
        val right = (box.right * width).toInt().coerceIn(left + 1, width)
        val bottom = (box.bottom * height).toInt().coerceIn(top + 1, height)
        if (right - left < 32 || bottom - top < 16) return null
        return crop(left, top, right - left, bottom - top)
    }

    /** How sharp it is, comparable between crops of one vehicle (Android WalkingAidReader.sharpness). */
    fun sharpness(): Float {
        val w = WalkingAidReaderRules.SHARPNESS_WIDTH
        val h = (w * height / width).coerceIn(8, w)
        return OcrText.laplacianVariance(resized(w, h), w, h)
    }
}

/**
 * PP-OCRv6 small detector + recognizer on pixels, for platforms without Android's Bitmap; the same steps as the app's
 * PpOcrEngine (which keeps its own Bitmap scaling): the crop letterboxed top-left into 256 x 512, BGR, ImageNet
 * mean/std; [DbPostprocess]; each line resized to height 48, BGR, (x/255 - 0.5) / 0.5, right-padded with 0; greedy CTC
 * over [chars] (index 0 = blank). [detect] and [recognize] run the two networks. Not thread-safe.
 */
class PpOcrPixels(
    private val detect: (FloatArray) -> FloatArray,
    private val recognize: (FloatArray) -> FloatArray,
    private val chars: List<String>,
) {
    private val plateMask by lazy { OcrText.plateClassMask(chars) }

    /** The crop's text lines, with their place in it. [plate]: only the characters plates have. */
    fun read(crop: PixelImage, plate: Boolean = false): List<OcrText.TextLine> {
        val scale = min(DET_HEIGHT.toFloat() / crop.height, DET_WIDTH.toFloat() / crop.width)
        val map = detect(detectorInput(crop, scale))
        return DbPostprocess.boxes(map, DET_WIDTH, DET_HEIGHT).mapNotNull { box ->
            val left = (box.left / scale).toInt().coerceIn(0, crop.width - 1)
            val top = (box.top / scale).toInt().coerceIn(0, crop.height - 1)
            val right = ceil(box.right / scale).toInt().coerceIn(1, crop.width)
            val bottom = ceil(box.bottom / scale).toInt().coerceIn(1, crop.height)
            if (right - left < 4 || bottom - top < 4) return@mapNotNull null
            val (text, confidence) = line(crop.crop(left, top, right - left, bottom - top), plate)
            if (text.isBlank()) null else OcrText.TextLine(text, top, bottom, left, right, confidence)
        }
    }

    private fun line(line: PixelImage, plate: Boolean): Pair<String, Float> {
        val w = min(REC_WIDTH, max(1, ceil(REC_HEIGHT * line.width.toFloat() / max(1, line.height)).toInt()))
        val pixels = line.resized(w, REC_HEIGHT)
        val input = FloatArray(REC_HEIGHT * REC_WIDTH * 3) // zero = padding, after normalization
        for (y in 0 until REC_HEIGHT) for (x in 0 until w) {
            val p = pixels[y * w + x]
            val o = (y * REC_WIDTH + x) * 3
            input[o] = (p and 0xFF) / 127.5f - 1f
            input[o + 1] = ((p shr 8) and 0xFF) / 127.5f - 1f
            input[o + 2] = ((p shr 16) and 0xFF) / 127.5f - 1f
        }
        return OcrText.ctcGreedy(recognize(input), chars.size, chars, if (plate) plateMask else null)
    }

    private fun detectorInput(crop: PixelImage, scale: Float): FloatArray {
        val w = max(1, (crop.width * scale).roundToInt()).coerceAtMost(DET_WIDTH)
        val h = max(1, (crop.height * scale).roundToInt()).coerceAtMost(DET_HEIGHT)
        val pixels = crop.resized(w, h)
        // The letterbox is black (0) before normalization.
        val input = FloatArray(DET_HEIGHT * DET_WIDTH * 3) { i -> -MEAN[i % 3] / STD[i % 3] }
        for (y in 0 until h) for (x in 0 until w) {
            val p = pixels[y * w + x]
            val o = (y * DET_WIDTH + x) * 3
            input[o] = ((p and 0xFF) / 255f - MEAN[0]) / STD[0]
            input[o + 1] = (((p shr 8) and 0xFF) / 255f - MEAN[1]) / STD[1]
            input[o + 2] = (((p shr 16) and 0xFF) / 255f - MEAN[2]) / STD[2]
        }
        return input
    }

    companion object {
        const val DET_HEIGHT = 256
        const val DET_WIDTH = 512
        const val REC_HEIGHT = 48
        const val REC_WIDTH = 320

        // ImageNet mean/std, applied to the B, G, R channels in that order (PaddleOCR on cv2 BGR images).
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)
    }
}
