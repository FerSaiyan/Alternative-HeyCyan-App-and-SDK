package com.fersaiyan.cyanbridge.ai.live

import android.media.AudioAttributes
import android.util.Log
import com.fersaiyan.cyanbridge.ai.image.GlassesQuestionTestHooks
import com.fersaiyan.cyanbridge.audio.TtsSpeaker
import com.fersaiyan.cyanbridge.audio.TtsUtteranceOutcome
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The app's own voice in a Live session: "Starting Live" when it starts, which the session does not wait for, and why
 * it ended. It plays where Gemini's replies do ([awaitReplyAudio]), and the microphone sends silence meanwhile
 * ([ownSpeech]): Gemini must not take it for the user's words.
 */
internal class LiveStartCue(
    private val speaker: TtsSpeaker,
    private val awaitReplyAudio: suspend (maxMs: Long) -> AudioAttributes,
    private val ownSpeech: (playing: Boolean) -> Unit,
) {
    /** [stillWanted] is asked right before speaking: the session may have failed or Gemini may already talk. */
    suspend fun speak(languageTag: String, stillWanted: () -> Boolean = { true }) =
        say(GeminiLiveAnnouncement.STARTING, languageTag, MAX_CUE_MS, stillWanted)

    /** Something the user has to know while the session goes on. */
    suspend fun speakNotice(kind: GeminiLiveAnnouncement, languageTag: String, stillWanted: () -> Boolean) =
        say(kind, languageTag, MAX_ENDING_MS, stillWanted)

    /** Says why the session is over; the audio route must stay open until this returns. */
    suspend fun speakEnding(kind: GeminiLiveAnnouncement, languageTag: String) {
        say(kind, languageTag, MAX_ENDING_MS) { true }
        delay(LINK_DELAY_MS)
    }

    private suspend fun say(kind: GeminiLiveAnnouncement, languageTag: String, maxMs: Long, stillWanted: () -> Boolean) {
        val attributes = awaitReplyAudio(ROUTE_WAIT_MS)
        if (!speaker.awaitReady(READY_WAIT_MS) || !stillWanted()) return
        speaker.setLanguage(Locale.forLanguageTag(languageTag))
        speaker.setAudioAttributes(attributes)
        val text = GeminiLiveAnnouncementMessages.text(kind, languageTag)
        val finished = CompletableDeferred<TtsUtteranceOutcome>()
        ownSpeech(true)
        try {
            GlassesQuestionTestHooks.emit("speak", text)
            speaker.speak(text, "live_${kind.name.lowercase()}_${System.nanoTime()}") { finished.complete(it) }
            val outcome = withTimeoutOrNull(maxMs) { finished.await() }
            Log.i("GeminiLiveService", "${if (kind == GeminiLiveAnnouncement.STARTING) "Starting Live cue" else "Live says $kind"}: ${outcome ?: "no end reported"}")
        } finally {
            ownSpeech(false)
        }
    }

    private companion object {
        const val ROUTE_WAIT_MS = 2_500L
        const val READY_WAIT_MS = 3_000L
        const val MAX_CUE_MS = 4_000L
        const val MAX_ENDING_MS = 15_000L
        /** The Bluetooth link plays this much after the phone. */
        const val LINK_DELAY_MS = 400L
    }
}
