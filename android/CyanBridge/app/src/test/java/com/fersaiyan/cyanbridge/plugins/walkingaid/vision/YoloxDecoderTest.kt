package com.fersaiyan.cyanbridge.plugins.walkingaid.vision

import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidYoloxModels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YoloxDecoderTest {
    private val classes = WalkingAidYoloxModels.CLASSES.size

    @Test
    fun letterboxKeepsTheAspectTopLeft() {
        // Glasses frames: 640x480 landscape -> 416x312 (pad below); EyeVue upright 480x640 -> 312x416 (pad right).
        assertEquals(YoloxDecoder.Letterbox(416, 312), YoloxDecoder.letterbox(640, 480, 416))
        assertEquals(YoloxDecoder.Letterbox(312, 416), YoloxDecoder.letterbox(480, 640, 416))
        assertEquals(YoloxDecoder.Letterbox(416, 416), YoloxDecoder.letterbox(1000, 1000, 416))
    }

    @Test
    fun decodesTheModelLayoutToFrameNormalisedBoxes() {
        val n = WalkingAidYoloxModels.CANDIDATES
        val boxes = FloatArray(n * 4)
        val scores = FloatArray(n * classes)
        // Candidate 7: stairs (13) at 0.8 over the left half of a 640x480 frame (content 416x312).
        put(boxes, scores, 7, floatArrayOf(0f, 78f, 208f, 312f), cls = 13, score = 0.8f)
        // Candidate 100: a weaker class at the same place loses the argmax, and pole (15) is below the threshold.
        scores[100 * classes + 15] = 0.2f
        val box = YoloxDecoder.letterbox(640, 480, 416)
        for (outputs in listOf(listOf(boxes, scores), listOf(scores, boxes))) { // either output order
            val dets = YoloxDecoder.decode(outputs, box, classes, threshold = 0.35f, iouThreshold = 0.65f)
            assertEquals(1, dets.size)
            val d = dets.single()
            assertEquals(13, d.classIndex)
            assertEquals("stairs", WalkingAidYoloxModels.label(d.classIndex))
            assertEquals(0.8f, d.score, 1e-6f)
            assertEquals(0f, d.left, 1e-6f)
            assertEquals(0.25f, d.top, 1e-6f)
            assertEquals(0.5f, d.right, 1e-6f)
            assertEquals(1f, d.bottom, 1e-6f)
        }
    }

    @Test
    fun dropsBoxesInThePaddingAndClampsToTheFrame() {
        val boxes = FloatArray(3 * 4)
        val scores = FloatArray(3 * classes)
        val box = YoloxDecoder.letterbox(640, 480, 416)
        put(boxes, scores, 0, floatArrayOf(10f, 320f, 100f, 410f), cls = 0, score = 0.9f) // entirely in the grey band
        put(boxes, scores, 1, floatArrayOf(-12f, 280f, 60f, 400f), cls = 2, score = 0.9f) // crosses the band and the edge
        scores[2 * classes] = Float.NaN
        val dets = YoloxDecoder.decode(listOf(boxes, scores), box, classes, 0.35f, 0.65f)
        assertEquals(listOf(2), dets.map { it.classIndex })
        val car = dets.single()
        assertEquals(0f, car.left, 1e-6f)
        assertEquals(1f, car.bottom, 1e-6f)
        assertTrue(car.top in 0.89f..0.9f)
    }

    @Test
    fun perClassNmsAtTheTrainedIou() {
        val a = YoloxDecoder.Detection(15, 0.9f, 0.1f, 0.1f, 0.3f, 0.9f)
        val nearDuplicate = YoloxDecoder.Detection(15, 0.6f, 0.11f, 0.1f, 0.31f, 0.9f) // IoU ~0.9 -> dropped
        val sideBySide = YoloxDecoder.Detection(15, 0.7f, 0.2f, 0.1f, 0.4f, 0.9f) // IoU 1/3 -> kept (0.65, not 0.45)
        val otherClass = YoloxDecoder.Detection(9, 0.5f, 0.1f, 0.1f, 0.3f, 0.9f) // same box, traffic sign -> kept
        val kept = YoloxDecoder.perClassNms(listOf(nearDuplicate, otherClass, a, sideBySide), 0.65f)
        assertEquals(listOf(a, sideBySide, otherClass), kept)
    }

    private fun put(boxes: FloatArray, scores: FloatArray, i: Int, xyxy: FloatArray, cls: Int, score: Float) {
        xyxy.copyInto(boxes, i * 4)
        scores[i * classes + cls] = score
    }
}
