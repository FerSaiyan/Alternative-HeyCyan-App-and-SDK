package com.fersaiyan.cyanbridge.shared.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuestionLatencyTrackerTest {
    private var now = 0L
    private val lines = mutableListOf<String>()
    private val tracker = QuestionLatencyTracker({ now }) { lines += it }

    @Test
    fun oneLineWithEveryStageFromThePress() {
        tracker.begin("wake", at = 1_000)
        tracker.describe("AUDIO_PRO", "pro:google/gemini-3.7-flash")
        now = 2_200; tracker.mark(QuestionLatencyStage.LISTENING)
        now = 5_000; tracker.mark(QuestionLatencyStage.RECORDING_END)
        tracker.route("ANSWER")
        now = 7_500; tracker.mark(QuestionLatencyStage.FIRST_TOKEN)
        tracker.answerChunkQueued("Canberra is the capital.")
        now = 7_600; tracker.utteranceStarted("Um momento.")
        now = 7_900; tracker.utteranceStarted("Canberra is the capital.")
        now = 9_000
        val line = tracker.finish("answered")!!

        // Each stage is logged when it happens, then the turn's line last.
        assertEquals(
            listOf(
                "Step #1 +1200 ms (+1200 ms): listening",
                "Step #1 +4000 ms (+2800 ms): recording end",
                "Step #1 +6500 ms (+2500 ms): first token",
                "Step #1 +6900 ms (+400 ms): first spoken chunk",
                line,
            ),
            lines,
        )
        assertTrue(line.endsWith("timeline listening +1200 → recording end +4000 → first token +6500 → first spoken chunk +6900"), line)
        listOf(
            "Latency #1 path=AUDIO_PRO brain=pro:google/gemini-3.7-flash trigger=wake route=ANSWER outcome=answered",
            "listening +1200 ms", "recording end +4000 ms", "first token +6500 ms", "first spoken chunk +6900 ms",
            "recording end→first token 2500 ms", "first token→first spoken chunk 400 ms", "press→first spoken chunk 6900 ms",
            "total 8000 ms",
        ).forEach { assertTrue(it in line, "$it\nin $line") }
    }

    @Test
    fun theFirstMarkWinsAndMissingStagesShowADash() {
        tracker.begin("app", at = 0)
        now = 100; tracker.mark(QuestionLatencyStage.FIRST_TOKEN)
        now = 900; tracker.mark(QuestionLatencyStage.FIRST_TOKEN)
        val line = tracker.finish("failed")!!
        assertTrue("first token +100 ms" in line)
        assertTrue("first spoken chunk -" in line)
        assertTrue("press→first spoken chunk -" in line)
    }

    @Test
    fun withoutABegunTurnNothingIsLogged() {
        tracker.mark(QuestionLatencyStage.FIRST_TOKEN)
        tracker.utteranceStarted("x")
        assertNull(tracker.finish("done"))
        assertTrue(lines.isEmpty())
    }

    @Test
    fun ensureBegunKeepsTheWakeTime() {
        tracker.begin("wake", at = 10)
        now = 500
        tracker.ensureBegun("app")
        val line = tracker.finish("done")!!
        assertTrue("trigger=wake" in line)
        assertTrue("total 490 ms" in line)
    }

    @Test
    fun stepsKeepRepeatsInTheTimeline() {
        tracker.begin("wake", at = 0)
        now = 300; tracker.step("photo requested")
        now = 10_300; tracker.step("photo NOT delivered, asking again")
        now = 10_400; tracker.step("photo requested")
        tracker.step("ignored? no: a repeat is kept")
        val line = tracker.finish("done")!!
        assertEquals("Step #1 +10300 ms (+10000 ms): photo NOT delivered, asking again", lines[1])
        assertTrue("photo requested +300 → photo NOT delivered, asking again +10300 → photo requested +10400" in line, line)
    }

    @Test
    fun stepsOutsideATurnAreIgnored() {
        tracker.step("stray")
        assertTrue(lines.isEmpty())
    }
}
