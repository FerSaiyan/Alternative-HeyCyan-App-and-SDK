package com.fersaiyan.cyanbridge.plugins.meetingsparknotes

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.ai.router.MediaInferenceRoutingPolicy
import com.fersaiyan.cyanbridge.ai.transcription.TranscriptionStatus
import com.fersaiyan.cyanbridge.audio.MeetingCapturePrefs
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridge
import com.fersaiyan.cyanbridge.data.local.entity.CaptureSession
import com.fersaiyan.cyanbridge.data.local.entity.TranscriptionRecord
import com.fersaiyan.cyanbridge.integrations.knowledge.KnowledgeIntegrationPrefs
import com.fersaiyan.cyanbridge.integrations.knowledge.SafKnowledgeRepository
import com.fersaiyan.cyanbridge.privacy.PrivacyPrefs
import com.fersaiyan.cyanbridge.shared.display.DisplayContent
import com.fersaiyan.cyanbridge.shared.display.DisplayPriority
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.ui.MyApplication
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import com.fersaiyan.cyanbridge.ui.notes.NoteEditorDestination
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Spark Meetings: a meeting recording ([MeetingCaptureService][com.fersaiyan.cyanbridge.audio.MeetingCaptureService])
 * to one note in Notes: the summary (Spark's style, action items, participants, custom instructions) followed by the
 * full transcript, with speaker turns when they can be told apart ([MeetingTranscriber]). Runs when a recording stops
 * (Spark's "when a meeting ends" setting) or on request ("Summarize latest meeting", the glasses shortcut); jobs run one
 * at a time. A session that already has its note is only redone on request, and then the same note is updated.
 */
class MeetingNotesWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        MeetingSparkNotesNotificationHelper.ensureChannel(context)
        setForeground(createForegroundInfo("Preparing the meeting recording..."))
        val auto = inputData.getBoolean(KEY_AUTO, false)
        val requestedId = inputData.getLong(KEY_CAPTURE_SESSION_ID, 0L)

        if (requestedId <= 0L && MeetingCapturePrefs.getState(context).isRecording) {
            return failure("Stop the meeting recording before summarizing it")
        }
        val repository = MyApplication.repository
        val session = (if (requestedId > 0L) repository.getCaptureSessionById(requestedId) else repository.getLatestCaptureSession())
            ?: return failure("No meeting recording was found")
        val audioFile = File(session.audioPath)
        if (!audioFile.isFile || audioFile.length() == 0L) return failure("The meeting audio file is missing or empty")

        val priorNoteId = MeetingSparkNotesPreferences.getLastSavedNoteId(context)
            .takeIf { MeetingSparkNotesPreferences.getLastSummarizedSessionId(context) == session.id && it > 0L }
            ?.takeIf { MyApplication.notesRepository.getNoteById(it) != null }
        if (auto && priorNoteId != null) {
            Log.i(TAG, "Session ${session.id} already has note $priorNoteId")
            return Result.success(workDataOf(KEY_NOTE_ID to priorNoteId, KEY_DONE_SESSION_ID to session.id))
        }

        val labelSpeakers = MeetingSparkNotesPreferences.isLabelSpeakers(context)
        val timestamps = MeetingSparkNotesPreferences.isIncludeTimestamps(context)
        val storeTranscript = PrivacyPrefs.isTranscriptStorageEnabled(context)

        // 1. Transcript: the stored one for this session, else transcribe now.
        val stored = repository.getTranscriptionByCaptureSessionId(session.id)
            ?.takeIf { it.status == TranscriptionStatus.SUCCEEDED.name && !it.transcriptText.isNullOrBlank() }
        val transcript: MeetingTranscriber.Result = if (stored != null) {
            val markdown = stored.transcriptText!!.trim()
            val speakers = MeetingNoteMarkdown.speakerCount(markdown)
            MeetingTranscriber.Result(
                markdown = markdown,
                plain = MeetingNoteMarkdown.plainTranscript(markdown),
                speakers = speakers,
                labelled = speakers > 0,
                engine = stored.provider,
            )
        } else {
            val started = System.currentTimeMillis()
            val result = try {
                MeetingTranscriber(context).transcribe(session, labelSpeakers, timestamps) { percent, detail ->
                    showStatus("$detail ($percent%)", ongoing = true)
                }
            } catch (c: kotlin.coroutines.cancellation.CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Meeting transcription failed", t)
                // Media shows it on the recording, with a Retry.
                runCatching {
                    repository.upsertTranscription(
                        TranscriptionRecord(
                            captureSessionId = session.id,
                            status = TranscriptionStatus.FAILED.name,
                            provider = "meeting_notes",
                            language = null,
                            createdAt = started,
                            updatedAt = System.currentTimeMillis(),
                            progressPercent = 0,
                            error = t.message ?: t::class.simpleName,
                            transcriptText = null,
                        ),
                    )
                }
                return failure("Transcription failed: ${t.message}")
            }
            Log.i(
                TAG,
                "Session ${session.id}: ${session.durationSec} s transcribed by ${result.engine} in " +
                    "${(System.currentTimeMillis() - started) / 1000} s, ${result.speakers} speakers",
            )
            repository.upsertTranscription(
                TranscriptionRecord(
                    captureSessionId = session.id,
                    status = TranscriptionStatus.SUCCEEDED.name,
                    provider = result.engine,
                    language = null,
                    createdAt = started,
                    updatedAt = System.currentTimeMillis(),
                    progressPercent = 100,
                    error = null,
                    transcriptText = if (storeTranscript) result.markdown else null,
                ),
            )
            result
        }
        if (transcript.plain.isBlank()) return failure("No speech was found in the meeting recording")

        // 2. Summary (a failure still saves the transcript).
        showStatus("Writing the meeting notes...", ongoing = true)
        val route = MediaInferenceRoutingPolicy.resolve(context)
        val summary = runCatching {
            MeetingSummarizer.summarize(
                context = context,
                route = route,
                transcript = transcript.plain,
                options = MeetingSummarizer.Options(
                    style = MeetingSparkNotesPreferences.getSummaryStyle(context),
                    actionItems = MeetingSparkNotesPreferences.isIncludeActionItems(context),
                    participants = MeetingSparkNotesPreferences.isIncludeParticipants(context),
                    customPrompt = MeetingSparkNotesPreferences.getCustomPrompt(context),
                    labelledSpeakers = transcript.labelled,
                ),
                onProgress = { showStatus("$it...", ongoing = true) },
            )
        }.onFailure { Log.e(TAG, "Meeting summary failed", it) }.getOrNull()

        // 3. The note: summary, then the transcript.
        val created = session.startedAt
        val title = summary?.title ?: "Meeting ${SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(created))}"
        val body = MeetingNoteMarkdown.noteBody(
            summaryMarkdown = summary?.markdown,
            summaryError = if (summary == null) summaryUnavailableText(route) else null,
            transcriptMarkdown = if (storeTranscript) transcript.markdown else null,
            engine = transcript.engine,
            speakers = transcript.speakers,
            durationSec = session.durationSec,
        )
        val noteId = MyApplication.notesRepository.saveMeetingNote(
            id = priorNoteId,
            title = title,
            markdown = body,
            transcript = if (storeTranscript) transcript.plain else null,
            durationSec = session.durationSec,
            deviceClass = session.deviceClass,
            tagsCsv = "meeting,meeting-spark-notes",
        )
        MeetingSparkNotesPreferences.setLastSavedNote(context, session.id, noteId)

        val obsidian = mirrorToObsidian(title, MeetingNoteMarkdown.render(body, session.id, created), created, session.id)
        val where = when {
            obsidian.isFailure -> "Notes (Obsidian export failed)"
            obsidian.getOrNull() == true -> "Notes and Obsidian"
            else -> "Notes"
        }
        showStatus("Meeting notes saved in $where: $title", ongoing = false, noteId = noteId)
        GlassesBridge.display.show("meeting_notes", DisplayContent.Card(title, (summary?.markdown ?: transcript.plain).take(800)), DisplayPriority.ANSWER)
        return Result.success(
            Data.Builder()
                .putLong(KEY_NOTE_ID, noteId)
                .putLong(KEY_DONE_SESSION_ID, session.id)
                .putBoolean(KEY_OBSIDIAN_SAVED, obsidian.getOrNull() == true)
                .putBoolean(KEY_SUMMARIZED, summary != null)
                .build(),
        )
    }

    private fun summaryUnavailableText(route: AgentProviderType): String =
        if (route == AgentProviderType.LOCAL_AGENT) {
            "The on-device model could not write the summary. Check that a local model is installed and selected, " +
                "then use \"Summarize latest meeting\" in Spark Meetings."
        } else {
            "The summary could not be written (no connection to the AI service). Use \"Summarize latest meeting\" " +
                "in Spark Meetings to try again."
        }

    private fun mirrorToObsidian(title: String, markdown: String, createdAtMs: Long, sessionId: Long): kotlin.Result<Boolean> =
        runCatching {
            val vault = KnowledgeIntegrationPrefs.obsidianVault(applicationContext) ?: return@runCatching false
            val timestamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date(createdAtMs))
            SafKnowledgeRepository.saveObsidianNote(
                context = applicationContext,
                treeUri = vault.permissionTreeUri,
                rootDocumentId = vault.rootDocumentId,
                title = "$title - $timestamp - $sessionId",
                markdown = markdown,
            )
            true
        }

    private fun failure(message: String): Result {
        Log.e(TAG, message)
        showStatus(message, ongoing = false)
        return Result.failure(workDataOf(KEY_ERROR to message))
    }

    private fun createForegroundInfo(content: String): ForegroundInfo {
        val notification = buildNotification(content, ongoing = true, noteId = null)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(WORK_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(WORK_NOTIFICATION_ID, notification)
        }
    }

    private fun showStatus(content: String, ongoing: Boolean, noteId: Long? = null) {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (ongoing) {
            manager.notify(WORK_NOTIFICATION_ID, buildNotification(content, ongoing = true, noteId = null))
        } else {
            manager.notify(DONE_NOTIFICATION_ID, buildNotification(content, ongoing = false, noteId = noteId))
        }
    }

    private fun buildNotification(content: String, ongoing: Boolean, noteId: Long?): Notification {
        val open = if (noteId != null) {
            AppRoute.NOTE_EDITOR.intent(applicationContext).putExtra(NoteEditorDestination.EXTRA_NOTE_ID, noteId)
        } else {
            AppRoute.CHAT_LIST.intent(applicationContext)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val openIntent = PendingIntent.getActivity(
            applicationContext,
            (noteId ?: 0L).toInt(),
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(applicationContext, MeetingSparkNotesNotificationHelper.CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Spark Meetings")
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setContentIntent(openIntent)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(ongoing)
            .setOngoing(ongoing)
            .setCategory(if (ongoing) NotificationCompat.CATEGORY_PROGRESS else NotificationCompat.CATEGORY_STATUS)
        if (ongoing) {
            builder.addAction(0, "Cancel", WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))
        }
        return builder.build()
    }

    companion object {
        private const val TAG = "MeetingNotesWorker"
        private const val QUEUE = "meeting_spark_notes"
        private const val WORK_NOTIFICATION_ID = 77423
        private const val DONE_NOTIFICATION_ID = 77424

        /** Shorter recordings are left for an explicit request. */
        private const val MIN_AUTO_SECONDS = 20L

        const val KEY_NOTE_ID = "note_id"
        const val KEY_CAPTURE_SESSION_ID = "capture_session_id"
        /**
         * The session a job did. Not [KEY_CAPTURE_SESSION_ID]: jobs are appended to one queue, and WorkManager merges a
         * finished job's output into the next job's input, so the next recording's job would redo this session.
         */
        const val KEY_DONE_SESSION_ID = "done_capture_session_id"
        const val KEY_OBSIDIAN_SAVED = "obsidian_saved"
        const val KEY_SUMMARIZED = "summarized"
        const val KEY_AUTO = "auto"
        const val KEY_ERROR = "error"

        /**
         * Queues the notes for [captureSessionId] (0 = the latest recording). [auto]: started by a recording ending;
         * skipped when the session already has its note. Jobs run one after another.
         */
        fun enqueue(context: Context, captureSessionId: Long = 0L, auto: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<MeetingNotesWorker>()
                .setInputData(workDataOf(KEY_CAPTURE_SESSION_ID to captureSessionId, KEY_AUTO to auto))
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(QUEUE, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        /** Spark Meetings was switched off: drop queued jobs (and stop the one running). */
        fun cancelQueued(context: Context) {
            runCatching { WorkManager.getInstance(context.applicationContext).cancelUniqueWork(QUEUE) }
        }

        /** A recording just stopped: queue its notes when Spark Meetings is on and set to process meetings itself. */
        fun onRecordingSaved(context: Context, session: CaptureSession) {
            if (!MeetingSparkNotesPreferences.isEnabled(context) || !MeetingSparkNotesPreferences.isAutoProcess(context)) return
            if (session.id <= 0L || session.durationSec < MIN_AUTO_SECONDS) return
            enqueue(context, session.id, auto = true)
        }
    }
}

/** The note's Markdown and the stored transcript formats. */
internal object MeetingNoteMarkdown {
    private val TURN_HEADER = Regex("""^\*\*(.+?)\*\*(?: · [0-9:]+)?\s*$""")

    fun noteBody(
        summaryMarkdown: String?,
        summaryError: String?,
        transcriptMarkdown: String?,
        engine: String,
        speakers: Int,
        durationSec: Long,
    ): String = buildString {
        if (summaryMarkdown != null) {
            val s = summaryMarkdown.trim()
            if (!s.startsWith("## ")) append("## Summary\n\n")
            append(s)
        } else {
            append("## Summary\n\n_").append(summaryError.orEmpty()).append("_")
        }
        append("\n\n## Transcript\n\n")
        val details = listOfNotNull(
            durationText(durationSec).takeIf { durationSec > 0 },
            "$speakers speakers".takeIf { speakers > 1 },
            "transcribed by $engine",
        )
        append("_").append(details.joinToString(" · ")).append("_\n\n")
        append(transcriptMarkdown?.trim() ?: "_Not saved: transcript storage is off in Privacy settings._")
        append("\n")
    }

    /** "36 s" under a minute (rounding said "1 min" for a 36 s meeting), else whole minutes rounded. */
    fun durationText(durationSec: Long): String =
        if (durationSec < 60) "$durationSec s" else "${(durationSec + 30) / 60} min"

    /** "**Speaker 1** · 00:12\ntext" turns to "Speaker 1: text"; other text unchanged. */
    fun plainTranscript(markdown: String): String =
        markdown.split(Regex("\n\\s*\n")).joinToString("\n\n") { block ->
            val lines = block.trim().lines()
            val header = lines.firstOrNull()?.let { TURN_HEADER.matchEntire(it.trim()) }
            if (header != null && lines.size > 1) "${header.groupValues[1]}: ${lines.drop(1).joinToString(" ").trim()}" else block.trim()
        }

    fun speakerCount(markdown: String): Int =
        markdown.lines().mapNotNull { TURN_HEADER.matchEntire(it.trim())?.groupValues?.get(1) }.distinct().size

    /** The Obsidian copy: front matter + the note body. */
    fun render(summaryMarkdown: String, captureSessionId: Long, createdAtMs: Long): String {
        val created = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date(createdAtMs))
        return buildString {
            appendLine("---")
            appendLine("source: cyanbridge")
            appendLine("type: meeting-note")
            appendLine("capture_session_id: $captureSessionId")
            appendLine("created: \"$created\"")
            appendLine("tags: [meeting, meeting-spark-notes]")
            appendLine("---")
            appendLine()
            append(summaryMarkdown.trim())
            appendLine()
        }
    }
}
