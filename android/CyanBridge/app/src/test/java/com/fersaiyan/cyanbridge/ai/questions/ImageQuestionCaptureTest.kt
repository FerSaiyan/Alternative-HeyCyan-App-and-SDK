package com.fersaiyan.cyanbridge.ai.questions

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.ai.image.ImageQuestionSource
import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.assistant.QuestionProblem
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.ui.main.GlassesSessionGuard
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** HeyCyan wake word routed to "Image question": the wake's own stop command used to make the photo skip itself. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ImageQuestionCaptureTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val guard = GlassesSessionGuard(app, { GlassesFamilyProfiles.forClass(DeviceClass.HEY_CYAN) }, main)
    private val commands = CopyOnWriteArrayList<List<Int>>()
    private val told = CopyOnWriteArrayList<QuestionProblem>()
    private val cleared = CopyOnWriteArrayList<String>()
    @Volatile private var foregroundRunning = false

    private val stopAnswers = CopyOnWriteArrayList<() -> Unit>()
    private val audioStop = GlassesAudioStop(guard::acquireBackgroundGlassesCommand, { stopAnswers += it })

    private val capture = ImageQuestionCapture(
        env = object : QuestionEnvironment {
            override val appContext = app
            override val context = app
            override val host: GlassesQuestionHost? = null
            override val scope = main
            override fun runOnUiThread(block: () -> Unit) = block()
            override fun tellUser(problem: QuestionProblem, vararg args: Any, then: () -> Unit) {
                told += problem
                then()
            }
        },
        guard = guard,
        flow = {
            object : QuestionPhotoReceiver {
                override fun startParallelAudioQuestionIfEligible(offerSpokenQuestion: Boolean, settleMs: Long) = Unit
                override fun clearPendingVoiceImageQuestion(sourceTag: String) {
                    cleared += sourceTag
                }
                override fun onImageReadyForQuestion(imagePath: String, source: ImageQuestionSource, transferDurationMs: Long) = Unit
            }
        },
        foreground = object : QuestionForegroundWork {
            override fun prepareForLockScreen() = Unit
            override fun wakeScreen() = Unit
            override fun begin(status: String) {
                foregroundRunning = true
            }
            override fun finish() {
                foregroundRunning = false
            }
            override fun armLocalModelLoadCue() = Unit
        },
        awaitAudioStop = { audioStop.awaitAnswered() },
        camera = object : HeyCyanQuestionCamera {
            override val isConnected = true
            override suspend fun beforePhoto(context: Context) = Unit
            override fun control(command: ByteArray, onResponse: (Int, Int) -> Unit) {
                commands += command.map { it.toInt() }
            }
        },
    )

    @After
    fun clear() {
        main.cancel()
        GlassesSessionCoordinator.clearForDisconnectedDevice()
    }

    private fun wakeWithPhoto(tag: String = "heycyan_wake_word") {
        audioStop.send("heycyan wake-word route")
        capture.handleGlassesImageButtonPressed(triggerCapture = true, sourceTag = tag, offerSpokenQuestion = false)
    }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    private fun awaitCommands(count: Int) {
        val end = System.currentTimeMillis() + 5_000L
        while (commands.size < count && System.currentTimeMillis() < end) Thread.sleep(20L)
    }

    @Test
    fun `the photo starts once the glasses answered the stop command`() {
        wakeWithPhoto()
        idle(200L)
        assertTrue("no camera command while the stop is unanswered", commands.isEmpty())
        assertTrue(foregroundRunning)

        stopAnswers.single()()
        stopAnswers.single()()
        idle(400L)
        awaitCommands(2)
        assertEquals("vision mode, then one shutter", listOf(listOf(2, 1, 6, 4, 4), listOf(2, 1, 1)), commands.toList())
        assertTrue(told.isEmpty())
    }

    @Test
    fun `a stop command without an answer holds the photo back only for a moment`() {
        wakeWithPhoto()
        idle(2_000L)
        awaitCommands(2)
        assertEquals(2, commands.size)
        // The late answer must not free the camera's command slot.
        stopAnswers.single()()
        assertFalse(GlassesSessionCoordinator.canRunBackgroundCommand())
    }

    @Test
    fun `a second wake while the first waits takes one photo and keeps its notification`() {
        wakeWithPhoto()
        wakeWithPhoto()
        stopAnswers.single()()
        idle(400L)
        awaitCommands(2)
        Thread.sleep(400L)
        assertEquals(2, commands.size)
        assertTrue(foregroundRunning)
        assertTrue(cleared.isEmpty())
    }

    @Test
    fun `a photo that cannot start ends the question and says why`() {
        val other = GlassesSessionCoordinator.tryAcquireBackgroundCommand()!!
        capture.handleGlassesImageButtonPressed(triggerCapture = true, sourceTag = "voice_request", offerSpokenQuestion = false)
        idle(100L)
        assertEquals(listOf(QuestionProblem.GLASSES_BUSY), told.toList())
        assertEquals(listOf("voice_request"), cleared.toList())
        assertFalse(foregroundRunning)
        GlassesSessionCoordinator.releaseBackgroundCommand(other)

        val sync = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.MEDIA_SYNC)!!
        foregroundRunning = true
        capture.handleGlassesImageButtonPressed(triggerCapture = true, sourceTag = "voice_request", offerSpokenQuestion = false)
        idle(100L)
        assertFalse("the voice question handed its notification over", foregroundRunning)
        assertEquals(2, told.size)
        GlassesSessionCoordinator.release(sync)
    }

    @Test
    fun `a decide-once question keeps its own notification when the photo cannot start`() {
        GlassesSessionCoordinator.tryAcquireBackgroundCommand()!!
        capture.handleGlassesImageButtonPressed(true, ImageQuestionFlow.DECIDE_ONCE_PHOTO_TAG, offerSpokenQuestion = false)
        idle(100L)
        assertEquals(listOf(ImageQuestionFlow.DECIDE_ONCE_PHOTO_TAG), cleared.toList())
        assertTrue(told.isEmpty())
        assertTrue(foregroundRunning)
    }
}
