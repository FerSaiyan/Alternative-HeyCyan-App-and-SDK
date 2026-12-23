package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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

/** The translator's voice; Walking Aid has its own [IosPluginSpeaker], so neither cuts the other off. */
internal object IosPluginSpeech : IosPluginSpeaker()

/** What became of a sentence. [REFUSED]: iOS never started it (no audio session, a phone call): nobody heard it. */
internal enum class IosSpeechResult { SPOKEN, CUT_OFF, REFUSED }

/**
 * Plugin speech in a chosen language (Android: the translator's TTS locale, LoudspeakerSpeech, Walking Aid's speech rate):
 * over the glasses when connected, or on the phone's loudspeaker for the other person in a two-way translation. Keeps the
 * session of a running recording or listening plugin, else sets the playback route. Waits until the utterance ends. Main
 * thread only.
 */
@OptIn(ExperimentalForeignApi::class)
internal open class IosPluginSpeaker {
    private val synthesizer = AVSpeechSynthesizer()
    private val delegate = Delegate()

    /** [languageTag] null: the app language's voice; [rate] 1 = normal. */
    suspend fun speak(text: String, languageTag: String? = null, rate: Float = 1f, loudspeaker: Boolean = false): IosSpeechResult {
        if (text.isBlank()) return IosSpeechResult.SPOKEN
        val session = AVAudioSession.sharedInstance()
        if (!loudspeaker) IosRecordingGuard.usePlaybackRoute()
        if (loudspeaker) session.overrideOutputAudioPort(AVAudioSessionPortOverrideSpeaker, null)
        try {
            val utterance = AVSpeechUtterance.speechUtteranceWithString(text)
            (languageTag ?: platformLanguageTag()).let { tag ->
                utterance.voice = AVSpeechSynthesisVoice.voiceWithLanguage(tag)
                    ?: AVSpeechSynthesisVoice.voiceWithLanguage(tag.substringBefore('-'))
            }
            utterance.rate = (AVSpeechUtteranceDefaultSpeechRate * rate.coerceIn(0.5f, 2f)).coerceAtMost(1f)
            synthesizer.delegate = delegate
            return coroutineScope {
                val watchdog = launch {
                    delay(START_LIMIT_MS)
                    if (utterance !in delegate.started) {
                        PlatformLogger.w("IosPluginSpeech", "iOS did not start a sentence (${IosBackgroundExecution.describe()})")
                        delegate.finish(utterance, IosSpeechResult.REFUSED)
                        synthesizer.stopSpeakingAtBoundary(AVSpeechBoundary.AVSpeechBoundaryImmediate)
                    }
                }
                try {
                    suspendCancellableCoroutine { continuation ->
                        delegate.waiters[utterance] = continuation
                        synthesizer.speakUtterance(utterance)
                        continuation.invokeOnCancellation { synthesizer.stopSpeakingAtBoundary(AVSpeechBoundary.AVSpeechBoundaryImmediate) }
                    }
                } finally {
                    watchdog.cancel()
                    delegate.started -= utterance
                }
            }
        } finally {
            if (loudspeaker) session.overrideOutputAudioPort(AVAudioSessionPortOverrideNone, null)
        }
    }

    fun stop() {
        synthesizer.stopSpeakingAtBoundary(AVSpeechBoundary.AVSpeechBoundaryImmediate)
    }

    private class Delegate : NSObject(), AVSpeechSynthesizerDelegateProtocol {
        val waiters = mutableMapOf<AVSpeechUtterance, CancellableContinuation<IosSpeechResult>>()
        val started = mutableSetOf<AVSpeechUtterance>()

        fun finish(utterance: AVSpeechUtterance, result: IosSpeechResult) {
            waiters.remove(utterance)?.takeIf { it.isActive }?.resume(result)
        }

        @ObjCSignatureOverride
        override fun speechSynthesizer(synthesizer: AVSpeechSynthesizer, didStartSpeechUtterance: AVSpeechUtterance) {
            if (didStartSpeechUtterance in waiters) started += didStartSpeechUtterance
        }

        @ObjCSignatureOverride
        override fun speechSynthesizer(synthesizer: AVSpeechSynthesizer, didFinishSpeechUtterance: AVSpeechUtterance) =
            finish(didFinishSpeechUtterance, IosSpeechResult.SPOKEN)

        @ObjCSignatureOverride
        override fun speechSynthesizer(synthesizer: AVSpeechSynthesizer, didCancelSpeechUtterance: AVSpeechUtterance) =
            finish(didCancelSpeechUtterance, IosSpeechResult.CUT_OFF)
    }

    private companion object {
        /** Loading a voice takes up to a second or two the first time. */
        const val START_LIMIT_MS = 5_000L
    }
}
