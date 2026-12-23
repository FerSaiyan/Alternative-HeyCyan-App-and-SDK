package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks
import com.fersaiyan.cyanbridge.shared.assistant.TranscriptVisionIntent
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The assistant hooks of glasses that only need to take a photo for a question (every family but HeyCyan, whose AI
 * voice mode has its own [QcsdkAssistantHooks]). The device's `assistantHooks` returns one of these:
 * - [takePhoto] takes ONE new photo and returns it, or null as soon as it is known to have failed. That photo belongs to
 *   the question: it must not also go to IosGlassesHost.onGlassesPhoto, which would start a second question;
 * - [photoProblem] says why the last photo failed, when known (low battery); null: the general sentence;
 * - [photoWhileListening] false: the photo waits until the user has finished speaking (glasses whose photo is damaged by
 *   an open call link or shares its Bluetooth channel with their microphone stream).
 */
internal class IosQuestionPhotoHooks(
    private val takePhoto: suspend () -> ByteArray?,
    private val photoProblem: () -> String? = { null },
    val photoWhileListening: Boolean = true,
    private val timeoutMs: Long = PHOTO_TIMEOUT_MS,
) : AssistantGlassesHooks {
    override fun photoQuestionIs(ask: String) = IosQuestionPhotoPrefetch.hintQuestion(ask)

    override fun wantsPhotoFor(question: String): Boolean = questionWantsPhoto(question)

    override fun canTakeQuestionPhoto(): Boolean = SMART_SPOKEN_QUESTIONS

    /** The photo started while the user was still speaking, or a new one. A failed early photo is not asked for again. */
    override suspend fun photoForQuestion(): ByteArray? {
        val early = IosQuestionPhotoPrefetch.takeEarly() ?: return newQuestionPhoto()
        return early.await().also { IosQuestionLatency.step(if (it == null) "early photo failed" else "photo from the early request") }
    }

    override fun photoProblemCue(): String? = photoProblem()

    /** Always a new photo ([IosQuestionPhotoPrefetch] starts the early one with it); never waits longer than [timeoutMs]. */
    suspend fun newQuestionPhoto(): ByteArray? {
        val started = platformElapsedRealtimeMillis()
        IosQuestionLatency.step("question photo requested")
        var failure = "no photo within ${timeoutMs / 1000} s"
        val photo = withTimeoutOrNull(timeoutMs) {
            try {
                takePhoto().also { if (it == null) failure = "the glasses sent no photo" }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error.message ?: error::class.simpleName.orEmpty()
                null
            }
        }
        val elapsed = platformElapsedRealtimeMillis() - started
        if (photo == null) {
            PlatformLogger.w(ASSISTANT_TAG, "Question photo failed after $elapsed ms: $failure")
            DiagnosticEvents.warn(DiagnosticSubsystem.QUESTION, "question photo failed", mapOf("reason" to failure, "ms" to elapsed.toString()))
        } else {
            IosQuestionLatency.step("question photo received (${photo.size} bytes)")
        }
        return photo
    }

    private companion object {
        /** Longer than any family's own photo deadlines; only a hook that never returns reaches it. */
        const val PHOTO_TIMEOUT_MS = 30_000L
    }
}

/** SMART's keyword rule: [question] is about what the user sees ([TranscriptVisionIntent]). Logged for every family. */
internal fun questionWantsPhoto(question: String): Boolean {
    IosQuestionPhotoPrefetch.hintQuestion(question)
    if (!SMART_SPOKEN_QUESTIONS) return false
    val decision = TranscriptVisionIntent.classify(question)
    val route = if (decision.needsCamera) "camera" else "voice"
    PlatformLogger.i(ASSISTANT_TAG, "SMART: $route for \"$question\"" + (decision.rule?.let { " (rule $it)" } ?: ""))
    IosQuestionLatency.step("SMART rules: $route" + (decision.rule?.let { " ($it)" } ?: ""))
    IosQuestionLatency.route("text-$route")
    return decision.needsCamera
}

/**
 * A photo question whose photo was asked for but has not come yet (Test image, the wake word on "Image question"): the
 * photo arrives on its own path (GlassesAssistant.askAboutPhoto), so nothing there ends the wait when it fails. The
 * glasses report the failure with [photoFailed] and the wait ends at once with a spoken explanation. Main thread only.
 */
internal object IosPhotoQuestionWait {
    private val scope = MainScope()
    private var failed = CompletableDeferred<Unit>()
    private var speaking: Job? = null

    /** A photo question on the transcript path waits for its photo: only then does [photoFailed] speak by itself. */
    private var transcriptWaits = false

    /** A photo question starts; [smart]: the decision flow waits itself ([awaitPhoto]). */
    fun begin(smart: Boolean) {
        failed = CompletableDeferred()
        speaking?.cancel()
        transcriptWaits = !smart
    }

    /** The photo is being answered (or another kind of question started): there is nothing to explain any more. */
    fun end() {
        transcriptWaits = false
    }

    /**
     * The photo requested from the glasses did not come (refused, lost pieces, timeout). [cue]: the reason to say; null
     * says the general "couldn't take the photo" sentence.
     */
    fun photoFailed(reason: String, cue: String? = null) {
        PlatformLogger.w(ASSISTANT_TAG, "The glasses photo failed: $reason (a transcript question waits for it=$transcriptWaits)")
        DiagnosticEvents.warn(DiagnosticSubsystem.QUESTION, "glasses photo failed", mapOf("reason" to reason))
        failed.complete(Unit)
        if (!transcriptWaits) return
        transcriptWaits = false
        speaking = scope.launch {
            // The question may still be recording: say it once the microphone is closed.
            withTimeoutOrNull(LISTENING_WAIT_MS) { while (IosVoiceQuestion.isListening) delay(100L) }
            IosRecordingGuard.usePlaybackRoute()
            IosChatPlatform.speak(cue ?: TranscriptVisionIntent.photoFailedCue(platformLanguageTag()))
            IosRecordingGuard.releaseAudio()
            IosQuestionLatency.finish("photo failed")
        }
    }

    /** [photo], or null once the glasses reported its failure or after [timeoutMs]. */
    suspend fun awaitPhoto(photo: Deferred<ByteArray?>, timeoutMs: Long): ByteArray? {
        val failure = failed
        return withTimeoutOrNull(timeoutMs) {
            select {
                photo.onAwait { it }
                failure.onAwait { null }
            }
        }
    }

    /** The glasses reported that this question's photo failed. */
    val hasFailed: Boolean get() = failed.isCompleted

    private const val LISTENING_WAIT_MS = 25_000L
}
