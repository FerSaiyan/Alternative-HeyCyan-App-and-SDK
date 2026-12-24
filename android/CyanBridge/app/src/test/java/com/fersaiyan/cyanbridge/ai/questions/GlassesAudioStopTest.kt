package com.fersaiyan.cyanbridge.ai.questions

import com.fersaiyan.cyanbridge.glasses.BackgroundGlassesCommandPermit
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GlassesAudioStopTest {
    private var answer: (() -> Unit)? = null

    private fun permit(): BackgroundGlassesCommandPermit? =
        GlassesSessionCoordinator.tryAcquireBackgroundCommand(DeviceClass.HEY_CYAN)

    @Test
    fun theCueWaitsForTheGlassesOwnSoundOnlyWhenTheyStartedTheQuestion() = runTest {
        val stop = GlassesAudioStop(acquire = { permit() }, command = { answer = it }, now = { currentTime })

        // From the dashboard: at once.
        stop.awaitQuiet()
        assertEquals(0L, currentTime)

        // Their button: the glasses answer early, their sound goes on.
        stop.onGlassesWoke()
        stop.send("wake")
        launch { advanceAnswer(200) }
        stop.awaitQuiet()
        assertEquals(1_000L, currentTime)
        // One question waits once.
        stop.awaitQuiet()
        assertEquals(1_000L, currentTime)

        // They answer after their sound: the question waits for the answer.
        advanceTimeBy(5_000)
        val pressed = currentTime
        stop.onGlassesWoke()
        stop.send("wake")
        launch { advanceAnswer(1_200) }
        stop.awaitQuiet()
        assertEquals(1_500L, currentTime - pressed)
    }

    private suspend fun advanceAnswer(afterMs: Long) {
        kotlinx.coroutines.delay(afterMs)
        answer!!()
    }
}
