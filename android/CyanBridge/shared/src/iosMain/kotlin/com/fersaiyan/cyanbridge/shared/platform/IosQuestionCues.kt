package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.coroutines.launch
import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioPlayer

/**
 * After a question iOS used to say "Um momento." (about a second of speech that the answer's first chunk queued behind);
 * Android plays only a short closing beep. False plays [QuestionAudio.closingTone] instead, on both spoken-question
 * paths; true restores the spoken phrase.
 */
internal const val SPOKEN_WAIT_CUE = false

/**
 * "Hey Cyan" / AI button, voice-question route: the glasses' AI-mode release (SPEECH_RECOGNITION_STOP) is sent without
 * waiting and listening starts at once, as Android's stopGlassesAiAudio. False waits for it and [WAKE_RELEASE_SETTLE_MS]
 * as before. The image-question route always waits: its AI photo needs the glasses out of AI mode.
 */
internal const val WAKE_RELEASE_IN_BACKGROUND = true

/** Pause after a waited AI-mode release (image-question route, or [WAKE_RELEASE_IN_BACKGROUND] off). */
internal const val WAKE_RELEASE_SETTLE_MS = 300L

/** The cue that a spoken question was heard and is being answered, on the transcript and the audio paths. */
@OptIn(ExperimentalForeignApi::class)
internal object IosQuestionCues {
    private const val TONE_VOLUME = 0.6f
    private const val LEAD_MS = 150

    /** The tone being played (AVAudioPlayer stops when released). */
    private var player: AVAudioPlayer? = null
    private val closingWav: ByteArray by lazy { QuestionAudio.wav(QuestionAudio.closingTone(LEAD_MS)) }

    /** The transcript path's `voice.say` (GlassesAssistant): its wait cue becomes the closing tone; other text is spoken. */
    fun say(text: String) {
        if (!SPOKEN_WAIT_CUE && text == IosChatPlatform.waitCue()) {
            playClosingTone("transcript")
        } else {
            IosChatPlatform.enqueueSpeech(text)
        }
    }

    private val notHeardWav: ByteArray by lazy { QuestionAudio.wav(QuestionAudio.notHeardTone(LEAD_MS)) }

    /**
     * No question was heard: the low descending tone on the playback route (the glasses' A2DP), then the session is
     * released again so the glasses leave the media route.
     */
    fun notHeard() {
        IosChatPlatform.useSpeechPlaybackRoute()
        val tone = AVAudioPlayer(data = notHeardWav.toNSData(), error = null)
        tone.volume = TONE_VOLUME
        val playing = tone.prepareToPlay() && tone.play()
        player = tone.takeIf { playing }
        PlatformLogger.i(ASSISTANT_TAG, if (playing) "Not-heard tone played" else "Not-heard tone did not play")
        IosQuestionLatency.step("not-heard tone")
        kotlinx.coroutines.MainScope().launch {
            kotlinx.coroutines.delay(LEAD_MS + 2L * QuestionAudio.NOT_HEARD_NOTE_MS + QuestionAudio.NOT_HEARD_GAP_MS + 300L)
            IosChatPlatform.releaseAudioSession()
        }
    }

    /** After a recorded question on the audio path, once the answer's playback route is up. */
    fun afterQuestion() {
        if (SPOKEN_WAIT_CUE) IosChatPlatform.enqueueSpeech(IosChatPlatform.waitCue()) else playClosingTone("audio")
    }

    /**
     * Plays on the route that is up (A2DP after usePlaybackRoute), outside the speech queue: the answer's first chunk
     * never waits for it.
     */
    private fun playClosingTone(path: String) {
        val tone = AVAudioPlayer(data = closingWav.toNSData(), error = null)
        tone.volume = TONE_VOLUME
        val playing = tone.prepareToPlay() && tone.play()
        player = tone.takeIf { playing }
        val notesMs = 2 * QuestionAudio.CLOSING_NOTE_MS + QuestionAudio.CLOSING_GAP_MS
        if (playing) {
            IosQuestionLatency.step("closing tone")
            PlatformLogger.i(
                ASSISTANT_TAG,
                "Closing tone ($path path, $notesMs ms after $LEAD_MS ms lead-in) instead of the spoken " +
                    "\"${IosChatPlatform.waitCue()}\": the answer no longer queues behind it",
            )
        } else {
            PlatformLogger.w(ASSISTANT_TAG, "Closing tone did not play ($path path)")
        }
    }
}
