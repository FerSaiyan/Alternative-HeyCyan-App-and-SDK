package com.fersaiyan.cyanbridge.plugins

import com.fersaiyan.cyanbridge.localmodels.session.LocalRequestTag
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Owner 2026-12-08: no plugin model turn starts while a glasses question holds the plugins; a running one is stopped
 * (its own request tag only) and runs again after the question, so the phrase is not lost.
 */
@RunWith(RobolectricTestRunner::class)
class PluginTurnsTest {
    private val paused = MutableStateFlow(false)
    private val cancelled = mutableListOf<String>()
    private val turns = PluginTurns("captions", paused, cancelLocal = { cancelled += it })

    @Test fun aTurnRunsAtOnceWhenNoQuestionHoldsThePlugins() = runTest {
        assertEquals("caption", turns.run { "caption" })
        assertTrue(cancelled.isEmpty())
    }

    @Test fun aTurnWaitsWhilePausedAndRunsAfterTheResume() = runTest {
        paused.value = true
        var started = false
        val result = async { turns.run { started = true; "caption" } }
        runCurrent()
        assertFalse("no turn starts while paused", started)
        paused.value = false
        assertEquals("caption", result.await())
        assertTrue(started)
    }

    @Test fun aPauseStopsTheRunningTurnByItsOwnTagAndItRunsAgainAfterTheResume() = runTest {
        val tags = mutableListOf<String?>()
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        val result = async {
            turns.run {
                tags += currentCoroutineContext()[LocalRequestTag]?.tag
                val gate = CompletableDeferred<Unit>().also { gates += it }
                gate.await()
                "translated"
            }
        }
        runCurrent()
        assertEquals(1, tags.size)
        // A glasses question starts while the model turn runs.
        paused.value = true
        runCurrent()
        assertEquals("the plugin's own local generation is stopped", listOf(tags[0]), cancelled)
        assertFalse(result.isCompleted)
        // After the question the same phrase is processed again, under a new tag.
        paused.value = false
        runCurrent()
        assertEquals(2, tags.size)
        assertTrue(tags[0] != tags[1])
        gates[1].complete(Unit)
        assertEquals("translated", result.await())
        assertEquals(1, cancelled.size)
    }

    @Test fun aTurnThatFailsOnItsOwnIsNotRunAgain() = runTest {
        var attempts = 0
        val failure = runCatching { turns.run<String> { attempts++; error("model failed") } }
        assertTrue(failure.exceptionOrNull() is IllegalStateException)
        assertEquals(1, attempts)
    }

    @Test fun aPluginStoppedWhileItsTurnWaitsNeverRunsIt() = runTest {
        paused.value = true
        var started = false
        val waiting = async { turns.run { started = true } }
        runCurrent()
        // The user stops the plugin during the question: its scope is cancelled.
        waiting.cancel()
        paused.value = false
        runCurrent()
        assertFalse(started)
        assertTrue(waiting.isCancelled)
    }

    @Test fun aResultWaitsForTheResumeBeforeItIsShown() = runTest {
        paused.value = true
        var shown = false
        val delivery = async { turns.awaitResumed(); shown = true }
        runCurrent()
        assertFalse(shown)
        paused.value = false
        delivery.await()
        assertTrue(shown)
    }
}
