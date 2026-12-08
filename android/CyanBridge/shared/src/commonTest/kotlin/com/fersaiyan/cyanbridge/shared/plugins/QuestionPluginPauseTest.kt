package com.fersaiyan.cyanbridge.shared.plugins

import com.fersaiyan.cyanbridge.shared.plugins.QuestionPluginPause.Action.Pause
import com.fersaiyan.cyanbridge.shared.plugins.QuestionPluginPause.Action.Resume
import com.fersaiyan.cyanbridge.shared.plugins.QuestionPluginPause.Companion.ANSWER
import com.fersaiyan.cyanbridge.shared.plugins.QuestionPluginPause.Companion.QUESTION
import com.fersaiyan.cyanbridge.shared.plugins.QuestionPluginPause.PluginState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Owner 2026-12-08: listening plugins pause during a glasses question and resume on their own after it. */
class QuestionPluginPauseTest {
    private val settle = QuestionPluginPause.SETTLE_MS
    private val captions = "captions"
    private val translator = "translator"

    private fun pause() = QuestionPluginPause()

    @Test
    fun aQuestionPausesEveryRunningPluginAndResumesThemAfterTheSettleTime() {
        val p = pause()
        assertTrue(p.started(captions))
        assertTrue(p.started(translator))
        assertFalse(p.isPaused)
        assertEquals(listOf(Pause(captions), Pause(translator)), p.acquire(QUESTION, 1_000))
        assertTrue(p.isPaused)
        assertEquals(PluginState.PAUSED, p.state(captions))
        // The question ends: nothing yet, then both resume once the settle time is over.
        assertEquals(emptyList(), p.release(QUESTION, 5_000))
        assertTrue(p.isPaused)
        assertEquals(5_000 + settle, p.nextDeadlineMs())
        assertEquals(emptyList(), p.tick(5_000 + settle - 1))
        assertEquals(listOf(Resume(captions), Resume(translator)), p.tick(5_000 + settle))
        assertFalse(p.isPaused)
        assertEquals(PluginState.RUNNING, p.state(captions))
        assertNull(p.nextDeadlineMs())
    }

    @Test
    fun theAnswerAndItsSpeechKeepThePluginsPausedAfterTheQuestionEnds() {
        val p = pause()
        p.started(captions)
        p.acquire(QUESTION, 0)
        p.acquire(ANSWER, 2_000)
        p.acquire(QuestionPluginPause.speechKey("utt_1"), 2_000)
        // The flow called its end before the answer finished playing (an error spoken without waiting).
        p.release(QUESTION, 3_000)
        assertEquals(emptyList(), p.tick(3_000 + settle))
        p.release(ANSWER, 6_000)
        assertEquals(emptyList(), p.tick(6_000 + settle))
        p.release(QuestionPluginPause.speechKey("utt_1"), 7_000)
        assertEquals(listOf(Resume(captions)), p.tick(7_000 + settle))
    }

    @Test
    fun theFollowUpWindowKeepsThemPausedAndAFollowUpQuestionContinuesThePause() {
        val p = pause()
        p.started(translator)
        p.acquire(QUESTION, 0)
        // Image question: the answer is spoken, the flow ends, and 0.5 s later the follow-up window opens.
        p.release(QUESTION, 4_000)
        assertEquals(emptyList(), p.acquire(QuestionPluginPause.followUpKey(1), 4_500))
        assertEquals(emptyList(), p.tick(4_000 + settle))
        assertTrue(p.isPaused)
        // The wearer asks again: the follow-up question holds before the window closes; no resume in between.
        assertEquals(emptyList(), p.acquire(QUESTION, 7_000))
        assertEquals(emptyList(), p.release(QuestionPluginPause.followUpKey(1), 7_100))
        assertEquals(emptyList(), p.tick(7_100 + settle))
        p.release(QUESTION, 12_000)
        assertEquals(listOf(Resume(translator)), p.tick(12_000 + settle))
    }

    @Test
    fun theFollowUpWindowClosingWithoutSpeechResumes() {
        val p = pause()
        p.started(captions)
        p.acquire(QUESTION, 0)
        p.release(QUESTION, 4_000)
        p.acquire(QuestionPluginPause.followUpKey(2), 4_500)
        p.release(QuestionPluginPause.followUpKey(2), 9_500)
        assertEquals(listOf(Resume(captions)), p.tick(9_500 + settle))
    }

    @Test
    fun aNewQuestionDuringTheSettleTimeCancelsTheResume() {
        val p = pause()
        p.started(captions)
        p.acquire(QUESTION, 0)
        p.release(QUESTION, 1_000)
        assertEquals(emptyList(), p.acquire(QUESTION, 1_200))
        assertEquals(emptyList(), p.tick(1_000 + settle))
        assertEquals(PluginState.PAUSED, p.state(captions))
        p.release(QUESTION, 3_000)
        assertEquals(listOf(Resume(captions)), p.tick(3_000 + settle))
    }

