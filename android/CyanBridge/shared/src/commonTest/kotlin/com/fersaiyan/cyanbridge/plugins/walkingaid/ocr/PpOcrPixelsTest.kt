package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PpOcrPixelsTest {
    @Test
    fun aLineIsFoundInTheCropAndReadWithTheNetworksInputLayout() {
        // 256 x 64, red: scaled 2x into the 512 x 256 detector input, the rest black.
        val crop = PixelImage(IntArray(256 * 64) { 0xFFFF0000.toInt() }, 256, 64)
        var detectorInput = FloatArray(0)
        var lineInput = FloatArray(0)
        val ocr = PpOcrPixels(
            detect = { input ->
                detectorInput = input
                FloatArray(256 * 512).also { map ->
                    for (y in 40 until 80) for (x in 100 until 300) map[y * 512 + x] = 0.9f
                }
            },
            recognize = { input ->
                lineInput = input
                // Two steps over {blank, A, B}: "AB".
                floatArrayOf(0f, 0.9f, 0.1f, 0f, 0.1f, 0.7f)
            },
            chars = listOf("<blank>", "A", "B"),
        )

        val line = ocr.read(crop).single()

        assertEquals("AB", line.text)
        assertEquals(0.8f, line.confidence, 1e-4f)
        // The box grew ("unclip") around x 50..150, y 20..40 of the crop.
        assertTrue(line.left in 30..50 && line.right in 150..170 && line.top in 0..20 && line.bottom in 40..60, "$line")
        // BGR with ImageNet mean/std: blue and green are black, red is full.
        assertEquals((0f - 0.485f) / 0.229f, detectorInput[0], 1e-4f)
        assertEquals((1f - 0.406f) / 0.225f, detectorInput[2], 1e-4f)
        assertEquals((0f - 0.406f) / 0.225f, detectorInput[(200 * 512) * 3 + 2], 1e-4f)
        assertEquals(listOf(-1f, -1f, 1f), lineInput.take(3))
        assertEquals(0f, lineInput[(PpOcrPixels.REC_WIDTH - 1) * 3], "padding")
    }

    @Test
    fun aPartTooSmallToReadIsLeftOut() {
        val frame = PixelImage(IntArray(100 * 100) { it }, 100, 100)
        assertNull(frame.crop(NormalizedBox(0f, 0f, 0.2f, 0.5f)))
        val part = frame.crop(NormalizedBox(0.5f, 0.25f, 1f, 0.5f))!!
        assertEquals(50 to 25, part.width to part.height)
        assertEquals(25 * 100 + 50, part.argb.first())
        assertEquals(49 * 100 + 99, part.argb.last())
    }
}
