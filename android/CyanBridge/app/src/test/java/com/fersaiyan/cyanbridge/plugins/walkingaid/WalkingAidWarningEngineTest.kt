package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.graphics.RectF
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectionResult
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WalkingAidWarningEngineTest {

    @Before
    fun setUp() {
        WalkingAidWarningEngine.reset()
    }

    @Test
    fun pluralWatchlistTermMatchesSingularCocoLabel() {
        val detection = DetectionResult(
            objects = listOf(
                DetectedObject(
                    label = "cat",
                    confidence = 0.9f,
                    boundingBox = RectF(0.25f, 0.2f, 0.75f, 0.8f),
                    position = "center",
                )
            )
        )

        val decision = WalkingAidWarningEngine.evaluate(
            detection,
            depth = null,
            focusDescription = "Please pay extra attention to cats",
        )

        assertTrue(decision.shouldWarn)
    }

    @Test
    fun misspelledWatchlistTermMatchesDetectedLabel() {
        val detection = DetectionResult(
            objects = listOf(
                DetectedObject(
                    label = "bicycle",
                    confidence = 0.9f,
                    boundingBox = RectF(0.05f, 0.2f, 0.2f, 0.45f),
                    position = "left",
                ),
            ),
        )

        val decision = WalkingAidWarningEngine.evaluate(
            detection,
            depth = null,
            focusDescription = "Please warn me about bicylces",
        )

        assertTrue(decision.shouldWarn)
    }

    @Test
    fun staleFrameNeverProducesWarningAndReportsAge() {
        val decision = WalkingAidWarningEngine.evaluate(
            detection = largePerson(trackId = 1L),
            depth = null,
            focusDescription = "",
            frameTimestampMs = 1_000L,
            nowMs = 8_000L,
        )

        assertFalse(decision.shouldWarn)
        assertTrue(decision.isStale)
        assertEquals(7_000L, decision.frameAgeMs)
    }

    @Test
    fun aHazardIsSaidOnceAndAgainOnlyWhenItIsNews() {
        fun warns(detection: DetectionResult, atMs: Long) =
            WalkingAidWarningEngine.evaluate(detection, null, "", frameTimestampMs = atMs, nowMs = atMs).shouldWarn

        assertTrue(warns(largePerson(trackId = 10L), 10_000L))
        // Still there, and found again under a new track id (sparse frames): the same news.
        assertFalse(warns(largePerson(trackId = 10L), 13_000L))
        assertFalse(warns(largePerson(trackId = 11L), 14_000L))
        // Clearly closer: said once more; closer still is not repeated again.
        assertTrue(warns(largePerson(trackId = 11L, scale = 1.5f), 16_000L))
        assertFalse(warns(largePerson(trackId = 11L, scale = 2.2f), 22_000L))
        // Another kind ahead is new.
        assertTrue(warns(largeBox("bicycle", trackId = 12L), 25_000L))
    }

    @Test
    fun anObstacleThatStartsComingAtTheWearerIsSaidOnceWithoutPingPong() {
        fun decide(detection: DetectionResult, atMs: Long) =
            WalkingAidWarningEngine.evaluate(detection, null, "", frameTimestampMs = atMs, nowMs = atMs)

        assertEquals("obstacle", decide(largePerson(trackId = 20L), 20_000L).kind)
        assertEquals("approaching", decide(largePerson(trackId = 20L, approaching = true), 23_000L).kind)
        // The approach flickers off and on again (sparse frames): neither "ahead" nor "approaching" is repeated.
        assertFalse(decide(largePerson(trackId = 20L), 24_000L).shouldWarn)
        assertFalse(decide(largePerson(trackId = 20L, approaching = true), 25_000L).shouldWarn)
    }

    @Test
    fun onlyAnApproachOnACollisionCourseIsAWarning() {
        fun approaching(box: RectF, velocityX: Float, ttc: Float, trackId: Long) = DetectionResult(listOf(
            DetectedObject("car", 0.9f, box, "center", approaching = true, trackId = trackId,
                timeToCollisionSeconds = ttc, velocityXPerSecond = velocityX),
        ))
        fun warns(detection: DetectionResult, atMs: Long) = WalkingAidWarningEngine.evaluate(
            detection, null, "", frameTimestampMs = atMs, nowMs = atMs, sceneDescribed = true,
        ).shouldWarn

        // Walking past a parked car: it grows, but drifts out of the path before it is reached.
        assertFalse(warns(approaching(RectF(0.50f, 0.50f, 0.72f, 0.75f), velocityX = 0.08f, ttc = 2f, trackId = 1L), 1_000L))
        // Far away and slow to close (a bus pulling in): not yet.
        assertFalse(warns(approaching(RectF(0.45f, 0.45f, 0.55f, 0.55f), velocityX = 0f, ttc = 2f, trackId = 2L), 2_000L))
        assertFalse(warns(approaching(RectF(0.35f, 0.30f, 0.65f, 0.80f), velocityX = 0f, ttc = 8f, trackId = 3L), 3_000L))
        // Near, closing fast and staying in the path.
        assertTrue(warns(approaching(RectF(0.38f, 0.40f, 0.60f, 0.80f), velocityX = -0.01f, ttc = 2f, trackId = 4L), 4_000L))
    }

    @Test
    fun withTheSceneDescribedBigThingsAheadAreLeftToTheDescriptionButPathObstaclesAreNot() {
        fun warns(detection: DetectionResult, atMs: Long) = WalkingAidWarningEngine.evaluate(
            detection, null, "", frameTimestampMs = atMs, nowMs = atMs, sceneDescribed = true,
        ).shouldWarn

        assertFalse(warns(largeBox("bus", trackId = 30L), 30_000L))
        assertTrue(warns(largeBox("bollard", trackId = 31L), 31_000L))
    }

    /** A person ahead, big in the frame ([scale] times the base box); approaching = near and closing fast. */
    private fun largePerson(trackId: Long, approaching: Boolean = false, scale: Float = 1f): DetectionResult {
        val halfWidth = 0.15f * scale
        val halfHeight = 0.3f * scale
        return DetectionResult(
            objects = listOf(
                DetectedObject(
                    label = "person",
                    confidence = 0.9f,
                    boundingBox = RectF(0.5f - halfWidth, 0.5f - halfHeight, 0.5f + halfWidth, 0.5f + halfHeight),
                    position = "center",
                    approaching = approaching,
                    trackId = trackId,
                    timeToCollisionSeconds = if (approaching) 2f else null,
                )
            )
        )
    }

    private fun largeBox(label: String, trackId: Long) = DetectionResult(
        objects = listOf(DetectedObject(label, 0.9f, RectF(0.3f, 0.2f, 0.7f, 0.8f), "center", trackId = trackId)),
    )
}
