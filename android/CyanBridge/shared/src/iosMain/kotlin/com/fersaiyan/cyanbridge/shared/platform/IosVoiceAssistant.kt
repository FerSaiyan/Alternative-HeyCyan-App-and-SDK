package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.ai.speaker.SpeakerMath
import com.fersaiyan.cyanbridge.shared.assistant.AssistantSpeechStream
import com.fersaiyan.cyanbridge.shared.assistant.HeardQuestion
import com.fersaiyan.cyanbridge.shared.audio.PcmEnergy
import com.fersaiyan.cyanbridge.shared.audio.QuestionEndpoint
import com.fersaiyan.cyanbridge.shared.speech.StreamingSpeechChunker
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.cinterop.get
import kotlinx.cinterop.set
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.Foundation.NSLocale
import platform.Foundation.preferredLanguages
import platform.Speech.SFSpeechAudioBufferRecognitionRequest
import platform.Speech.SFSpeechRecognitionTask
import platform.Speech.SFSpeechRecognizer
import platform.Speech.SFSpeechRecognizerAuthorizationStatus
import kotlin.coroutines.resume
import kotlin.time.TimeSource
import com.fersaiyan.cyanbridge.shared.voiceprofile.IosPcm16Capture
import com.fersaiyan.cyanbridge.shared.voiceprofile.IosVoiceProfile

/**
 * Spoken questions from the glasses (Android: captureOptionalImageQuestionFromBluetoothMic).
 * Speaks the cue ("Pergunte."), then recognizes speech live from the Bluetooth mic: it gives up
 * when nothing is said within the initial window and ends after [COMPLETE_SILENCE_MS] of quiet.
 *
 * With "Answer only my voice" on ([IosVoiceProfile.filterActive]) the audio feeding the recognizer is also kept
 * (16 kHz PCM16) and scored after the question ends, before anything goes to a model or provider; another voice gets
 * [HeardQuestion.NotWearer]. When this language has no on-device recognizer (audio would stream to Apple's server as
 * it is spoken), the question is recorded first, checked, and only then recognized: another voice never leaves the
 * phone.
 */
@OptIn(ExperimentalForeignApi::class)
object IosVoiceQuestion {
    private const val TAG = "IosVoiceQuestion"
    /** Android: EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS. */
    private const val COMPLETE_SILENCE_MS = 2_000L
    private const val MAX_QUESTION_MS = 20_000L
    /** Sentinel from [listen] when the audio engine could not start. */
    private const val MIC_FAILED = "\u0000mic-failed"

    /** Returns the question, or null when the user stayed silent or another voice asked. */
    suspend fun ask(initialTimeoutMs: Long): String? = (askChecked(initialTimeoutMs) as? HeardQuestion.Text)?.text

    /** The question, silence, or "not the wearer" ("Answer only my voice"). */
    suspend fun askChecked(initialTimeoutMs: Long, flow: String = "voice"): HeardQuestion {
        if (!requestSpeechAuthorization() || !IosChatPlatform.requestMicrophonePermission()) {
            PlatformLogger.w(TAG, "Speech recognition or microphone permission missing")
            return HeardQuestion.Silence
        }
        val filter = IosVoiceProfile.filterActive()
        // Loads the speaker model and template while the user speaks, so the check after it only embeds.
        if (filter) IosVoiceProfile.prewarm()
        if (IosChatPlatform.configureRecordingSession() != "iPhone microphone") IosChatPlatform.awaitBluetoothInput()
        IosChatPlatform.speak(IosChatPlatform.questionCue())
        val language = (NSLocale.preferredLanguages.firstOrNull() as? String) ?: "en-US"
        val recognizer = SFSpeechRecognizer(locale = NSLocale(localeIdentifier = language))
        if (!recognizer.isAvailable()) {
            PlatformLogger.w(TAG, "Speech recognition unavailable for $language")
            return HeardQuestion.Silence
        }
        val capture = if (filter) IosPcm16Capture() else null
        if (capture != null && !recognizer.supportsOnDeviceRecognition) {
            return checkThenRecognize(recognizer, capture, initialTimeoutMs, flow)
        }
        // Right after the glasses spoke, the Bluetooth input can still be switching and the
        // engine fails to start; retry with a fresh engine.
        var question: String? = null
        for (attempt in 1..3) {
            capture?.clear()
            val result = listen(recognizer, initialTimeoutMs, capture)
            if (result != MIC_FAILED) {
                question = result
                break
            }
            PlatformLogger.w(TAG, "Microphone did not start (attempt $attempt)")
            delay(500L)
        }
        PlatformLogger.i(TAG, "Question via ${IosChatPlatform.currentInputName() ?: "?"}: ${question ?: "(silence)"}")
        if (question == null) return HeardQuestion.Silence
        if (capture != null) {
            val check = IosVoiceProfile.check(capture.snapshot(), flow)
            if (!check.answer) return HeardQuestion.NotWearer(IosVoiceProfile.notWearerCue())
        }
        return HeardQuestion.Text(question)
    }

