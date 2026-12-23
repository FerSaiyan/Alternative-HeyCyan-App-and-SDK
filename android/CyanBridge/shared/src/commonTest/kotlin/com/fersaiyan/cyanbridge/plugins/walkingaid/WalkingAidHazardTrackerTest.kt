package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.HazardMotionState
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WalkingAidHazardTrackerTest {

    @Test
    fun keepsStableIdAcrossFrames() {
        val tracker = WalkingAidHazardTracker()
        val first = tracker.update(
            listOf(detection(NormalizedBox(0.35f, 0.2f, 0.55f, 0.6f))),
            capturedAtMs = 1_000L,
        ).objects.single()
        val second = tracker.update(
            listOf(detection(NormalizedBox(0.37f, 0.2f, 0.57f, 0.6f))),
            capturedAtMs = 5_000L,
        ).objects.single()

        assertEquals(first.trackId, second.trackId)
        assertEquals(HazardMotionState.PERSISTENT, second.motionState)
    }

    @Test
    fun estimatesApproachAndTimeToCollisionUsingElapsedTime() {
        val tracker = WalkingAidHazardTracker()
        tracker.update(
            listOf(detection(NormalizedBox(0.40f, 0.35f, 0.60f, 0.65f))),
            capturedAtMs = 1_000L,
        )

        val approaching = tracker.update(
            listOf(detection(NormalizedBox(0.35f, 0.25f, 0.65f, 0.75f))),
            capturedAtMs = 3_000L,
        ).objects.single()

        assertEquals(HazardMotionState.APPROACHING, approaching.motionState)
        assertTrue(approaching.approaching)
        assertNotNull(approaching.timeToCollisionSeconds)
        assertTrue(requireNotNull(approaching.timeToCollisionSeconds) in 1f..10f)
    }

    @Test
    fun cameraTranslationCompensationPreservesTrack() {
        val tracker = WalkingAidHazardTracker()
        val first = tracker.update(
            listOf(detection(NormalizedBox(0.10f, 0.30f, 0.20f, 0.60f))),
            capturedAtMs = 1_000L,
        ).objects.single()

        val shifted = tracker.update(
            detections = listOf(detection(NormalizedBox(0.45f, 0.30f, 0.55f, 0.60f))),
            capturedAtMs = 3_000L,
            cameraMotion = CameraMotionEstimate(deltaXNormalized = 0.35f, confidence = 1f),
        ).objects.single()

        assertEquals(first.trackId, shifted.trackId)
    }

    @Test
    fun reportsTrackClearedAfterConfiguredMisses() {
        val tracker = WalkingAidHazardTracker(maxMissedFrames = 1)
        val trackId = tracker.update(
            listOf(detection(NormalizedBox(0.35f, 0.2f, 0.55f, 0.6f))),
            capturedAtMs = 1_000L,
        ).objects.single().trackId

        assertTrue(tracker.update(emptyList(), capturedAtMs = 2_000L).clearedTrackIds.isEmpty())
        assertEquals(listOf(trackId), tracker.update(emptyList(), capturedAtMs = 3_000L).clearedTrackIds)
    }

    @Test
    fun appliesTheWholeMeasuredCameraShift() {
        // A static pole while the head turns: the image moves 0.6 frame widths, measured at confidence 0.4. Scaling the
        // shift by confidence (the old code) predicted the pole 0.36 away and started a new track.
        val tracker = WalkingAidHazardTracker()
        val first = tracker.update(listOf(detection(NormalizedBox(0.10f, 0.30f, 0.14f, 0.70f))), capturedAtMs = 1_000L).objects.single()
        val second = tracker.update(
            detections = listOf(detection(NormalizedBox(0.70f, 0.30f, 0.74f, 0.70f))),
            capturedAtMs = 1_500L,
            cameraMotion = CameraMotionEstimate(deltaXNormalized = 0.6f, confidence = 0.4f),
        ).objects.single()

        assertEquals(first.trackId, second.trackId)
    }

    @Test
    fun boxJitterAtHighFrameRatesIsNotAnApproach() {
        // A person standing still, box height wobbling +-2 % frame to frame, seen at 20 frames/s for 4 s. Per-frame
        // smoothing divided that wobble by 50 ms (0.8/s, eight times the threshold); growth is now measured over at
        // least 0.45 s and smoothed per second.
        val tracker = WalkingAidHazardTracker()
        var flagged = 0
        for (i in 0 until 80) {
            val s = if (i % 2 == 0) 1.02f else 0.98f
            val box = NormalizedBox(0.45f, 0.5f - 0.2f * s, 0.55f, 0.5f + 0.2f * s)
            val obj = tracker.update(listOf(detection(box)), capturedAtMs = 1_000L + i * 50L).objects.single()
            if (obj.approaching) flagged++
        }
        assertEquals(0, flagged)
    }

    @Test
    fun steadyApproachIsStillFlaggedAtHighFrameRates() {
        // Box side growing 30 % per second (TTC ~3.8 s), 20 frames/s.
        val tracker = WalkingAidHazardTracker()
        var last: DetectedObject? = null
        for (i in 0 until 40) {
            val s = kotlin.math.exp(0.26f * i * 0.05f)
            val box = NormalizedBox(0.5f - 0.05f * s, 0.5f - 0.1f * s, 0.5f + 0.05f * s, 0.5f + 0.1f * s)
            last = tracker.update(listOf(detection(box)), capturedAtMs = 1_000L + i * 50L).objects.single()
        }
        assertTrue(requireNotNull(last).approaching)
        assertTrue(requireNotNull(last.timeToCollisionSeconds) in 2f..6f)
    }

    @Test
    fun boxesGrowingDuringAFastHeadTurnAreNotApproaching() {
        // Parked cars sliding into view while the head turns: each box grows a lot between frames.
        val tracker = WalkingAidHazardTracker()
        val turn = CameraMotionEstimate(deltaXNormalized = -0.25f, confidence = 0.5f)
        tracker.update(listOf(detection(NormalizedBox(0.70f, 0.30f, 0.90f, 0.60f))), capturedAtMs = 1_000L)
        val turning = tracker.update(listOf(detection(NormalizedBox(0.35f, 0.20f, 0.75f, 0.80f))), 1_600L, turn).objects.single()
        assertFalse(turning.approaching)
        // Once the head is still, the same box size is not an approach either.
        val still = tracker.update(listOf(detection(NormalizedBox(0.35f, 0.20f, 0.75f, 0.80f))), 2_200L).objects.single()
        assertFalse(still.approaching)
    }

    private fun detection(box: NormalizedBox): DetectedObject = DetectedObject(
        label = "person",
        confidence = 0.9f,
        boundingBox = box,
        position = "center",
    )

}
