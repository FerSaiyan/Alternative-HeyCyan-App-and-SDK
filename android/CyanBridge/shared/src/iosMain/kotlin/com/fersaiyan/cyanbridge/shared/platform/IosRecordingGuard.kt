package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord

/**
 * One iPhone audio session serves the questions, Gemini Live and a running meeting recording. Android lets a question
 * and a recording run side by side (AudioArbitrationPolicy: RECORDING coexists); on iOS switching the session to
 * playback, or ending it, would silently stop the recorder. While a meeting records, questions keep the recording
 * session: answers play over it (the glasses' call sound), and it is left running at the end. Main thread only.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosRecordingGuard {
    private const val TAG = "IosRecordingGuard"

    /** Captions or the translator have the microphone open right now (not while a question pauses them). */
    var pluginListening: () -> Boolean = { false }

    /** A meeting is being recorded, or a plugin listens, right now. */
    val isRecording: Boolean
        get() = (SharedRecordingsHooks.provider as? IosMeetingRecorder)?.meetingState?.value?.isRecording == true || pluginListening()

    /** [IosChatPlatform.useSpeechPlaybackRoute], unless that would stop the recording. */
    fun usePlaybackRoute() {
        if (!isRecording) return IosChatPlatform.useSpeechPlaybackRoute()
        if (AVAudioSession.sharedInstance().category != AVAudioSessionCategoryPlayAndRecord) IosChatPlatform.configureRecordingSession()
        PlatformLogger.i(TAG, "A meeting is recording: the answer plays on the recording session")
    }

    /** [IosChatPlatform.releaseAudioSession], unless a recording still needs the session. */
    fun releaseAudio() {
        if (!isRecording) return IosChatPlatform.releaseAudioSession()
        PlatformLogger.i(TAG, "A meeting is recording: the audio session stays active")
    }
}
