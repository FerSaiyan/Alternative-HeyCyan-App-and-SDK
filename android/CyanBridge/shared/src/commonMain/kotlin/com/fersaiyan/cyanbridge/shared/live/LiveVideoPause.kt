package com.fersaiyan.cyanbridge.shared.live

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * When the glasses' live video can be closed in a conversation: from the end of the user's words, once their picture
 * is out, to the end of Gemini's answer. The video is back when the user goes on talking, or when no answer comes.
 */
class LiveVideoPause(private val clockMs: () -> Long) {
    private var speaking = false
    private var replying = false
    private var turnPicture = false
    private var buttonPicture = false
    private var closeAtMs = NEVER

    fun onSpeech(active: Boolean) {
        if (active) closeAtMs = NEVER
        else if (speaking) closeAtMs = clockMs() + END_OF_SPEECH_MS
        speaking = active
    }

    /** Gemini's voice started or has played out. An answer needs no more pictures for its turn. */
    fun onReply(playing: Boolean) {
        replying = playing
        closeAtMs = NEVER
        if (playing) turnPicture = false
    }

    /** A picture is on its way to Gemini: for the user's turn, or for the photo button (also during an answer). */
    fun onPictureWanted(forButton: Boolean) {
        if (forButton) buttonPicture = true else turnPicture = true
    }

    fun onPictureDone() {
        turnPicture = false
        buttonPicture = false
    }

    val pausesVideo: Boolean
        get() = when {
            speaking || buttonPicture -> false
            replying -> true
            turnPicture || closeAtMs == NEVER -> false
            else -> clockMs() in closeAtMs until closeAtMs + ANSWER_WAIT_MS
        }

    /** Milliseconds until [pausesVideo] may change by itself; null: only an event changes it. */
    val recheckMs: Long?
        get() {
            if (closeAtMs == NEVER) return null
            val now = clockMs()
            return listOf(closeAtMs, closeAtMs + ANSWER_WAIT_MS).firstOrNull { it > now }?.let { it - now }
        }

    companion object {
        private const val NEVER = Long.MIN_VALUE
        /** People pause inside a sentence; the speech detector already waited 0.6 s. */
        const val END_OF_SPEECH_MS = 250L
        /** Gemini usually answers within 1-2 s. */
        const val ANSWER_WAIT_MS = 5_000L
    }
}

/** Keeps [setQuiet] in step with [LiveVideoPause] during one session, also when only time passes. One thread. */
class LiveVideoPauseDriver(
    private val scope: CoroutineScope,
    clockMs: () -> Long,
    private val setQuiet: (Boolean) -> Unit,
) {
    private val pause = LiveVideoPause(clockMs)
    private var recheck: Job? = null
    private var userSpeaking = false
    private var modelSpeaking = false
    private var ended = false

    fun onState(ui: LiveUiState) {
        if (ui.userSpeaking != userSpeaking) {
            userSpeaking = ui.userSpeaking
            pause.onSpeech(userSpeaking)
        }
        if (ui.modelSpeaking != modelSpeaking) {
            modelSpeaking = ui.modelSpeaking
            pause.onReply(modelSpeaking)
        }
        update()
    }

    fun onPictureWanted() {
        pause.onPictureWanted(forButton = false)
        update()
    }

    fun onPictureDone() {
        pause.onPictureDone()
        update()
    }

    fun end() {
        ended = true
        recheck?.cancel()
        setQuiet(false)
    }

    private fun update() {
        if (ended) return
        setQuiet(pause.pausesVideo)
        recheck?.cancel()
        val wait = pause.recheckMs ?: return
        recheck = scope.launch {
            delay(wait)
            update()
        }
    }
}
