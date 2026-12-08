package com.fersaiyan.cyanbridge.hil

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.File
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * PhotoProfileTest only (not in the app: Device Run 2026-12-07 found the runtime's own decode and resize at 0.1 s for a
 * 768x1024 photo and 0.3 s for 12 MP, on the A35, so scaling it first saves too little).
 * A photo for a local Gemma 4 turn at the size its vision encoder takes. LiteRT-LM decodes the JPEG with stb_image and
 * resizes it on one CPU thread before patchifying it; a full-resolution glasses photo (up to 12 MP) costs that decode
 * and resize on every photo turn. Android's decoder (libjpeg-turbo, DCT scaling through inSampleSize) does it much
 * faster, so the photo is scaled here to the runtime's own target size (same formula as LiteRT-LM's
 * GetAspectRatioPreservingSize, support/preprocessor/image_preprocessor_utils.cc), and the runtime's resize is then
 * close to a copy. Photos at or below that size are passed as they are.
 */
internal object LocalPhotoInput {
    private const val TAG = "LocalPhotoInput"

    /** Gemma 4 (LiteRT-LM Gemma4DataProcessor): 16 px patches, 3x3 pooling, one image token per 9 patches. */
    const val PATCH = 16
    const val POOLING = 3

    /** The model's default visual token budget (largest vision signature of gemma-4-E2B-it.litertlm). */
    const val DEFAULT_BUDGET = 280

    /** JPEG quality of the scaled copy (the encoder sees it at this size anyway). */
    private const val QUALITY = 92

    /**
     * Width and height LiteRT-LM resizes a [width] x [height] photo to for [budget] visual tokens: the largest
     * aspect-preserving size whose sides are multiples of 48 px (patch x pooling) within budget x 9 patches.
     */
    fun targetSize(width: Int, height: Int, budget: Int = DEFAULT_BUDGET): Pair<Int, Int> {
        require(width > 0 && height > 0 && budget > 0)
        val maxPatches = budget * POOLING * POOLING
        val targetPx = maxPatches.toDouble() * PATCH * PATCH
        val factor = sqrt(targetPx / (width.toDouble() * height))
        val side = POOLING * PATCH
        var h = floor(factor * height / side).toInt() * side
        var w = floor(factor * width / side).toInt() * side
        val maxSide = (maxPatches / (POOLING * POOLING)) * side
        if (h == 0) { h = side; w = minOf((width / height) * side, maxSide) }
        if (w == 0) { w = side; h = minOf((height / width) * side, maxSide) }
        return w to h
    }

    /**
     * [path] scaled to [targetSize] as a JPEG in [dir] (named after the source, replaced on each call), or [path] itself
     * when it is not larger than that size, cannot be read, or scaling fails.
     */
    fun forModel(path: String, budget: Int = DEFAULT_BUDGET, dir: File): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val (w, h) = bounds.outWidth to bounds.outHeight
        if (w <= 0 || h <= 0) return path
        val (tw, th) = targetSize(w, h, budget)
        if (w <= tw && h <= th) return path
        return runCatching {
            var sample = 1
            while (w / (sample * 2) >= tw && h / (sample * 2) >= th) sample *= 2
            val decoded = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return path
            val scaled = if (decoded.width == tw && decoded.height == th) decoded else Bitmap.createScaledBitmap(decoded, tw, th, true)
            dir.mkdirs()
            val out = File(dir, "model_" + File(path).nameWithoutExtension + ".jpg")
            out.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
            out.absolutePath
        }.onFailure { Log.w(TAG, "Photo not scaled for the model, passing it as is: ${it.message}") }.getOrDefault(path)
    }
}
