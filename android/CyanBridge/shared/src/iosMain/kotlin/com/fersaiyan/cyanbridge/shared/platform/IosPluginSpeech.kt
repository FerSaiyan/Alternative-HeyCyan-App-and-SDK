package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionPortOverrideNone
import platform.AVFAudio.AVAudioSessionPortOverrideSpeaker
import platform.AVFAudio.AVSpeechBoundary
import platform.AVFAudio.AVSpeechSynthesisVoice
import platform.AVFAudio.AVSpeechSynthesizer
import platform.AVFAudio.AVSpeechSynthesizerDelegateProtocol
import platform.AVFAudio.AVSpeechUtterance
import platform.AVFAudio.AVSpeechUtteranceDefaultSpeechRate
import platform.darwin.NSObject
import kotlin.coroutines.resume

/**
 * Plugin speech in a chosen language (Android: the translator's TTS locale, LoudspeakerSpeech, Walking Aid's speech rate):
 * over the current route (the glasses when connected), or on the phone's loudspeaker for the other person in a two-way
 * translation. Waits until the utterance ends. Main thread only.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosPluginSpeech {
    private val synthesizer = AVSpeechSynthesizer()
    private val delegate = Delegate()

    /** [languageTag] null: the app language's voice; [rate] 1 = normal. */
    suspend fun speak(text: String, languageTag: String? = null, rate: Float = 1f, loudspeaker: Boolean = false) {
        if (text.isBlank()) return
        val session = AVAudioSession.sharedInstance()
        if (loudspeaker) session.overrideOutputAudioPort(AVAudioSessionPortOverrideSpeaker, null)
        try {
            val utterance = AVSpeechUtterance.speechUtteranceWithString(text)
            (languageTag ?: platformLanguageTag()).let { tag ->
                utterance.voice = AVSpeechSynthesisVoice.voiceWithLanguage(tag)
                    ?: AVSpeechSynthesisVoice.voiceWithLanguage(tag.substringBefore('-'))
            }
            utterance.rate = (AVSpeechUtteranceDefaultSpeechRate * rate.coerceIn(0.5f, 2f)).coerceAtMost(1f)
            synthesizer.delegate = delegate
            suspendCancellableCoroutine { continuation ->
                delegate.waiters[utterance] = continuation
                synthesizer.speakUtterance(utterance)
                continuation.invokeOnCancellation { synthesizer.stopSpeakingAtBoundary(AVSpeechBoundary.AVSpeechBoundaryImmediate) }
            }
        } finally {
            if (loudspeaker) session.overrideOutputAudioPort(AVAudioSessionPortOverrideNone, null)
        }
    }

    fun stop() {
        synthesizer.stopSpeakingAtBoundary(AVSpeechBoundary.AVSpeechBoundaryImmediate)
    }

    private class Delegate : NSObject(), AVSpeechSynthesizerDelegateProtocol {
        val waiters = mutableMapOf<AVSpeechUtterance, CancellableContinuation<Unit>>()

        private fun finish(utterance: AVSpeechUtterance) {
            waiters.remove(utterance)?.takeIf { it.isActive }?.resume(Unit)
        }

        @ObjCSignatureOverride
        override fun speechSynthesizer(synthesizer: AVSpeechSynthesizer, didFinishSpeechUtterance: AVSpeechUtterance) =
            finish(didFinishSpeechUtterance)

        @ObjCSignatureOverride
        override fun speechSynthesizer(synthesizer: AVSpeechSynthesizer, didCancelSpeechUtterance: AVSpeechUtterance) =
            finish(didCancelSpeechUtterance)
    }
}
