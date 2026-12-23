package com.fersaiyan.cyanbridge.ai.questions

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantLaunchWatchTest {
    private class Phone(
        private val scope: TestScope,
        private val front: (ms: Long) -> Boolean,
        private val recording: (ms: Long) -> Set<Int> = { emptySet() },
        override val startsBlocked: Boolean = false,
        override val screenUsable: Boolean = true,
    ) : AssistantLaunchWatch.PhoneState {
        override val appInFront get() = front(scope.currentTime)
        override val recordings get() = recording(scope.currentTime)
    }

    @Test
    fun aRefusedStartThatOnlyCoversTheAppForAMomentDidNotOpen() = runTest {
        val phone = Phone(this, front = { it !in 100L..800L })
        assertEquals(false, AssistantLaunchWatch(phone).beforeStart().opened(countRecording = true))
    }

    @Test
    fun theAssistantStayingInFrontOrListeningOpened() = runTest {
        assertEquals(true, AssistantLaunchWatch(Phone(this, front = { it < 400L })).beforeStart().opened(countRecording = false))
        // Android's app chooser covers CyanBridge too.
        val chooserFrom = currentTime
        val chooser = Phone(this, front = { it - chooserFrom < 400L })
        assertEquals(false, AssistantLaunchWatch(chooser).beforeStart().opened(countRecording = true, countAway = false))
        // Not on the screen, another app was already recording: only a new recording counts.
        val from = currentTime
        val listening = Phone(this, front = { false }, recording = { if (it - from > 2_000L) setOf(7, 8) else setOf(7) })
        assertEquals(true, AssistantLaunchWatch(listening).beforeStart().opened(countRecording = true))
    }

    @Test
    fun aStartFromTheBackgroundThatNothingFollowsDidNotOpen() = runTest {
        val silent = Phone(this, front = { false }, recording = { setOf(7) })
        assertEquals(false, AssistantLaunchWatch(silent).beforeStart().opened(countRecording = true))
        // A shared photo starts no recording: from the background only Android's own block is certain.
        assertEquals(null, AssistantLaunchWatch(silent).beforeStart().opened(countRecording = false))
        val blocked = Phone(this, front = { false }, startsBlocked = true)
        assertEquals(false, AssistantLaunchWatch(blocked).beforeStart().opened(countRecording = false))
    }
}
