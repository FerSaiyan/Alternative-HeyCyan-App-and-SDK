package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.assistant.ExplicitPhotoCommand
import com.fersaiyan.cyanbridge.shared.assistant.QuestionPhotoDetail
import com.fersaiyan.cyanbridge.shared.assistant.TranscriptVisionIntent
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async

/**
 * Starts the question photo while the user is still speaking: as soon as the live transcript reads like a question
 * about the view ("o que está…", "foto, …", "na TV"), the glasses take it, so it is on its way when the question is
 * complete (2026-11-29: the photo cost ~4.7 s after the transcript: 2.1 s camera + 2.6 s Bluetooth). The assistant's
 * photo hook then takes this one instead of asking again; a question that turns out to be a voice question just leaves
 * it unused. Main thread only.
 */
internal object IosQuestionPhotoPrefetch {
    /** HeyCyan's question photo (IosHeyCyanGlasses); used while its vendor SDK drives the glasses. */
    var capture: (suspend () -> ByteArray?)? = null

    /** The selected glasses' hooks ([IosSpokenQuestions]): every other family's photo comes from them. */
    var selectedHooks: (() -> com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks)? = null

    /** What takes the photo now; null: these glasses take none, or not while the user is [listening]. */
    private fun source(listening: Boolean): (suspend () -> ByteArray?)? {
        if (IosGlassesVoiceStream.vendorAttached) return capture
        val hooks = selectedHooks?.invoke() as? IosQuestionPhotoHooks ?: return null
        return if (listening && !hooks.photoWhileListening) null else suspend { hooks.newQuestionPhoto() }
    }

    private val scope = MainScope()
    private var pending: Deferred<ByteArray?>? = null
    private var startedThisTurn = false

    /**
     * The detail this question's photo needs ([QuestionPhotoDetail]): from its words so far, a voice command's prompt
     * and the question [hintQuestion] gets; only ever raised within a question.
     */
    var level: QuestionPhotoDetail.Level = QuestionPhotoDetail.Level.FAST
        private set

    /** The level the early photo was taken at (null: no early photo). */
    var earlyLevel: QuestionPhotoDetail.Level? = null
        private set

    /** "Photo with every question" ([com.fersaiyan.cyanbridge.shared.assistant.WakePhoto]) for the current wake. */
    var everyQuestion = false
        private set

    /** The wake's photo is kept by the first [newTurn] after it (the question that wake starts). */
    private var keepWakePhoto = false

    /**
     * Screen off: the wake photo took the glasses out of their AI voice mode, which also closed the microphone stream
     * "Hey Cyan" opened; the question opens a new one ([takeStreamReleased]).
     */
    private var streamReleased = false

    /** True once after a wake photo closed the glasses' microphone stream. */
    fun takeStreamReleased(): Boolean = streamReleased.also { streamReleased = false }

    /** Waits (at most [timeoutMs]) until the wake photo arrived or failed; false when there is none or it is late. */
    suspend fun awaitWakePhoto(timeoutMs: Long): Boolean {
        val photo = pending ?: return false
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { photo.join() } != null
    }

    /** Completed when the glasses report the wake photo taken (notify 0x02, [onPhotoTaken]). */
    private var wakeShot: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** The glasses took a photo (notify 0x02). */
    fun onPhotoTaken() {
        wakeShot?.complete(Unit)
    }

    /**
     * Waits until the wake photo is taken (at most [timeoutMs]), then [settleMs]: the glasses' camera garbled the
     * question when it fired while the user spoke (2026-11-30: "O que eu estou vendo" heard as "Estou vendo", another
     * question not heard at all). Android listens after the shutter too (GlassesAssistant.shutterSettleMs).
     */
    suspend fun awaitWakeShot(timeoutMs: Long, settleMs: Long) {
        val shot = wakeShot ?: return
        val taken = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { shot.await() } != null
        IosQuestionLatency.step(if (taken) "wake photo taken: listening now" else "wake photo not taken in $timeoutMs ms: listening anyway")
        if (taken) kotlinx.coroutines.delay(settleMs)
    }

    /**
     * "Hey Cyan" with photo with every question: the photo starts now, while the user is about to speak, so it has
     * crossed Bluetooth when the question ends. [beforeCapture] waits for the glasses to leave their AI voice mode
     * (they refuse the camera in it). [photoNow] false (screen off: the question is heard through that very mode) only
     * marks the turn: the photo follows the question.
     */
    fun startOnWake(photoNow: Boolean, closesStream: Boolean = false, beforeCapture: suspend () -> Unit) {
        everyQuestion = true
        streamReleased = photoNow && closesStream
        pending = null
        level = QuestionPhotoDetail.Level.FAST
        earlyLevel = null
        startedThisTurn = false
        keepWakePhoto = photoNow
        wakeShot = null
        if (!photoNow) return
        wakeShot = kotlinx.coroutines.CompletableDeferred()
        val take = source(listening = false) ?: return
        startedThisTurn = true
        earlyLevel = level
        IosQuestionLatency.step("photo requested at the wake (photo with every question)")
        pending = scope.async {
            beforeCapture()
            take()
        }
    }

    /** A plain voice wake: questions take a photo only when SMART asks for one. */
    fun voiceWake() {
        everyQuestion = false
        streamReleased = false
        keepWakePhoto = false
        wakeShot = null
    }

    /** Raises [level] for [text] (the question, or what a voice command or photo keyword asks about the photo). */
    fun hintQuestion(text: String) {
        if (QuestionPhotoDetail.forQuestion(text) == QuestionPhotoDetail.Level.SHARP) level = QuestionPhotoDetail.Level.SHARP
    }

    /**
     * A new spoken question: forget an unused early photo. [allowed] false for listens that are not questions (the
     * voice-command setup: "Leia o que tem na foto" is the command's text, 2026-11-30 it took a 20 s photo).
     */
    fun newTurn(allowed: Boolean = true) {
        if (keepWakePhoto && allowed) {
            // The question this wake's photo was taken for.
            keepWakePhoto = false
            return
        }
        keepWakePhoto = false
        pending = null
        startedThisTurn = !allowed
        level = QuestionPhotoDetail.Level.FAST
        earlyLevel = null
    }

    /**
     * A live partial transcript, or the whole question once the microphone is closed ([listening] false). Starts the
     * photo once per question, when [text] reads as being about the view.
     */
    fun onPartial(text: String, listening: Boolean = true) {
        hintQuestion(text)
        if (startedThisTurn || !SMART_SPOKEN_QUESTIONS) return
        val take = source(listening) ?: return
        val reason = when {
            ExplicitPhotoCommand.parse(text) is ExplicitPhotoCommand.Photo -> "photo keyword"
            else -> TranscriptVisionIntent.classify(text).takeIf { it.needsCamera }?.let { it.rule ?: "about the view" }
        } ?: return
        startedThisTurn = true
        earlyLevel = level
        IosQuestionLatency.step("photo requested early, while speaking ($reason, ${level.name.lowercase()}): \"${text.take(40)}\"")
        pending = scope.async { take() }
    }

    /** The early photo of this question when one was started (it may still be arriving), else null. */
    fun takeEarly(): Deferred<ByteArray?>? = pending.also { pending = null }
}
