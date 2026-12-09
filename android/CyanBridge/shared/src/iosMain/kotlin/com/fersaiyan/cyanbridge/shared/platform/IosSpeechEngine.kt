package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.cinterop.set
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AVFAudio.AVAudioEngine
import platform.Foundation.NSLocale
import platform.Foundation.preferredLanguages
import platform.Speech.SFSpeechAudioBufferRecognitionRequest
import platform.Speech.SFSpeechRecognitionTask
import platform.Speech.SFSpeechRecognizer
import platform.Speech.SFSpeechRecognizerAuthorizationStatus
import kotlin.coroutines.resume

/**
 * Continuous on-device speech recognition from the glasses' Bluetooth mic when
 * available (Android plugins use SpeechRecognizer the same way). A phrase is
 * final after [SILENCE_MS] without new words; each phrase restarts the task to
 * stay under SFSpeechRecognizer's per-request duration limit.
 */
@OptIn(ExperimentalForeignApi::class)
class IosSpeechEngine(
    private val onPartial: (String) -> Unit,
    /** A finished phrase, with its 16 kHz audio when [keepAudio] (the speaker check and two-way translation need it). */
    private val onPhrase: (String, ShortArray?) -> Unit,
    /** The recognizer's language ("pt-BR"); null: the phone's language. */
    private val languageTag: String? = null,
    private val keepAudio: Boolean = false,
) {
    private val phraseAudio = if (keepAudio) com.fersaiyan.cyanbridge.shared.voiceprofile.IosPcm16Capture() else null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val engine = AVAudioEngine()
    private var recognizer: SFSpeechRecognizer? = null
    private var request: SFSpeechAudioBufferRecognitionRequest? = null
    private var task: SFSpeechRecognitionTask? = null
    private var silenceJob: Job? = null
    private var latestText = ""
    private var running = false
    private var paused = false

    /** Returns an error text, or null when listening started. */
    suspend fun start(): String? {
        if (running) return null
        if (!requestSpeechAuthorization()) return "Speech recognition permission is needed"
        if (!IosChatPlatform.requestMicrophonePermission()) return "Microphone access is needed"
        IosChatPlatform.configureRecordingSession()
        val language = languageTag ?: (NSLocale.preferredLanguages.firstOrNull() as? String) ?: "en-US"
        val speechRecognizer = SFSpeechRecognizer(locale = NSLocale(localeIdentifier = language))
        if (!speechRecognizer.isAvailable()) return "Speech recognition is unavailable for $language"
        recognizer = speechRecognizer

        val input = engine.inputNode
        input.installTapOnBus(0u, bufferSize = 1024u, format = input.outputFormatForBus(0u)) { buffer, _ ->
            if (!paused && buffer != null) {
                request?.appendAudioPCMBuffer(buffer)
                phraseAudio?.append(buffer)
            }
        }
        engine.prepare()
        if (!engine.startAndReturnError(null)) {
            input.removeTapOnBus(0u)
            return "Could not start the microphone"
        }
        running = true
        startTask()
        return null
    }

    fun stop() {
        if (!running) return
        running = false
        silenceJob?.cancel()
        flushPhrase()
        task?.cancel()
        task = null
        request?.endAudio()
        request = null
        engine.stop()
        engine.inputNode.removeTapOnBus(0u)
    }

    /** Ignores the mic while the app speaks, so replies are not re-recognized. */
    fun setPaused(value: Boolean) {
        paused = value
        if (value) phraseAudio?.clear()
    }

    private fun startTask() {
        val speechRecognizer = recognizer ?: return
        val recognitionRequest = SFSpeechAudioBufferRecognitionRequest()
        recognitionRequest.shouldReportPartialResults = true
        request = recognitionRequest
        latestText = ""
        task = speechRecognizer.recognitionTaskWithRequest(recognitionRequest) { result, error ->
            scope.launch {
                if (!running) return@launch
                val text = result?.bestTranscription?.formattedString.orEmpty()
                if (text.isNotBlank() && text != latestText) {
                    latestText = text
                    onPartial(text)
                    scheduleSilenceCheck()
                }
                if (result?.isFinal() == true || error != null) restartTask()
            }
        }
    }

    private fun scheduleSilenceCheck() {
        silenceJob?.cancel()
        silenceJob = scope.launch {
            delay(SILENCE_MS)
            restartTask()
        }
    }

    private fun restartTask() {
        silenceJob?.cancel()
        flushPhrase()
        task?.cancel()
        request?.endAudio()
        if (running) startTask()
    }

    private fun flushPhrase() {
        val phrase = latestText.trim()
        latestText = ""
        val audio = phraseAudio?.snapshot()
        phraseAudio?.clear()
        if (phrase.isNotEmpty()) onPhrase(phrase, audio)
    }

    private suspend fun requestSpeechAuthorization(): Boolean = suspendCancellableCoroutine { continuation ->
        SFSpeechRecognizer.requestAuthorization { status ->
            if (continuation.isActive) {
                continuation.resume(status == SFSpeechRecognizerAuthorizationStatus.SFSpeechRecognizerAuthorizationStatusAuthorized)
            }
        }
    }

    companion object {
        private const val SILENCE_MS = 2_000L

        /** True when Apple's recognizer can recognize [languageTag] on this iPhone (two-way translation needs both). */
        fun supportsOnDevice(languageTag: String): Boolean {
            val recognizer = SFSpeechRecognizer(locale = NSLocale(localeIdentifier = languageTag))
            return recognizer.isAvailable() && recognizer.supportsOnDeviceRecognition
        }

        /** [pcm] (16 kHz mono) recognized again in [languageTag]; null when nothing was recognized. */
        suspend fun recognize(pcm: ShortArray, languageTag: String): String? {
            if (pcm.isEmpty()) return null
            val recognizer = SFSpeechRecognizer(locale = NSLocale(localeIdentifier = languageTag))
            if (!recognizer.isAvailable()) return null
            val format = platform.AVFAudio.AVAudioFormat(
                commonFormat = platform.AVFAudio.AVAudioPCMFormatInt16,
                sampleRate = 16_000.0,
                channels = 1u,
                interleaved = true,
            )
            val buffer = platform.AVFAudio.AVAudioPCMBuffer(pCMFormat = format, frameCapacity = pcm.size.toUInt()) ?: return null
            val channel = buffer.int16ChannelData?.get(0) ?: return null
            pcm.forEachIndexed { i, sample -> channel[i] = sample }
            buffer.frameLength = pcm.size.toUInt()
            val request = SFSpeechAudioBufferRecognitionRequest()
            request.shouldReportPartialResults = false
            request.requiresOnDeviceRecognition = recognizer.supportsOnDeviceRecognition
            request.appendAudioPCMBuffer(buffer)
            request.endAudio()
            return kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                suspendCancellableCoroutine { continuation ->
                    val task = recognizer.recognitionTaskWithRequest(request) { result, error ->
                        if (!continuation.isActive) return@recognitionTaskWithRequest
                        when {
                            result?.isFinal() == true ->
                                continuation.resume(result.bestTranscription.formattedString.trim().takeIf { it.isNotBlank() })
                            error != null -> continuation.resume(null)
                        }
                    }
                    continuation.invokeOnCancellation { task.cancel() }
                }
            }
        }
    }
}
