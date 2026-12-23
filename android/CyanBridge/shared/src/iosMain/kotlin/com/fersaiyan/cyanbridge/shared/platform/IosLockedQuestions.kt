package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.assistant.AssistantOutput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplicationDidBecomeActiveNotification

/**
 * The last glasses question the on-device model could not answer while the iPhone was locked (its GPU work is refused
 * there, and the user did not allow cloud answers). The glasses said "Open CyanBridge to get the answer": opening it
 * within [KEEP_MS] answers the question aloud and in the Glasses chat, unless a new question came first. Main thread only.
 */
internal object IosLockedQuestions {
    private const val KEEP_MS = 10 * 60 * 1000L

    /** After the app is in front: the audio session and the model may start again. */
    private const val SETTLE_MS = 700L

    private class Waiting(val question: String, val image: ByteArray?, val at: Long)

    private var waiting: Waiting? = null
    private var answering: Job? = null
    private var installed = false

    /** Keeps the question; returns what the glasses say now. */
    fun keep(question: String, image: ByteArray? = null): String {
        waiting = Waiting(question, image, platformElapsedRealtimeMillis())
        PlatformLogger.i(ASSISTANT_TAG, "Question kept until the app opens (photo=${image != null}): the on-device model cannot run in the background")
        return IosSpokenTexts(platformLanguageTag()).openAppForAnswer
    }

    /** A new question replaces the waiting one. */
    fun drop() {
        waiting = null
        answering?.cancel()
        answering = null
    }

    fun install(scope: CoroutineScope, output: AssistantOutput, answer: suspend (question: String, image: ByteArray?, onToken: (String) -> Unit) -> String) {
        if (installed) return
        installed = true
        NSNotificationCenter.defaultCenter.addObserverForName(
            UIApplicationDidBecomeActiveNotification, `object` = null, queue = NSOperationQueue.mainQueue,
        ) { _ ->
            val kept = waiting ?: return@addObserverForName
            waiting = null
            if (platformElapsedRealtimeMillis() - kept.at > KEEP_MS) return@addObserverForName
            answering = scope.launch {
                delay(SETTLE_MS)
                answerNow(kept, output, answer)
            }
        }
    }

    private suspend fun answerNow(
        kept: Waiting,
        output: AssistantOutput,
        answer: suspend (question: String, image: ByteArray?, onToken: (String) -> Unit) -> String,
    ) {
        PlatformLogger.i(ASSISTANT_TAG, "Answering the question asked while the iPhone was locked")
        IosRecordingGuard.usePlaybackRoute()
        val speech = IosStreamingSpeech()
        try {
            var streamed = false
            val reply = answer(kept.question, kept.image) { piece ->
                streamed = true
                speech.append(piece)
            }
            val failed = reply.isBlank() || reply.startsWith("Error:")
            if (!streamed && !failed) speech.append(reply)
            if (failed) speech.append(IosSpokenTexts(platformLanguageTag()).questionFailed)
            if (!failed) output.saveAnswer(if (kept.image != null) "📷 ${kept.question}" else kept.question, reply, kept.image)
            speech.finish()
        } catch (failure: Throwable) {
            speech.cancel()
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            PlatformLogger.w(ASSISTANT_TAG, "The kept question was not answered: ${failure.message}")
        } finally {
            // A new question has taken the audio over when this one was cancelled.
            if (answering?.isCancelled != true) IosRecordingGuard.releaseAudio()
        }
    }
}