    /**
     * No on-device recognizer: record the question with the energy endpoint, check the speaker, and only then hand
     * the recording to the (server) recognizer in one piece.
     */
    private suspend fun checkThenRecognize(
        recognizer: SFSpeechRecognizer,
        capture: IosPcm16Capture,
        initialTimeoutMs: Long,
        flow: String,
    ): HeardQuestion {
        var pcm: ShortArray? = null
        var started = false
        for (attempt in 1..3) {
            capture.clear()
            val outcome = recordUtterance(capture, initialTimeoutMs)
            if (outcome != null) {
                started = true
                pcm = outcome.getOrNull()
                break
            }
            PlatformLogger.w(TAG, "Microphone did not start (attempt $attempt)")
            delay(500L)
        }
        if (!started || pcm == null) return HeardQuestion.Silence
        val check = IosVoiceProfile.check(pcm, flow)
        if (!check.answer) return HeardQuestion.NotWearer(IosVoiceProfile.notWearerCue())
        val text = recognizeRecording(recognizer, pcm)
        PlatformLogger.i(TAG, "Question (checked, then recognized) via ${IosChatPlatform.currentInputName() ?: "?"}: ${text ?: "(none)"}")
        return text?.let(HeardQuestion::Text) ?: HeardQuestion.Silence
    }

    /**
     * Records one utterance (16 kHz PCM16 into [capture]) with the question endpoint. Null: the microphone did not
     * start; a failure result: nobody spoke in time.
     */
    private suspend fun recordUtterance(capture: IosPcm16Capture, initialTimeoutMs: Long): Result<ShortArray>? {
        val chunks = Channel<ShortArray>(Channel.UNLIMITED)
        val engine = AVAudioEngine()
        val input = engine.inputNode
        input.installTapOnBus(0u, bufferSize = 1024u, format = input.outputFormatForBus(0u)) { buffer, _ ->
            if (buffer != null) chunks.trySend(capture.append(buffer))
        }
        engine.prepare()
        if (!engine.startAndReturnError(null)) {
            input.removeTapOnBus(0u)
            return null
        }
        try {
            val endpoint = QuestionEndpoint(
                onsetTimeoutMs = initialTimeoutMs,
                silenceMs = COMPLETE_SILENCE_MS,
                resourceLimitMs = MAX_QUESTION_MS,
            )
            val started = TimeSource.Monotonic.markNow()
            var pending = ShortArray(0)
            val frame = SpeakerMath.FRAME_SAMPLES
            while (true) {
                val chunk = withTimeoutOrNull(1_000) { chunks.receive() } ?: return Result.failure(IllegalStateException("stalled"))
                pending += chunk
                var offset = 0
                while (pending.size - offset >= frame) {
                    val voiced = PcmEnergy.rms(pending, offset, frame) >= SpeakerMath.VOICED_RMS
                    offset += frame
                    when (endpoint.advance(voiced, frame * 1000L / SpeakerMath.SAMPLE_RATE, started.elapsedNow().inWholeMilliseconds)) {
                        QuestionEndpoint.Decision.CONTINUE -> Unit
                        QuestionEndpoint.Decision.NO_SPEECH -> return Result.failure(IllegalStateException("no speech"))
                        QuestionEndpoint.Decision.COMPLETE,
                        QuestionEndpoint.Decision.LIMIT_REACHED -> return Result.success(capture.snapshot())
                    }
                }
                pending = pending.copyOfRange(offset, pending.size)
            }
        } finally {
            engine.stop()
            input.removeTapOnBus(0u)
            chunks.close()
        }
    }

    /** Recognizes a finished recording (16 kHz PCM16) in one request; null when nothing was recognized. */
    private suspend fun recognizeRecording(recognizer: SFSpeechRecognizer, pcm: ShortArray): String? {
        val format = AVAudioFormat(standardFormatWithSampleRate = SpeakerMath.SAMPLE_RATE.toDouble(), channels = 1u)
        val buffer = AVAudioPCMBuffer(pCMFormat = format, frameCapacity = pcm.size.toUInt()) ?: return null
        buffer.frameLength = pcm.size.toUInt()
        val channel = buffer.floatChannelData?.get(0) ?: return null
        pcm.forEachIndexed { i, s -> channel[i] = s / 32768f }
        val request = SFSpeechAudioBufferRecognitionRequest()
        request.shouldReportPartialResults = false
        request.appendAudioPCMBuffer(buffer)
        request.endAudio()
        return withTimeoutOrNull(MAX_QUESTION_MS) {
            suspendCancellableCoroutine { continuation ->
                val task = recognizer.recognitionTaskWithRequest(request) { result, error ->
                    if (!continuation.isActive) return@recognitionTaskWithRequest
                    if (result?.isFinal() == true || error != null) {
                        continuation.resume(result?.bestTranscription?.formattedString?.trim()?.takeIf { it.isNotEmpty() })
                    }
                }
                continuation.invokeOnCancellation { task.cancel() }
            }
        }
    }

