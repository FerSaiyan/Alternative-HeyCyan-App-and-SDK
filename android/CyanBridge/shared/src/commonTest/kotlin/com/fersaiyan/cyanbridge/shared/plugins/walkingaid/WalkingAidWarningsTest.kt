package com.fersaiyan.cyanbridge.shared.plugins.walkingaid

import com.fersaiyan.cyanbridge.shared.vision.Detection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WalkingAidWarningsTest {
    private val person = 0
    private val cup = 41

    private fun box(classId: Int, left: Float, top: Float, right: Float, bottom: Float) =
        Detection(classId, 0.9f, left * 100, top * 100, right * 100, bottom * 100)

    @Test
    fun largeCriticalObjectAheadIsAnObstacleWithCooldown() {
        val warnings = WalkingAidWarnings()
        val objects = warnings.objects(listOf(box(person, 0.35f, 0.1f, 0.65f, 0.9f)), 100, 100, nowMs = 0)
        assertEquals(WalkingAidWarning("obstacle", "person", "center", 0.5f), warnings.evaluate(objects, 0))
        assertNull(warnings.evaluate(objects, 3_000))
        assertEquals("obstacle", warnings.evaluate(objects, 6_000)?.kind)
    }

    @Test
    fun smallSideOrHarmlessObjectsAreQuiet() {
        val warnings = WalkingAidWarnings()
        val objects = warnings.objects(
            listOf(box(person, 0.0f, 0.1f, 0.3f, 0.9f), box(cup, 0.4f, 0.4f, 0.6f, 0.9f), box(person, 0.45f, 0.4f, 0.55f, 0.6f)),
            100, 100, nowMs = 0,
        )
        assertNull(warnings.evaluate(objects, 0))
    }

    @Test
    fun anObjectThatGrowsAheadIsApproaching() {
        val warnings = WalkingAidWarnings()
        warnings.objects(listOf(box(person, 0.45f, 0.4f, 0.55f, 0.6f)), 100, 100, nowMs = 0)
        val closer = warnings.objects(listOf(box(person, 0.43f, 0.35f, 0.57f, 0.65f)), 100, 100, nowMs = 2_000)
        assertEquals(true, closer.single().approaching)
        assertEquals("approaching", warnings.evaluate(closer, 2_000)?.kind)
        // Frames too far apart are not compared.
        val late = WalkingAidWarnings()
        late.objects(listOf(box(person, 0.45f, 0.4f, 0.55f, 0.6f)), 100, 100, nowMs = 0)
        assertEquals(false, late.objects(listOf(box(person, 0.43f, 0.35f, 0.57f, 0.65f)), 100, 100, nowMs = 9_000).single().approaching)
    }

    @Test
    fun clockHoursFollowAndroid() {
        assertEquals(12, WalkingAidWarnings.clockHour(0.5f))
        assertEquals(3, WalkingAidWarnings.clockHour(1f, fovDegrees = 180f))
        assertEquals(10, WalkingAidWarnings.clockHour(0.1f, fovDegrees = 180f))
    }
}
