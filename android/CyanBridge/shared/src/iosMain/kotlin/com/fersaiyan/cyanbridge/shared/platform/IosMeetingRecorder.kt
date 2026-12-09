package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ai.ChatAiService
import com.fersaiyan.cyanbridge.shared.ai.ChatMessage
import com.fersaiyan.cyanbridge.shared.ai.VoiceAiService
import com.fersaiyan.cyanbridge.shared.notes.ChatSummarizationService
import com.fersaiyan.cyanbridge.shared.notes.SummarizationRequest
import com.fersaiyan.cyanbridge.shared.notes.SummaryMarkdownFormatter
import com.fersaiyan.cyanbridge.shared.persistence.NoteEntity
import com.fersaiyan.cyanbridge.shared.persistence.NotesRepository
import com.fersaiyan.cyanbridge.shared.recordings.MeetingRecordingUiState
import com.fersaiyan.cyanbridge.shared.recordings.RecordingItem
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
 * it running while the screen is locked.
 */
@OptIn(ExperimentalForeignApi::class)
class IosMeetingRecorder(
    private val voiceAiService: VoiceAiService,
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
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val preferences = createPlatformPreferences("cyanbridge_recordings")
    private val json = Json { ignoreUnknownKeys = true }
    private val directory get() = PlatformFilePaths.dataDirectory() + "/Meetings"

    private val _meetingState = MutableStateFlow(MeetingRecordingUiState())
    override val meetingState: StateFlow<MeetingRecordingUiState> = _meetingState.asStateFlow()
    private val _playingId = MutableStateFlow<Long?>(null)
    override val playingId: StateFlow<Long?> = _playingId.asStateFlow()

    private var recorder: AVAudioRecorder? = null
    private var current: StoredRecording? = null
    private var timerJob: Job? = null
    private var player: AVAudioPlayer? = null
    private val playerDelegate = PlayerDelegate { _playingId.value = null }

    /** Starts capture; [durationSec] null means no automatic stop. Returns an error text or null. */
    suspend fun start(durationSec: Long?): String? {
        if (recorder != null) return null
        if (!IosChatPlatform.requestMicrophonePermission()) return getString(Res.string.i18n_ios_meeting_mic_needed)
        val source = IosChatPlatform.configureRecordingSession()
        NSFileManager.defaultManager.createDirectoryAtPath(directory, true, null, null)
        val startedAt = platformCurrentTimeMillis()
        val fileName = "meeting-$startedAt.m4a"
        val audioRecorder = AVAudioRecorder(
            uRL = NSURL.fileURLWithPath("$directory/$fileName"),
            settings = IosChatPlatform.aacRecordingSettings(),
            error = null,
        )
        if (!audioRecorder.record()) return getString(Res.string.i18n_ios_meeting_recorder_failed)
        recorder = audioRecorder
        current = StoredRecording(
            id = startedAt,
            title = getString(Res.string.i18n_ios_meeting_title, formatDate(startedAt)),
            fileName = fileName,
            startedAt = startedAt,
            durationSec = 0,
            source = source,
        )
        _meetingState.value = MeetingRecordingUiState(
            isRecording = true,
            sourceLabel = source,
            captureSource = if (IosChatPlatform.isGlassesMicrophoneLabel(source)) CaptureSource.BLUETOOTH_MIC else CaptureSource.PHONE_MIC,
        )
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
        audioRecorder.stop()
        recorder = null
        timerJob?.cancel()
        timerJob = null
        current?.let { recording ->
            val duration = (platformCurrentTimeMillis() - recording.startedAt) / 1000L
            save(load() + recording.copy(durationSec = duration))
        }
        current = null
        _meetingState.value = MeetingRecordingUiState()
    }

    override suspend fun recordings(): List<RecordingItem> {
        val transcribed = getString(Res.string.i18n_ios_meeting_transcribed)
        return load()
            .sortedByDescending { it.startedAt }
            .map { recording ->
                RecordingItem(
                    id = recording.id,
                    title = recording.title,
                    metadata = listOf(formatDuration(recording.durationSec), recording.source).filter { it.isNotBlank() }.joinToString(" · "),
                    stopReason = if (recording.transcript != null || recording.transcribed) transcribed else null,
                    durationSec = recording.durationSec,
                    captureSource = recording.source,
                    deviceClass = "",
                    startedAt = recording.startedAt,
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

    override suspend fun transcribe(id: Long, onProgress: (String) -> Unit): String {
        val recording = load().firstOrNull { it.id == id } ?: error("Recording not found")
        onProgress(getString(Res.string.i18n_ios_meeting_uploading))
        val audio = IosMediaPlatform.readFile(pathOf(recording)) ?: error("Recording file is missing")
        val transcript = voiceAiService.transcribe(audio, "audio/mp4").trim()
        check(transcript.isNotEmpty()) { "The transcription came back empty" }
        // Android (DefaultTranscriptionService): with transcript storage off only the status is kept, not the text.
        val storeTranscript = MemoryPrefs.Privacy.transcriptStorageEnabled.get()
        save(load().map { if (it.id == id) it.copy(transcript = transcript.takeIf { storeTranscript }, transcribed = true) else it })

        // Android (RecordingsListDestination.saveNote): the transcript's candidate facts go to the daily review.
        runCatching {
            com.fersaiyan.cyanbridge.shared.dailyfacts.TranscriptCandidateFacts(IosLocalAgentMemory.memory)
                .appendFromTranscript(recording.startedAt, transcript)
        }
        onProgress(getString(Res.string.i18n_ios_meeting_summarizing))
        runCatching { summarize(recording.title, transcript) }.onSuccess { summary ->
            val now = platformCurrentTimeMillis()
            notesRepository.insertNote(
                NoteEntity(
                    id = "meeting-${recording.id}",
                    title = recording.title,
                    // Android NotesRepository.createFromTranscript(storeTranscript): the note keeps the transcript only
                    // while transcripts are stored.
                    content = if (storeTranscript) summary + "\n\n---\n\n## Transcript\n\n" + transcript else summary,
                    createdAt = now,
                    updatedAt = now,
                    source = "meeting",
                ),
            )
        }
        return transcript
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
            chatAiService.chat(listOf(ChatMessage("user", prompt))).message.content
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

    private fun formatDuration(seconds: Long): String =
        if (seconds >= 3600) "${seconds / 3600}h ${(seconds % 3600) / 60}m" else "${seconds / 60}m ${seconds % 60}s"

    private fun formatDate(millis: Long): String {
        val formatter = platform.Foundation.NSDateFormatter()
        formatter.dateStyle = platform.Foundation.NSDateFormatterMediumStyle
        formatter.timeStyle = platform.Foundation.NSDateFormatterShortStyle
        return formatter.stringFromDate(platform.Foundation.NSDate(timeIntervalSinceReferenceDate = millis / 1000.0 - 978_307_200.0))
    }

    private companion object {
        const val KEY = "recordings_json"
    }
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