    @Test
    fun aPluginStoppedWhilePausedNeverComesBack() {
        val p = pause()
        p.started(captions)
        p.started(translator)
        p.acquire(QUESTION, 0)
        // "[captions] stop" during the question, or the notification's Stop.
        p.stopped(captions)
        assertEquals(PluginState.STOPPED, p.state(captions))
        p.release(QUESTION, 1_000)
        assertEquals(listOf(Resume(translator)), p.tick(1_000 + settle))
        assertEquals(PluginState.STOPPED, p.state(captions))
    }

    @Test
    fun aPluginStartedDuringTheQuestionStartsPausedAndResumesWithTheOthers() {
        val p = pause()
        p.acquire(QUESTION, 0)
        // "[captions] start" is acted on inside the question.
        assertFalse(p.started(captions))
        assertEquals(PluginState.PAUSED, p.state(captions))
        p.release(QUESTION, 2_000)
        assertFalse(p.started(captions), "still paused during the settle time")
        assertEquals(listOf(Resume(captions)), p.tick(2_000 + settle))
        assertTrue(p.started(captions), "starting a running plugin again changes nothing")
    }

    @Test
    fun aPluginStartedAndStoppedInsideOneQuestionIsNeverStarted() {
        val p = pause()
        p.acquire(QUESTION, 0)
        p.started(captions)
        p.stopped(captions)
        p.release(QUESTION, 1_000)
        assertEquals(emptyList(), p.tick(1_000 + settle))
        assertEquals(PluginState.STOPPED, p.state(captions))
    }

    @Test
    fun pluginsThatWereNotRunningAreNotStarted() {
        val p = pause()
        p.started(captions)
        p.stopped(captions)
        p.acquire(QUESTION, 0)
        p.release(QUESTION, 1_000)
        assertEquals(emptyList(), p.tick(1_000 + settle))
        assertEquals(PluginState.STOPPED, p.state(captions))
        assertEquals(PluginState.STOPPED, p.state(translator))
    }

    @Test
    fun aQuestionWithoutPluginsStillGatesTurnsUntilItEnds() {
        val p = pause()
        p.acquire(QUESTION, 0)
        assertTrue(p.isPaused)
        p.release(QUESTION, 1_000)
        assertTrue(p.isPaused)
        assertEquals(emptyList(), p.tick(1_000 + settle))
        assertFalse(p.isPaused)
    }

    @Test
    fun acquiringAgainRefreshesAndReleasingTwiceOrUnknownKeysDoesNothing() {
        val p = pause()
        p.started(captions)
        assertEquals(listOf(Pause(captions)), p.acquire(QUESTION, 0))
        assertEquals(emptyList(), p.acquire(QUESTION, 100), "already paused")
        assertEquals(emptyList(), p.release("unknown", 200))
        assertEquals(emptyList(), p.release(QUESTION, 300))
        assertEquals(emptyList(), p.release(QUESTION, 400))
        assertEquals(listOf(Resume(captions)), p.tick(300 + settle))
        assertEquals(emptyList(), p.tick(300 + 2 * settle))
    }

    @Test
    fun withoutSettleTimeTheReleaseResumesAtOnce() {
        val p = QuestionPluginPause(settleMs = 0)
        p.started(captions)
        p.acquire(QUESTION, 0)
        assertEquals(listOf(Resume(captions)), p.release(QUESTION, 10))
    }

    @Test
    fun aLostEndSignalStopsCountingAfterTheMaximumHold() {
        val p = pause()
        p.started(captions)
        p.acquire(QUESTION, 0)
        p.acquire(QuestionPluginPause.speechKey("lost"), 1_000)
        assertEquals(QuestionPluginPause.MAX_HOLD_MS, p.nextDeadlineMs())
        p.release(QUESTION, 2_000)
        assertEquals(emptyList(), p.tick(2_000 + settle), "the utterance still holds")
        assertEquals(listOf(Resume(captions)), p.tick(1_000 + QuestionPluginPause.MAX_HOLD_MS))
        assertFalse(p.isPaused)
    }

    @Test
    fun aLongQuestionRefreshesItsHoldAndARefreshAfterTheEndDoesNotPauseAgain() {
        val p = pause()
        p.started(captions)
        p.acquire(QUESTION, 0)
        // A follow-up recording 2.5 minutes in: the hold counts from there.
        p.refresh(QUESTION, 150_000)
        assertEquals(emptyList(), p.tick(QuestionPluginPause.MAX_HOLD_MS))
        assertTrue(p.isPaused)
        p.release(QUESTION, 200_000)
        // A late refresh (a recording that is not part of a question) holds nothing.
        p.refresh(QUESTION, 200_100)
        assertEquals(listOf(Resume(captions)), p.tick(200_000 + settle))
    }

    @Test
    fun startStopRacesAroundTheResume() {
        val p = pause()
        p.started(captions)
        p.acquire(QUESTION, 0)
        p.release(QUESTION, 1_000)
        // Stopped and started again during the settle time: one paused plugin, resumed once.
        p.stopped(captions)
        assertFalse(p.started(captions))
        assertEquals(listOf(Resume(captions)), p.tick(1_000 + settle))
        // Stopped right after the resume: the next question finds nothing to pause.
        p.stopped(captions)
        assertEquals(emptyList(), p.acquire(QUESTION, 5_000))
        p.release(QUESTION, 6_000)
        assertEquals(emptyList(), p.tick(6_000 + settle))
    }
}
