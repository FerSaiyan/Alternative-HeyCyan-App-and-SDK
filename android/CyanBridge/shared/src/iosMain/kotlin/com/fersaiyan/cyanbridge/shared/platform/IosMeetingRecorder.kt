package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ai.ChatAiService
import com.fersaiyan.cyanbridge.shared.ai.ChatMessage
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.shared.analytics.UsageOutcome
import com.fersaiyan.cyanbridge.shared.notes.ChatSummarizationService
import com.fersaiyan.cyanbridge.shared.notes.SummarizationRequest
import com.fersaiyan.cyanbridge.shared.notes.SummaryMarkdownFormatter
import com.fersaiyan.cyanbridge.shared.persistence.NoteEntity
import com.fersaiyan.cyanbridge.shared.persistence.NotesRepository
import com.fersaiyan.cyanbridge.shared.recordings.MeetingRecordingUiState
import com.fersaiyan.cyanbridge.shared.recordings.RecordingDetails
import com.fersaiyan.cyanbridge.shared.recordings.RecordingItem
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs
import com.fersaiyan.cyanbridge.shared.transcription.IosMeetingTranscriber
import com.fersaiyan.cyanbridge.shared.transcription.IosParakeet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException
import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs
import com.fersaiyan.cyanbridge.shared.settings.CaptureSource
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import platform.AVFAudio.AVAudioPlayer
import platform.AVFAudio.AVAudioPlayerDelegateProtocol
import platform.AVFAudio.AVAudioRecorder
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionMediaServicesWereResetNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNUserNotificationCenter
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import platform.AVFoundation.AVURLAsset
import platform.CoreMedia.CMTimeGetSeconds
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSLocale
import platform.Foundation.NSURL
import platform.Foundation.timeIntervalSince1970
import platform.darwin.NSObject
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.getString

/**
 * Meeting capture for the iOS host (Android: MeetingCaptureService). Records AAC
 * from the glasses' Bluetooth mic when available; the audio background mode keeps
 * it running while the screen is locked, and it goes on by itself after a call.
 */
