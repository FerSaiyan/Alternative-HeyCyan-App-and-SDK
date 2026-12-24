package com.fersaiyan.cyanbridge.shared.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class LiveVideoPauseDriverTest {
    @Test
    fun theVideoIsQuietFromTheLastWordToTheEndOfTheAnswer() = runTest {
        val log = mutableListOf<Boolean>()
        val driver = LiveVideoPauseDriver(this, { currentTime }) { if (log.lastOrNull() != it) log += it }
        driver.onState(LiveUiState(userSpeaking = true))
        driver.onPictureWanted()
        driver.onState(LiveUiState(userSpeaking = false))
        advanceTimeBy(1_000)
        assertEquals(listOf(false), log, "the turn's picture is still on its way")
        driver.onPictureDone()
        assertEquals(listOf(false, true), log)
        driver.onState(LiveUiState(modelSpeaking = true))
        advanceTimeBy(60_000)
        driver.onState(LiveUiState(modelSpeaking = false))
        assertEquals(listOf(false, true, false), log)

        // No answer: the video comes back by itself.
        driver.onState(LiveUiState(userSpeaking = true))
        driver.onState(LiveUiState(userSpeaking = false))
        advanceTimeBy(LiveVideoPause.END_OF_SPEECH_MS + 10)
        assertEquals(true, log.last())
        advanceTimeBy(LiveVideoPause.ANSWER_WAIT_MS + 10)
        assertEquals(false, log.last())

        // The user talks over the answer.
        driver.onState(LiveUiState(modelSpeaking = true))
        assertEquals(true, log.last())
        driver.onState(LiveUiState(modelSpeaking = true, userSpeaking = true))
        assertEquals(false, log.last())
        driver.end()
        driver.onState(LiveUiState(modelSpeaking = true))
        assertEquals(false, log.last())
    }
}
