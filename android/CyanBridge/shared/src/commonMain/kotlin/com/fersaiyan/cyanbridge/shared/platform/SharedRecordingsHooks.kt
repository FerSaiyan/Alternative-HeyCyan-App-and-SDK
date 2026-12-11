package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.recordings.MeetingRecordingUiState
import com.fersaiyan.cyanbridge.shared.recordings.RecordingItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Meeting recordings provider for the shared Media destination. The iOS host
 * installs it; Android keeps its own Media screen (RecordingsListDestination) and leaves it unset.
 */
interface SharedRecordingsProvider {
    val meetingState: StateFlow<MeetingRecordingUiState>
    val playingId: StateFlow<Long?>

    suspend fun recordings(): List<RecordingItem>
    fun togglePlayback(id: Long)
    fun stopMeetingCapture()

    /** Transcribes, stores the transcript and a meeting-summary note; returns the transcript. */
    suspend fun transcribe(id: Long, onProgress: (String) -> Unit): String
    suspend fun transcript(id: Long): String?
    suspend fun delete(ids: List<Long>): Set<Long>

    /** The recording being transcribed in the background now (meeting notes after it stopped), or null. */
    val processingId: StateFlow<Long?> get() = NONE

    /** Bumped when a recording's transcript, note or failure changes outside the screen, so Media reloads. */
    val revision: StateFlow<Int> get() = UNCHANGED

    private companion object {
        val NONE = MutableStateFlow<Long?>(null)
        val UNCHANGED = MutableStateFlow(0)
    }
}

object SharedRecordingsHooks {
    var provider: SharedRecordingsProvider? = null
}
