package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.platform.IosBackgroundExecution.TurnOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The background task of a glasses turn lasts until the turn's job ended (IosAppController.onGlassesAiVoice). */
@OptIn(ExperimentalCoroutinesApi::class)
class IosBackgroundExecutionTest {
    @Test
    fun holdsUntilTheTurnStartedAndStayedIdleForTheLinger() = runTest {
        // Busy from 1 s (BLE AI-mode release + 300 ms) to 20 s, then idle.
        val outcome = IosBackgroundExecution.awaitTurnFinished(
            isBusy = { currentTime in 1_000L until 20_000L },
            startTimeoutMs = 15_000L,
            lingerMs = 10_000L,
            maxMs = 180_000L,
            pollMs = 250L,
        )
        assertEquals(TurnOutcome.FINISHED, outcome)
        assertEquals(29_750L, currentTime) // 20 s + 10 s linger, polled every 250 ms
    }

    @Test
    fun aTurnThatStartsAgainDuringTheLingerIsCoveredToo() = runTest {
        // AI photo route: the request turn ends at 2 s, the photo turn runs from 6 s to 14 s.
        val outcome = IosBackgroundExecution.awaitTurnFinished(
            isBusy = { currentTime < 2_000L || currentTime in 6_000L until 14_000L },
            startTimeoutMs = 15_000L,
            lingerMs = 10_000L,
            maxMs = 180_000L,
            pollMs = 250L,
        )
        assertEquals(TurnOutcome.FINISHED, outcome)
        assertEquals(23_750L, currentTime)
    }

    @Test
    fun endsWhenNoTurnStarts() = runTest {
        val outcome = IosBackgroundExecution.awaitTurnFinished({ false }, 15_000L, 2_000L, 180_000L, 250L)
        assertEquals(TurnOutcome.NOT_STARTED, outcome)
        assertEquals(15_000L, currentTime)
    }

    @Test
    fun aStuckTurnEndsAtTheSafetyCap() = runTest {
        val outcome = IosBackgroundExecution.awaitTurnFinished({ true }, 15_000L, 2_000L, 180_000L, 250L)
        assertEquals(TurnOutcome.TIMED_OUT, outcome)
    }

    @Test
    fun audioSessionErrorsAreLoggedByTheirCodeNames() {
        assertEquals("!int", audioSessionErrorName(560557684L)) // cannotInterruptOthers
        assertEquals("!rec", audioSessionErrorName(561145187L)) // cannotStartRecording
        assertEquals("!pla", audioSessionErrorName(561015905L)) // cannotStartPlaying
        assertEquals("!pri", audioSessionErrorName(561017449L)) // insufficientPriority
        assertEquals("-50", audioSessionErrorName(-50L))
        assertEquals("0", audioSessionErrorName(0L))
    }
}
