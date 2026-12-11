package com.fersaiyan.cyanbridge.plugins.meetingsparknotes

import android.content.Context
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs.MeetingSparkNotes
import com.fersaiyan.cyanbridge.shared.prefs.edit
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

object MeetingSparkNotesPreferences {
    fun isEnabled(context: Context): Boolean = MeetingSparkNotes.enabled[context]

    fun setEnabled(context: Context, enabled: Boolean) {
        MeetingSparkNotes.enabled[context] = enabled
    }

    fun getSummaryStyle(context: Context): String = MeetingSparkNotes.summaryStyle[context]

    fun setSummaryStyle(context: Context, style: String) {
        MeetingSparkNotes.summaryStyle[context] = style
    }

    fun isIncludeParticipants(context: Context): Boolean = MeetingSparkNotes.includeParticipants[context]

    fun setIncludeParticipants(context: Context, include: Boolean) {
        MeetingSparkNotes.includeParticipants[context] = include
    }

    fun isIncludeActionItems(context: Context): Boolean = MeetingSparkNotes.includeActionItems[context]

    fun setIncludeActionItems(context: Context, include: Boolean) {
        MeetingSparkNotes.includeActionItems[context] = include
    }

    fun isAutoProcess(context: Context): Boolean = MeetingSparkNotes.autoProcess[context]

    fun setAutoProcess(context: Context, auto: Boolean) {
        MeetingSparkNotes.autoProcess[context] = auto
    }

    fun isLabelSpeakers(context: Context): Boolean = MeetingSparkNotes.labelSpeakers[context]

    fun setLabelSpeakers(context: Context, label: Boolean) {
        MeetingSparkNotes.labelSpeakers[context] = label
    }

    fun isIncludeTimestamps(context: Context): Boolean = MeetingSparkNotes.includeTimestamps[context]

    fun setIncludeTimestamps(context: Context, include: Boolean) {
        MeetingSparkNotes.includeTimestamps[context] = include
    }

    fun getCustomPrompt(context: Context): String = MeetingSparkNotes.customPrompt[context]

    fun setCustomPrompt(context: Context, prompt: String) {
        MeetingSparkNotes.customPrompt[context] = prompt
    }

    fun getLastSummarizedSessionId(context: Context): Long = MeetingSparkNotes.lastSummarizedSessionId[context]

    fun getLastSavedNoteId(context: Context): Long = MeetingSparkNotes.lastSavedNoteId[context]

    fun setLastSavedNote(context: Context, captureSessionId: Long, noteId: Long) {
        MeetingSparkNotes.edit(context) {
            this[MeetingSparkNotes.lastSummarizedSessionId] = captureSessionId
            this[MeetingSparkNotes.lastSavedNoteId] = noteId
        }
        linkNote(context, captureSessionId, noteId)
    }

    /** Remembers [noteId] as the note made from recording [captureSessionId] (Media's "Open note"). */
    fun linkNote(context: Context, captureSessionId: Long, noteId: Long) {
        if (captureSessionId > 0L && noteId > 0L) MeetingSparkNotes.noteIdForSession[captureSessionId.toString()][context] = noteId
    }

    /**
     * The note made from recording [captureSessionId], if one was recorded: the per-recording link, else the last
     * meeting note (saved before the links existed). The caller checks that the note still exists.
     */
    fun noteIdFor(context: Context, captureSessionId: Long): Long? =
        MeetingSparkNotes.noteIdForSession[captureSessionId.toString()][context].takeIf { it > 0L }
            ?: getLastSavedNoteId(context).takeIf { it > 0L && getLastSummarizedSessionId(context) == captureSessionId }
}
