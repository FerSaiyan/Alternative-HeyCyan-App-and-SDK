package com.fersaiyan.cyanbridge.plugins.visualdiary

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VisualDiaryTest {
    private val free = VisualDiaryConditions(connected = true, batteryPercent = 80, busy = false)
    private fun min(minutes: Int) = minutes * 60_000L

    @Test
    fun aPictureIsTakenOncePerIntervalAndNeverMadeUpForAfterASleep() {
        val schedule = VisualDiarySchedule(intervalMinutes = 15, startMs = 0)
        assertEquals(VisualDiaryStep.Wait(min(15)), schedule.next(0, free))
        assertEquals(VisualDiaryStep.Take, schedule.next(min(15), free))
        // Suspended for two hours: one picture, then the interval again.
        assertEquals(VisualDiaryStep.Take, schedule.next(min(135), free))
        assertEquals(VisualDiaryStep.Wait(min(15)), schedule.next(min(135), free))
    }

    @Test
    fun everythingElseGoesFirstAndThePictureWaits() {
        val schedule = VisualDiarySchedule(intervalMinutes = 5, startMs = 0)
        assertEquals(VisualDiaryStep.Paused(VisualDiaryPause.BUSY), schedule.next(min(5), free.copy(busy = true)))
        assertEquals(VisualDiaryStep.Paused(VisualDiaryPause.LOW_BATTERY), schedule.next(min(6), free.copy(batteryPercent = 20)))
        assertEquals(VisualDiaryStep.Paused(VisualDiaryPause.NOT_CONNECTED), schedule.next(min(7), free.copy(connected = false)))
        assertEquals(VisualDiaryStep.Take, schedule.next(min(8), free))
    }

    @Test
    fun theFactIsOneShortSentenceWithTheTimeOfThePicture() {
        assertEquals("A kitchen table.", VisualDiaryNotes.sentence("\n - A kitchen table.\nMore text"))
        assertNull(VisualDiaryNotes.sentence("  \n"))
        val fact = VisualDiaryNotes.fact("x".repeat(300), takenAtMs = 0)
        assertTrue(Regex("Glasses scene \\d\\d:\\d\\d: x{187}\\.\\.\\.").matches(fact), fact)
    }
}
