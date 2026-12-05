package com.fersaiyan.cyanbridge.hil

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetModels
import com.fersaiyan.cyanbridge.data.local.entity.CaptureSession
import com.fersaiyan.cyanbridge.plugins.meetingsparknotes.MeetingTranscriber
import com.fersaiyan.cyanbridge.ui.MyApplication
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Spark Meetings' transcription on a real phone (Device Run): a meeting recording through [MeetingTranscriber] with
 * speaker labels, as the app runs it (this phone's Parakeet build, the speaker model from the app's own download).
 * Arguments: pk_files ("|"-joined Parakeet files in /data/local/tmp, published names), mt_audio (an M4A in
 * /data/local/tmp), mt_seconds (its length). Writes <external files>/parakeet-eval/meeting.md and meeting.json.
 */
@RunWith(AndroidJUnit4::class)
class MeetingPipelineDeviceTest {
    @Test fun meetingOnDevice() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        val files = args.getString("pk_files").orEmpty().split('|').map(String::trim).filter(String::isNotEmpty)
        val audioPath = args.getString("mt_audio").orEmpty()
        assumeTrue("pass -e pk_files and -e mt_audio", files.isNotEmpty() && audioPath.isNotEmpty())
        fun copyIn(path: String, dst: File): File {
            dst.parentFile?.mkdirs()
            if (!dst.isFile || dst.length() == 0L) {
                android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("cat $path"))
                    .use { input -> dst.outputStream().use { input.copyTo(it, 1 shl 20) } }
            }
            check(dst.length() > 0L) { "could not stage $path" }
            return dst
        }
        // As the app does when a recording starts (MeetingTranscriber.prefetchSpeakerModel).
        com.fersaiyan.cyanbridge.ai.speaker.SpeakerModelDownloads.start(context, com.fersaiyan.cyanbridge.ai.speaker.SpeakerModels.DEFAULT)
        for (path in files) copyIn(path, File(File(context.filesDir, "parakeet"), File(path).name))
        val audio = copyIn(audioPath, File(File(context.filesDir, "meeting-test"), File(audioPath).name))
        ParakeetModels.clearFallback(context)

        val seconds = args.getString("mt_seconds")?.toLongOrNull() ?: 0L
        val now = System.currentTimeMillis()
        val draft = CaptureSession(
            startedAt = now - seconds * 1000, endedAt = now, durationSec = seconds, deviceClass = "TEST",
            captureSource = "PHONE_MIC", audioPath = audio.path, timerDurationSec = null, stopReason = "test", error = null,
        )
        val session = draft.copy(id = MyApplication.repository.insertCaptureSession(draft))
        val started = System.nanoTime()
        val result = MeetingTranscriber(context).transcribe(session, labelSpeakers = true, timestamps = true) { percent, detail ->
            println("MT_PROGRESS $percent $detail")
        }
        val ms = (System.nanoTime() - started) / 1_000_000
        val out = File(context.getExternalFilesDir(null), "parakeet-eval").apply { mkdirs() }
        File(out, "meeting.md").writeText(result.markdown)
        val summary = JSONObject().put("model", android.os.Build.MODEL).put("plan", ParakeetModels.plan(context).encoder.name)
            .put("audio_s", seconds).put("ms", ms).put("rtf", ms / (seconds * 1000.0)).put("engine", result.engine)
            .put("speakers", result.speakers).put("labelled", result.labelled).put("chars", result.plain.length)
        File(out, "meeting.json").writeText(summary.toString())
        println("MT_RESULT $summary")
        check(result.plain.isNotBlank()) { "empty transcript" }
    }
}