@OptIn(ExperimentalForeignApi::class)
class IosMeetingRecorder(
    private val chatAiService: ChatAiService,
    private val notesRepository: NotesRepository,
) : SharedRecordingsProvider {
    @Serializable
    private data class StoredRecording(
        val id: Long,
        val title: String,
        val fileName: String,
        val startedAt: Long,
        val durationSec: Long,
        val source: String,
        val transcript: String? = null,
        /** Transcribed, also when Settings ▸ Transcripts ▸ Store transcripts kept the text from being saved. */
        val transcribed: Boolean = false,
        /** Why the last transcription or summary failed (shown on the Media card with Retry), or null. */
        val error: String? = null,
        /** The note made from this recording (Media's "Open note"). */
        val noteId: String? = null,
        /** Set while transcribing; still set when the app is next opened means it was cut off. */
        val processing: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val preferences = createPlatformPreferences("cyanbridge_recordings")
    private val json = Json { ignoreUnknownKeys = true }
    private val directory get() = PlatformFilePaths.dataDirectory() + "/Meetings"

    private val _meetingState = MutableStateFlow(MeetingRecordingUiState())
    override val meetingState: StateFlow<MeetingRecordingUiState> = _meetingState.asStateFlow()
    private val _playingId = MutableStateFlow<Long?>(null)
    override val playingId: StateFlow<Long?> = _playingId.asStateFlow()
    private val _processingId = MutableStateFlow<Long?>(null)
    override val processingId: StateFlow<Long?> = _processingId.asStateFlow()
    private val _revision = MutableStateFlow(0)
    override val revision: StateFlow<Int> = _revision.asStateFlow()
    private val transcriber = IosMeetingTranscriber()
    /** One transcription at a time (meeting notes after a stop, or the Transcribe button). */
    private val processLock = Mutex()

    init {
        IosParakeet.checkLastOpen()
    }

    private var recorder: AVAudioRecorder? = null
    private var current: StoredRecording? = null
    private var timerJob: Job? = null
    private var player: AVAudioPlayer? = null
    private val playerDelegate = PlayerDelegate { _playingId.value = null }

    /** Starts capture; [durationSec] null means no automatic stop. Returns an error text or null. */
    suspend fun start(durationSec: Long?): String? {
        if (recorder != null) return null
        if (!IosChatPlatform.requestMicrophonePermission()) {
            UsageAnalytics.recorder?.record(UsageFeature.MEETING_NOTES, UsageOutcome.FAILURE, reason = "permission")
            return getString(Res.string.i18n_ios_meeting_mic_needed)
        }
        val source = IosChatPlatform.configureRecordingSession()
        NSFileManager.defaultManager.createDirectoryAtPath(directory, true, null, null)
        val startedAt = platformCurrentTimeMillis()
        val fileName = "meeting-$startedAt.m4a"
        val audioRecorder = AVAudioRecorder(
            uRL = NSURL.fileURLWithPath("$directory/$fileName"),
            settings = IosChatPlatform.aacRecordingSettings(),
            error = null,
        )
        if (!audioRecorder.record()) {
            if (!keepsAudio()) IosRecordingGuard.releaseAudio()
            UsageAnalytics.recorder?.record(UsageFeature.MEETING_NOTES, UsageOutcome.FAILURE, reason = "recorder")
            return getString(Res.string.i18n_ios_meeting_recorder_failed)
        }
        recorder = audioRecorder
        UsageAnalytics.recorder?.record(UsageFeature.MEETING_NOTES, UsageOutcome.SUCCESS)
        recordedSeconds = 0.0
        paused = false
        current = StoredRecording(
            id = startedAt,
            title = getString(Res.string.i18n_ios_meeting_title, formatDate(startedAt)),
            fileName = fileName,
            startedAt = startedAt,
            durationSec = 0,
            source = source,
        )
        showRecording(source)
        watchRecorder()
        timerJob?.cancel()
        if (durationSec != null && durationSec > 0) {
            timerJob = scope.launch {
                delay(durationSec * 1000L)
                stopMeetingCapture()
            }
        }
        return null
    }

    override fun stopMeetingCapture() {
        val audioRecorder = recorder ?: return
        noteRecordedTime(audioRecorder)
        audioRecorder.stop()
        recorder = null
        timerJob?.cancel()
        timerJob = null
        stopWatching()
        current?.let { recording ->
            // Pauses (a call) are not in the file.
            val elapsed = (platformCurrentTimeMillis() - recording.startedAt) / 1000L
            val duration = if (recordedSeconds > 0.0) recordedSeconds.toLong().coerceAtMost(elapsed) else elapsed
            save(load() + recording.copy(durationSec = duration))
        }
        current = null
        _meetingState.value = MeetingRecordingUiState()
        // An open call link keeps the glasses in "call" mode, where their buttons and wake word do nothing.
        if (!keepsAudio()) IosRecordingGuard.releaseAudio()
    }

    // ── Interruptions ──

    /** A question, Gemini Live or a listening plugin still needs the audio session when the recording stops. */
    var keepsAudio: () -> Boolean = { false }

    private var watchJob: Job? = null
    private var observers = emptyList<Any>()
    private var paused = false

    /** Length of the audio in the file so far (AVAudioRecorder only knows it while it records). */
    private var recordedSeconds = 0.0

    private fun noteRecordedTime(audioRecorder: AVAudioRecorder) {
        if (audioRecorder.isRecording()) recordedSeconds = maxOf(recordedSeconds, audioRecorder.currentTime)
    }

    private fun showRecording(source: String) {
        _meetingState.value = MeetingRecordingUiState(
            isRecording = true,
            sourceLabel = source,
            captureSource = if (IosChatPlatform.isGlassesMicrophoneLabel(source)) CaptureSource.BLUETOOTH_MIC else CaptureSource.PHONE_MIC,
        )
    }

    /**
     * iOS pauses the recorder for a call, Siri or another app and never starts it again by itself. The state then says
     * "paused", and the same file goes on as soon as iOS gives the microphone back: tried every [RETRY_MS], when the
     * interruption ends and when the app comes to the front.
     */
    private fun watchRecorder() {
        stopWatching()
        watchJob = scope.launch {
            while (true) {
                delay(if (paused) RETRY_MS else WATCH_MS)
                checkRecorder("the recorder stood still")
            }
        }
        val center = NSNotificationCenter.defaultCenter
        fun observe(name: String?, block: () -> Unit) =
            center.addObserverForName(name, `object` = null, queue = NSOperationQueue.mainQueue) { _ -> block() }
        observers = listOf(
            observe(AVAudioSessionInterruptionNotification) { scope.launch { checkRecorder("audio interruption") } },
            observe(UIApplicationDidBecomeActiveNotification) { scope.launch { checkRecorder("the app is in front") } },
            // The audio system restarted: this recorder cannot go on. What it wrote is kept.
            observe(AVAudioSessionMediaServicesWereResetNotification) {
                PlatformLogger.w(TAG, "Meeting recording ended: iOS restarted its audio services")
                stopMeetingCapture()
                scope.launch { AppDialogs.toast(getString(Res.string.i18n_ios_meeting_recorder_failed), long = true) }
            },
        )
    }

    private fun stopWatching() {
        watchJob?.cancel()
        watchJob = null
        observers.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        observers = emptyList()
        MeetingPausedNotification.remove()
    }

    private suspend fun checkRecorder(reason: String) {
        val audioRecorder = recorder ?: return
        if (audioRecorder.isRecording()) return noteRecordedTime(audioRecorder)
        if (!paused) {
            paused = true
            PlatformLogger.w(TAG, "Meeting recording paused after ${recordedSeconds.toLong()} s ($reason, ${IosBackgroundExecution.describe()})")
            DiagnosticEvents.warn(DiagnosticSubsystem.AUDIO, "meeting recording paused", mapOf("reason" to reason))
            val text = getString(Res.string.ios_meeting_paused)
            if (recorder !== audioRecorder) return
            _meetingState.value = MeetingRecordingUiState(isRecording = true, sourceLabel = text)
            if (IosBackgroundExecution.isInBackground) MeetingPausedNotification.show()
        }
        // A running question or Gemini Live has set the session up as it needs it: only try the recorder on it.
        val source = if (keepsAudio()) {
            IosChatPlatform.currentInputName().orEmpty()
        } else {
            IosChatPlatform.configureRecordingSession().also { if (!IosChatPlatform.isSessionActive) return }
        }
        if (!audioRecorder.record()) return
        paused = false
        PlatformLogger.i(TAG, "Meeting recording goes on ($reason)")
        MeetingPausedNotification.remove()
        showRecording(source)
    }

    override suspend fun recordings(): List<RecordingItem> {
        val interrupted = getString(Res.string.meeting_rec_interrupted)
        return load()
            .sortedByDescending { it.startedAt }
            .map { recording ->
                RecordingItem(
                    id = recording.id,
                    title = recording.title,
                    metadata = "",
                    stopReason = null,
                    durationSec = recording.durationSec,
                    // The microphone's name as iOS gives it ("iPhone Microphone", the glasses' name).
                    captureSource = recording.source,
                    deviceClass = "",
                    startedAt = recording.startedAt,
                    noteId = recording.noteId?.takeIf { notesRepository.getNote(it) != null },
                    transcriptionError = when {
                        recording.processing && _processingId.value != recording.id -> interrupted
                        else -> recording.error
                    },
                    transcribed = recording.transcript != null || recording.transcribed,
                )
            }
    }

    override fun togglePlayback(id: Long) {
        if (_playingId.value == id) {
            player?.stop()
            player = null
            _playingId.value = null
            return
        }
        val recording = load().firstOrNull { it.id == id } ?: return
        player?.stop()
        val audioPlayer = AVAudioPlayer(contentsOfURL = NSURL.fileURLWithPath(pathOf(recording)), error = null)
        audioPlayer.delegate = playerDelegate
        if (audioPlayer.play()) {
            player = audioPlayer
            _playingId.value = id
        }
    }

    /**
     * Transcribes recording [id] ([IosMeetingTranscriber]: Parakeet, Pro's speech-to-text or Apple's, with speaker
     * labels), summarizes it and saves the meeting note (also when the summary fails: then the note says why, with the
     * transcript). A failure is kept on the recording, so Media shows it with Retry, and thrown.
     */
    override suspend fun transcribe(id: Long, onProgress: (String) -> Unit): String = processLock.withLock {
        val recording = load().firstOrNull { it.id == id } ?: error("Recording not found")
        val background = IosBackgroundExecution.begin("meeting-notes")
        _processingId.value = id
        update(id) { it.copy(processing = true, error = null) }
        try {
            process(recording, onProgress)
        } catch (e: CancellationException) {
            update(id) { it.copy(processing = false) }
            throw e
        } catch (t: Throwable) {
            val reason = t.message?.takeIf { it.isNotBlank() } ?: t::class.simpleName.orEmpty()
            PlatformLogger.w(TAG, "Meeting transcription failed: $reason")
            val failure = getString(Res.string.meeting_rec_transcription_failed, reason)
            update(id) { it.copy(processing = false, error = failure) }
            throw t
        } finally {
            _processingId.value = null
            _revision.value++
            IosBackgroundExecution.end(background, "meeting notes done")
        }
    }

    /** Meeting notes for the newest recording (after it stops, or the voice command); failures stay on its card. */
    suspend fun processLatest() {
        val latest = load().maxByOrNull { it.startedAt } ?: return
        transcribe(latest.id) {}
    }

    private suspend fun process(recording: StoredRecording, onProgress: (String) -> Unit): String {
        val path = pathOf(recording)
        check(NSFileManager.defaultManager.fileExistsAtPath(path)) { "Recording file is missing" }
        val result = transcriber.transcribe(
            path = path,
            labelSpeakers = PluginPrefs.MeetingSparkNotes.labelSpeakers.get(),
            timestamps = PluginPrefs.MeetingSparkNotes.includeTimestamps.get(),
            onProgress = onProgress,
        )
        // Android (DefaultTranscriptionService): with transcript storage off only the status is kept, not the text.
        val storeTranscript = MemoryPrefs.Privacy.transcriptStorageEnabled.get()
        update(recording.id) { it.copy(transcript = result.markdown.takeIf { storeTranscript }, transcribed = true) }

        // Android (RecordingsListDestination.saveNote): the transcript's candidate facts go to the daily review.
        runCatching {
            com.fersaiyan.cyanbridge.shared.dailyfacts.TranscriptCandidateFacts(IosLocalAgentMemory.memory)
                .appendFromTranscript(recording.startedAt, result.plain)
        }
        onProgress(getString(Res.string.i18n_ios_meeting_summarizing))
        val summary = runCatching { summarize(recording.title, result.plain) }
            .onFailure { PlatformLogger.w(TAG, "Meeting summary failed: ${it.message}") }
        val summaryError = summary.exceptionOrNull()?.let {
            getString(Res.string.meeting_rec_summary_unavailable, it.message?.takeIf { m -> m.isNotBlank() } ?: it::class.simpleName.orEmpty())
        }
        val noteId = "meeting-${recording.id}"
        val content = noteBody(summary.getOrNull(), summaryError, result.markdown.takeIf { storeTranscript }, result, recording.durationSec)
        val now = platformCurrentTimeMillis()
        val existing = notesRepository.getNote(noteId)
        if (existing != null) {
            notesRepository.updateNote(existing.copy(content = content, updatedAt = now))
        } else {
            notesRepository.insertNote(
                NoteEntity(id = noteId, title = recording.title, content = content, createdAt = now, updatedAt = now, source = "meeting"),
            )
        }
        update(recording.id) { it.copy(processing = false, noteId = noteId, error = summaryError) }
        return result.markdown
    }

    /** Android MeetingNotesWorker.noteBody, in the app language: summary (or why not), details, transcript. */
    private suspend fun noteBody(
        summaryMarkdown: String?,
        summaryError: String?,
        transcriptMarkdown: String?,
        result: IosMeetingTranscriber.Result,
        durationSec: Long,
    ): String {
        val summaryHeading = "## " + getString(Res.string.meeting_rec_summary_heading)
        val duration = when (val d = RecordingDetails.duration(durationSec)) {
            is RecordingDetails.Duration.Seconds -> getString(Res.string.meeting_rec_duration_seconds, d.seconds.toInt())
            is RecordingDetails.Duration.Minutes -> getString(Res.string.meeting_rec_duration_minutes, d.minutes.toInt())
            is RecordingDetails.Duration.Hours -> getString(Res.string.meeting_rec_duration_hours, d.hours.toInt(), d.minutes.toInt())
        }
        val details = listOfNotNull(
            duration.takeIf { durationSec > 0 },
            getString(Res.string.meeting_rec_details_speakers, result.speakers).takeIf { result.speakers > 1 },
            getString(Res.string.meeting_rec_details_engine, result.engine),
        )
        return buildString {
            if (summaryMarkdown != null) {
                val text = summaryMarkdown.trim()
                if (!text.startsWith("## ")) append(summaryHeading).append("\n\n")
                append(text)
            } else {
                append(summaryHeading).append("\n\n_").append(summaryError.orEmpty()).append("_")
            }
            append("\n\n## ").append(getString(Res.string.meeting_rec_transcript_heading)).append("\n\n")
            append("_").append(details.joinToString(" · ")).append("_\n\n")
            append(transcriptMarkdown?.trim() ?: ("_" + getString(Res.string.meeting_rec_transcript_not_saved) + "_"))
            append("\n")
        }
    }

    private fun update(id: Long, change: (StoredRecording) -> StoredRecording) {
        save(load().map { if (it.id == id) change(it) else it })
    }

    override suspend fun transcript(id: Long): String? = load().firstOrNull { it.id == id }?.transcript

    override suspend fun delete(ids: List<Long>): Set<Long> {
        val remaining = mutableListOf<StoredRecording>()
        val deleted = mutableSetOf<Long>()
        load().forEach { recording ->
            if (recording.id in ids) {
                if (_playingId.value == recording.id) togglePlayback(recording.id)
                IosMediaPlatform.deleteFile(pathOf(recording))
                deleted += recording.id
            } else {
                remaining += recording
            }
        }
        save(remaining)
        return deleted
    }

    suspend fun deleteAll() {
        stopMeetingCapture()
        delete(load().map { it.id })
    }

    /** Where the recordings live (a backup's external/recordings/ folder). */
    internal val recordingsDirectory: String get() = directory

    /**
     * Lists audio restored from a backup that the restored list does not name (Android's meeting_*.m4a): one entry
     * per playable file, dated from its name or file date. Returns how many were added.
     */
    internal suspend fun registerImportedFiles(fileNames: List<String>): Int {
        val existing = load()
        val known = existing.mapTo(HashSet()) { it.fileName }
        val ids = existing.mapTo(HashSet()) { it.id }
        val added = mutableListOf<StoredRecording>()
        fileNames.filter { it !in known }.forEach { fileName ->
            val path = "$directory/$fileName"
            val durationSec = importedDurationSeconds(path) ?: return@forEach
            val startedAt = importedStartTime(fileName, path)
            var id = startedAt
            while (!ids.add(id)) id++
            added += StoredRecording(
                id = id,
                title = getString(Res.string.i18n_ios_meeting_title, formatDate(startedAt)),
                fileName = fileName,
                startedAt = startedAt,
                durationSec = durationSec,
                source = "",
            )
        }
        if (added.isNotEmpty()) save(existing + added)
        return added.size
    }

    /** Same prompt, parsing and note layout as Android's meeting notes. */
    private suspend fun summarize(title: String, transcript: String): String {
        val summarizer = ChatSummarizationService { prompt ->
            // The routed chat service answers a failure as "Error: …" text: never stored as the meeting's notes.
            chatAiService.chat(listOf(ChatMessage("user", prompt))).message.content.also {
                check(!com.fersaiyan.cyanbridge.shared.ai.ErrorReplyText.looksLikeError(it)) { it }
            }
        }
        return SummaryMarkdownFormatter.format(summarizer.summarize(SummarizationRequest(transcript, hintTitle = title)))
    }

    private fun pathOf(recording: StoredRecording) = "$directory/${recording.fileName}"

    private fun load(): List<StoredRecording> =
        runCatching { json.decodeFromString<List<StoredRecording>>(preferences.getString(KEY, "[]")) }
            .getOrDefault(emptyList())

    private fun save(recordings: List<StoredRecording>) {
        preferences.putString(KEY, json.encodeToString(recordings))
    }

    private fun formatDate(millis: Long): String {
        val formatter = platform.Foundation.NSDateFormatter()
        formatter.dateStyle = platform.Foundation.NSDateFormatterMediumStyle
        formatter.timeStyle = platform.Foundation.NSDateFormatterShortStyle
        return formatter.stringFromDate(platform.Foundation.NSDate(timeIntervalSinceReferenceDate = millis / 1000.0 - 978_307_200.0))
    }

    private companion object {
        const val KEY = "recordings_json"
        const val TAG = "IosMeetingRecorder"
        const val WATCH_MS = 2_000L
        const val RETRY_MS = 10_000L
    }
}

/** Shown when iOS pauses a recording while CyanBridge is not on the screen (only where notifications are allowed). */
private object MeetingPausedNotification {
    private const val ID = "meeting-recording-paused"

    suspend fun show() {
        val content = UNMutableNotificationContent()
        content.setTitle(getString(Res.string.ios_meeting_paused_title))
        content.setBody(getString(Res.string.ios_meeting_paused_body))
        val request = UNNotificationRequest.requestWithIdentifier(ID, content, trigger = null)
        UNUserNotificationCenter.currentNotificationCenter().addNotificationRequest(request, null)
    }

    fun remove() =
        UNUserNotificationCenter.currentNotificationCenter().removeDeliveredNotificationsWithIdentifiers(listOf(ID))
}

/** Seconds of audio in [path]; null when iOS cannot play it (e.g. raw glasses .opus). */
@OptIn(ExperimentalForeignApi::class)
private fun importedDurationSeconds(path: String): Long? {
    @Suppress("DEPRECATION")
    val seconds = CMTimeGetSeconds(AVURLAsset(uRL = NSURL.fileURLWithPath(path), options = null).duration)
    return seconds.takeIf { !it.isNaN() && it > 0.0 }?.toLong()
}

/** Start time of an imported recording: iOS "meeting-<ms>", Android "meeting_yyyyMMdd_HHmmss", else the file date. */
@OptIn(ExperimentalForeignApi::class)
private fun importedStartTime(fileName: String, path: String): Long {
    val base = fileName.substringAfterLast('/').substringBeforeLast('.')
    if (base.startsWith("meeting-")) base.removePrefix("meeting-").toLongOrNull()?.let { return it }
    Regex("(\\d{8}_\\d{6})").find(base)?.groupValues?.get(1)?.let { stamp ->
        val formatter = NSDateFormatter().apply {
            dateFormat = "yyyyMMdd_HHmmss"
            locale = NSLocale(localeIdentifier = "en_US_POSIX")
        }
        formatter.dateFromString(stamp)?.let { return (it.timeIntervalSince1970 * 1000.0).toLong() }
    }
    (NSFileManager.defaultManager.attributesOfItemAtPath(path, error = null)?.get(NSFileModificationDate) as? NSDate)
        ?.let { return (it.timeIntervalSince1970 * 1000.0).toLong() }
    return platformCurrentTimeMillis()
}

private class PlayerDelegate(private val onFinished: () -> Unit) : NSObject(), AVAudioPlayerDelegateProtocol {
    override fun audioPlayerDidFinishPlaying(player: AVAudioPlayer, successfully: Boolean) = onFinished()
}
