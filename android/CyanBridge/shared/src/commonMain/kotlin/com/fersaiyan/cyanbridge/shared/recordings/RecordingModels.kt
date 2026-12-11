package com.fersaiyan.cyanbridge.shared.recordings

data class RecordingItem(
    val id: Long,
    val title: String,
    val metadata: String,
    val stopReason: String?,
    val durationSec: Long,
    val captureSource: String,
    val deviceClass: String,
    val startedAt: Long,
    /** The note made from this recording (Notes' id as text), when there is one: the card's "Open note". */
    val noteId: String? = null,
    /** Why the last transcription of this recording failed; the card shows it with a Retry. Null when it did not. */
    val transcriptionError: String? = null,
    /** Transcribed at least once (the transcript itself may not be stored). */
    val transcribed: Boolean = false,
)

data class SyncedMediaItem(
    val id: Long,
    val displayName: String,
    val contentUriString: String,
    val isVideo: Boolean,
)

data class MeetingRecordingUiState(
    val isRecording: Boolean = false,
    val sourceLabel: String? = null,
    /** The microphone in use, for Settings' recording banner; null while it is not known yet. */
    val captureSource: com.fersaiyan.cyanbridge.shared.settings.CaptureSource? = null,
)

data class TranscriptionProgressUiState(
    val title: String,
    val message: String,
    val progress: Int? = null,
)

data class TranscriptDialogUiState(
    val title: String,
    val text: String,
)
