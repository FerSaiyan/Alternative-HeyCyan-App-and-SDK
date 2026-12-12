package com.fersaiyan.cyanbridge.ui.chat

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** 2.6.0 ANR: stop() joined the capture thread on Main for up to 1.2 s. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = android.app.Application::class)
class ChatVoiceNoteRecorderTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun stopSuspendsUntilTheFileIsFinishedWithoutBlockingTheCallersThread() = runBlocking {
        val recorder = ChatVoiceNoteRecorder(context)
        val file = File(chatAttachmentDir(context), "voice_test.wav").apply { delete() }
        val captured = CompletableDeferred<Unit>()
        recorder.attachCaptureForTest(file.path, captured)

        val stopped = async { recorder.stop(keep = true) }
        // runBlocking's one thread stands in for Main: other work runs while stop waits for the capture thread.
        var otherWorkRan = false
        launch { otherWorkRan = true }
        repeat(3) { yield() }
        assertTrue(otherWorkRan)
        assertFalse(stopped.isCompleted)

        file.writeBytes(ByteArray(44 + 320)) // the capture thread finishes the WAV, then signals
        captured.complete(Unit)
        assertEquals(file.path, stopped.await())
    }
}