    private suspend fun listen(recognizer: SFSpeechRecognizer, initialTimeoutMs: Long, capture: IosPcm16Capture?): String? =
        suspendCancellableCoroutine { continuation ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val engine = AVAudioEngine()
            val request = SFSpeechAudioBufferRecognitionRequest()
            request.shouldReportPartialResults = true
            if (recognizer.supportsOnDeviceRecognition) request.requiresOnDeviceRecognition = true
            var task: SFSpeechRecognitionTask? = null
            var latest = ""
            var silenceJob: Job? = null
            var finished = false

            fun finish() {
                if (finished) return
                finished = true
                silenceJob?.cancel()
                engine.stop()
                engine.inputNode.removeTapOnBus(0u)
                request.endAudio()
                task?.cancel()
                scope.launch {
                    if (continuation.isActive) continuation.resume(latest.trim().takeIf { it.isNotEmpty() })
                }
            }

            val input = engine.inputNode
            input.installTapOnBus(0u, bufferSize = 1024u, format = input.outputFormatForBus(0u)) { buffer, _ ->
                if (buffer != null) {
                    request.appendAudioPCMBuffer(buffer)
                    // The same audio, kept for the "Answer only my voice" check.
                    capture?.append(buffer)
                }
            }
            engine.prepare()
            if (!engine.startAndReturnError(null)) {
                input.removeTapOnBus(0u)
                continuation.resume(MIC_FAILED)
                return@suspendCancellableCoroutine
            }
            task = recognizer.recognitionTaskWithRequest(request) { result, error ->
                scope.launch {
                    if (finished) return@launch
                    val text = result?.bestTranscription?.formattedString.orEmpty()
                    if (text.isNotBlank() && text != latest) {
                        latest = text
                        silenceJob?.cancel()
                        silenceJob = scope.launch {
                            delay(COMPLETE_SILENCE_MS)
                            finish()
                        }
                    }
                    if (result?.isFinal() == true || error != null) finish()
                }
            }
            scope.launch {
                delay(initialTimeoutMs)
                if (latest.isBlank()) finish()
            }
            scope.launch {
                delay(MAX_QUESTION_MS)
                finish()
            }
            continuation.invokeOnCancellation { scope.launch { finish() } }
        }

    private suspend fun requestSpeechAuthorization(): Boolean = suspendCancellableCoroutine { continuation ->
        SFSpeechRecognizer.requestAuthorization { status ->
            if (continuation.isActive) {
                continuation.resume(status == SFSpeechRecognizerAuthorizationStatus.SFSpeechRecognizerAuthorizationStatusAuthorized)
            }
        }
    }
}

/**
 * Speaks an LLM reply while it is generated (Android: StreamingSpeechSessionManager): the
 * shared [StreamingSpeechChunker] picks the chunks and AVSpeechSynthesizer queues them.
 */
class IosStreamingSpeech(
    /** Runs once before the first chunk is spoken (e.g. switching the glasses to "speaking"). */
    private val beforeFirstChunk: suspend () -> Unit = {},
) : AssistantSpeechStream {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var idleJob: Job? = null
    private val pendingChunks = mutableListOf<String>()
    private var gate: Job? = null
    private val chunker = StreamingSpeechChunker { chunk ->
        // Chunks wait until beforeFirstChunk finished, so glasses state sounds never overlap speech.
        val opened = gate
        if (opened != null && opened.isCompleted) {
            IosChatPlatform.enqueueSpeech(chunk)
        } else {
            pendingChunks += chunk
            if (opened == null) {
                gate = scope.launch {
                    runCatching { beforeFirstChunk() }
                    pendingChunks.forEach(IosChatPlatform::enqueueSpeech)
                    pendingChunks.clear()
                }
            }
        }
    }

    /** Appends a token delta from the model. */
    override fun append(text: String) {
        chunker.append(text)
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(
                if (chunker.isFirstChunkPending) StreamingSpeechChunker.FIRST_IDLE_FLUSH_MS
                else StreamingSpeechChunker.NORMAL_IDLE_FLUSH_MS,
            )
            chunker.flushIdle()
        }
    }

    /** Speaks whatever is left and waits until the glasses finished talking. */
    override suspend fun finish() {
        idleJob?.cancel()
        chunker.finish()
        gate?.join()
        IosChatPlatform.awaitSpeechDone()
    }

    override fun cancel() {
        idleJob?.cancel()
        gate?.cancel()
        pendingChunks.clear()
        chunker.reset()
        IosChatPlatform.stopSpeaking()
    }
}
