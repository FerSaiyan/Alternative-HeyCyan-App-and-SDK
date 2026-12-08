package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.assistant.AssistantSpeechStream
import com.fersaiyan.cyanbridge.shared.assistant.HeardQuestion
import com.fersaiyan.cyanbridge.shared.voiceprofile.IosVoiceProfile
import com.fersaiyan.cyanbridge.shared.audio.QuestionEndpoint
import com.fersaiyan.cyanbridge.shared.speech.StreamingSpeechChunker
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioEngineConfigurationChangeNotification
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPlayer
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.AVAudioSessionRouteChangeReasonKey
import platform.AVFAudio.IOBufferDuration
import platform.AVFAudio.currentRoute
import platform.AVFAudio.inputGain
import platform.AVFAudio.inputNumberOfChannels
import platform.AVFAudio.sampleRate
import platform.Foundation.NSError
import platform.Foundation.NSLocale
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.localeIdentifier
import platform.Foundation.preferredLanguages
import platform.Speech.SFSpeechAudioBufferRecognitionRequest
import platform.Speech.SFSpeechRecognitionTask
import platform.Speech.SFSpeechRecognizer
import platform.Speech.SFSpeechRecognizerAuthorizationStatus
import platform.Speech.SFSpeechURLRecognitionRequest
import kotlin.coroutines.resume
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Spoken questions from the glasses (Android: captureOptionalImageQuestionFromBluetoothMic and QuestionMicrophone).
 * The question's session prefers the glasses' HFP microphone; as soon as that input is up the microphone listens and
 * the beep and the spoken "Pergunte."/"Ask." open it like Android ([SPOKEN_QUESTION_CUE]; a follow-up gets only the
 * short tone, [LISTENING_TONE]). One capture serves both paths: [ask]
 * feeds it live to SFSpeech (the transcript path), [record] keeps it as 16 kHz PCM for a model that hears audio. Both
 * end like Android's question recorder ([QuestionEndpoint] on the audio energy); [ask] also ends
 * [COMPLETE_SILENCE_MS] after the last recognized words. Each capture logs one diagnostics line (session and route,
 * input format, buffers, levels, partial results, the recognizer's error) so a device log shows whether a "silent"
 * question had no audio or was not recognized.
 *
 * With "Answer only my voice" on ([IosVoiceProfile.filterActive]) the captured 16 kHz PCM is scored after the question
 * ends, before anything goes to a model, a provider or a server recognizer; another voice gets [HeardQuestion.NotWearer].
 * When this language has no on-device recognizer (live audio would stream to Apple's server as it is spoken), the
 * question is recorded first, checked, and only then recognized: another voice never leaves the phone.
 */
@OptIn(ExperimentalForeignApi::class)
object IosVoiceQuestion {
    /** Set after a kLSRErrorDomain 201 (Siri and Dictation off): live recognition goes to the server. */
    private var onDeviceRecognitionUnavailable = false

    private const val TAG = "IosVoiceQuestion"
    /** Android: EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS. */
    private const val COMPLETE_SILENCE_MS = 2_000L
    private const val MAX_QUESTION_MS = 20_000L
    /** The audio-direct recording stops here; [QuestionEndpoint]'s 120 s limit (an error) comes first. */
    private const val MAX_RECORDING_MS = 125_000L
    /** Energy says someone talks but no words were recognized this long after the onset window: stop listening. */
    private const val NO_WORDS_GRACE_MS = 4_000L
    /** After the capture, the recognizer gets this long for its final result when it has no words yet. */
    private const val FINAL_RESULT_GRACE_MS = 1_500L
    private const val SECOND_CHANCE_TIMEOUT_MS = 15_000L
    private const val POLL_MS = 100L
    /** No buffer from the input tap for this long: the route went away (or the engine stopped). */
    private const val TAP_STALL_MS = 3_000L
    /** Android's [QuestionEndpoint.VOICED_RMS_THRESHOLD] (-42 dBFS) on the 16 kHz PCM. */
    private const val VOICED_RMS = QuestionEndpoint.VOICED_RMS_THRESHOLD

    /**
     * A short tone (Android plays a beep) marks the microphone as soon as the HFP input is up, instead of the spoken
     * "Pergunte." (about 1.5 s more, during which nothing was heard). False restores the spoken cue before listening.
     */
    internal const val LISTENING_TONE = true
    /**
     * Android parity (owner, 2026-12-08): a question opens with the beep, then the spoken "Pergunte."/"Ask."
     * ([IosChatPlatform.questionCue], in the app language), then the microphone, like Android's QuestionMicrophone.
     * A follow-up and a voice-command setup answer (its prompt was already spoken) keep only the tone. False: only the
     * tone when listening starts (iOS until 2.6.0).
     */
    internal const val SPOKEN_QUESTION_CUE = true
    private const val TONE_MS = 120
    /** Android waits 300 ms after starting its 240 ms beep before the cue; the same gap after our 120 ms tone. */
    private const val TONE_TO_CUE_MS = 180L
    private const val TONE_VOLUME = 0.6f
    /** The tone and its echo in the glasses' microphone are kept out of the question (and its endpointing). */
    private const val TONE_SKIP_MS = TONE_MS + 200L
    /** After the spoken cue, the end of the cue can still be in the microphone path. */
    private const val SPOKEN_CUE_SKIP_MS = 150L

    /**
     * The first audio of a capture is checked for digital silence: a stale HFP input (the glasses listed twice in
     * Settings > Bluetooth) delivers zeros. Then the other HFP input is tried once, within the same question.
     */
    private const val INPUT_PROBE_MS = 600L
    private const val DIGITAL_SILENCE_DBFS = -80.0
    /** No buffer at all this long after the engine started: the input is dead too. */
    private const val INPUT_PROBE_NO_BUFFERS_MS = 1_500L

    /** The tone being played (AVAudioPlayer stops when released). */
    private var tonePlayer: AVAudioPlayer? = null
    private val toneWav: ByteArray by lazy { QuestionAudio.wav(QuestionAudio.tone(TONE_MS)) }

    /**
     * Returns the question, or null when the user stayed silent. In the background iOS normally
     * refuses to start the microphone ('!int' when activating the record session, '!rec' when
     * starting input; see IosChatPlatform). Both are tried and logged; when refused, the glasses
     * say [IosChatPlatform.openAppHint] instead of the cue and the turn goes on without a question
     * (a photo question then uses the default question).
     */
    suspend fun ask(
        initialTimeoutMs: Long,
        maxQuestionMs: Long = MAX_QUESTION_MS,
        followUp: Boolean = false,
        /** A voice-command setup answer: no early photo, and no wake-word stream to reuse with the screen off. */
        dialogue: Boolean = false,
    ): String? = (askChecked(initialTimeoutMs, "voice", maxQuestionMs, followUp, dialogue) as? HeardQuestion.Text)?.text

    /** The question, silence, or "not the wearer" ("Answer only my voice"); see [ask]. */
    suspend fun askChecked(
        initialTimeoutMs: Long,
        flow: String = "voice",
        maxQuestionMs: Long = MAX_QUESTION_MS,
        followUp: Boolean = false,
        dialogue: Boolean = false,
    ): HeardQuestion {
        IosQuestionPhotoPrefetch.newTurn(allowed = !dialogue)
        if (!requestSpeechAuthorization() || !IosChatPlatform.requestMicrophonePermission()) {
            PlatformLogger.w(TAG, "Speech recognition or microphone permission missing")
            return HeardQuestion.Silence
        }
        val language = (NSLocale.preferredLanguages.firstOrNull() as? String) ?: "en-US"
        val recognizer = SFSpeechRecognizer(locale = NSLocale(localeIdentifier = language))
        if (!recognizer.isAvailable()) {
            PlatformLogger.w(TAG, "Speech recognition unavailable for $language")
            return HeardQuestion.Silence
        }
        val filter = IosVoiceProfile.filterActive()
        // Loads the speaker model and template while the user speaks, so the check after it only embeds.
        if (filter) IosVoiceProfile.prewarm()
        // Live words would come from Apple's server here: with the filter, record first and recognize after the check.
        val checkFirst = filter && !(recognizer.supportsOnDeviceRecognition && !onDeviceRecognitionUnavailable)
        // A wake photo with the screen off closed the stream "Hey Cyan" opened: open a new one.
        val freshStream = followUp || dialogue || IosQuestionPhotoPrefetch.takeStreamReleased()
        val spokenCue = SPOKEN_QUESTION_CUE && !followUp && !dialogue
        val cueEndedAt = openQuestionMicrophone(spokenCue)
            ?: return microphoneUnavailableInBackground("record session", recognizer, freshStream, filter, flow)
        val attempts = captureQuestion(initialTimeoutMs, maxQuestionMs, recognizer.takeUnless { checkFirst }, cueEndedAt, spokenCue)
        if (attempts.refusedInBackground) {
            return microphoneUnavailableInBackground("audio engine input", recognizer, freshStream, filter, flow)
        }
        val captured = attempts.capture
        val spoke = captured != null && captured.energySpeech && captured.pcm.isNotEmpty()
        var question = captured?.text?.trim()?.takeIf { it.isNotEmpty() }
        // The check runs before the second-chance (server) transcription and before any model or provider call.
        if (filter && captured != null && (question != null || spoke)) {
            val check = IosVoiceProfile.check(captured.pcm, flow)
            if (!check.answer) {
                PlatformLogger.i(TAG, "Question not answered: \"Answer only my voice\" heard another voice")
                return HeardQuestion.NotWearer(IosVoiceProfile.notWearerCue())
            }
        }
        if (question == null && spoke) question = transcribeAgain(captured!!.pcm, recognizer)
        PlatformLogger.i(TAG, "Question via ${IosChatPlatform.currentInputName() ?: "?"}: ${question ?: "(silence)"}")
        // A question about the view starts its photo here when the live words did not already.
        question?.let { IosQuestionPhotoPrefetch.onPartial(it) }
        return question?.let(HeardQuestion::Text) ?: HeardQuestion.Silence
    }

    /**
     * The question's audio session (Play-and-record preferring the glasses' HFP microphone) and the route switch,
     * shared by [ask] and [record]; with [spokenCue] also the beep and the spoken cue ([SPOKEN_QUESTION_CUE]). Returns
     * when the cue ended (without it the tone plays when the capture starts), or null when iOS refused the record
     * session in the background.
     */
    private suspend fun openQuestionMicrophone(spokenCue: Boolean): Long? {
        val source = IosChatPlatform.configureRecordingSession()
        if (IosBackgroundExecution.isInBackground) {
            PlatformLogger.i(
                IosBackgroundExecution.TAG,
                "Voice question in the background: record session " +
                    (if (IosChatPlatform.isSessionActive) "active ($source)" else "refused '${IosChatPlatform.lastActivationError}'") +
                    " (${IosBackgroundExecution.describe()})",
            )
            if (!IosChatPlatform.isSessionActive) return null
        }
        if (source != "iPhone microphone") IosChatPlatform.awaitBluetoothInput()
        if (spokenCue) {
            // Android: the beep, then "Ask." on the same (HFP) route, then listening.
            if (LISTENING_TONE && playListeningTone()) delay(TONE_MS + TONE_TO_CUE_MS)
            val cue = IosChatPlatform.questionCue()
            PlatformLogger.i(TAG, "Question cue: beep + \"$cue\"")
            IosChatPlatform.speak(cue)
        }
        return platformElapsedRealtimeMillis()
    }

    /**
     * The phone microphone was refused in the background: listen through the glasses' own microphone over Bluetooth
     * data instead (IosGlassesVoiceStream), which iOS allows with the screen off; without such glasses, say the
     * open-the-app hint.
     */
    private suspend fun microphoneUnavailableInBackground(
        step: String,
        recognizer: SFSpeechRecognizer,
        followUp: Boolean = false,
        filter: Boolean = false,
        flow: String = "voice",
    ): HeardQuestion {
        if (IosGlassesVoiceStream.isAvailable) {
            logBackgroundRefusal(step, "listening through the glasses microphone over Bluetooth instead")
            // A follow-up has no wake-word stream to reuse: open the microphone at once (its beep is the follow-up cue).
            val heard = IosGlassesVoiceStream.captureQuestion(recognizer, onDevice = !onDeviceRecognitionUnavailable, useWakeStream = !followUp) ?: run {
                PlatformLogger.w(TAG, "The glasses microphone over Bluetooth gave no question")
                return HeardQuestion.Silence
            }
            // "Answer only my voice": checked before the second-chance (server) transcription and any model call.
            if (filter && heard.pcm.isNotEmpty() && !IosVoiceProfile.check(heard.pcm, flow).answer) {
                PlatformLogger.i(TAG, "Bluetooth question not answered: \"Answer only my voice\" heard another voice")
                return HeardQuestion.NotWearer(IosVoiceProfile.notWearerCue())
            }
            // The words heard live, else the whole recording once more (server).
            val question = heard.words.ifBlank { null } ?: transcribeAgain(heard.pcm, recognizer)
            // The question is known: start its photo now, before the closing tone (not while the glasses stream).
            question?.let { IosQuestionPhotoPrefetch.onPartial(it) }
            IosQuestionLatency.step(if (question == null) "Bluetooth question: transcription empty" else "Bluetooth question transcribed")
            PlatformLogger.i(TAG, "Question via the glasses over Bluetooth: ${question ?: "(silence)"}")
            return question?.let(HeardQuestion::Text) ?: HeardQuestion.Silence
        }
        logBackgroundRefusal(step, "continuing without a question")
        IosChatPlatform.speakOpenAppHint()
        return HeardQuestion.Silence
    }

    private fun logBackgroundRefusal(step: String, then: String) {
        PlatformLogger.w(
            IosBackgroundExecution.TAG,
            "Voice question: iOS did not let the app start the microphone from the background ($step). " +
                "Saying \"${IosChatPlatform.openAppHint()}\" and $then (${IosBackgroundExecution.describe()})",
        )
    }

    // ── Recording for a model that hears audio (AUDIO_STRAIGHT_TO_MODEL) ──

    /**
     * Records a spoken question for a model that hears it: the same session, HFP route, tone and engine retries as
     * [ask], then 16 kHz mono PCM16 into a WAV file, ended like Android's question recorder ([QuestionEndpoint]:
     * speech must start within [onsetTimeoutMs], 1.8 s of silence ends it, 120 s is an error). In the background,
     * where iOS refuses the microphone, the returned error is [IosChatPlatform.openAppHint] (the flow speaks it).
     */
    internal suspend fun record(onsetTimeoutMs: Long, followUp: Boolean = false): QuestionRecording {
        if (followUp) PlatformLogger.i(TAG, "Follow-up recording (the listening tone is the cue)")
        val spokenCue = SPOKEN_QUESTION_CUE && !followUp
        if (!IosChatPlatform.requestMicrophonePermission()) {
            PlatformLogger.w(TAG, "Microphone permission missing")
            return QuestionRecording(null, heardSpeech = false, error = IosSpokenTexts(platformLanguageTag()).microphonePermission)
        }
        val cueEndedAt = openQuestionMicrophone(spokenCue) ?: run {
            logBackgroundRefusal("record session", "ending the question")
            return QuestionRecording(null, heardSpeech = false, error = IosChatPlatform.openAppHint())
        }
        val attempts = captureQuestion(onsetTimeoutMs, MAX_RECORDING_MS, recognizer = null, cueEndedAt = cueEndedAt, spokenCue = spokenCue)
        if (attempts.refusedInBackground) {
            logBackgroundRefusal("audio engine input", "ending the question")
            return QuestionRecording(null, heardSpeech = false, error = IosChatPlatform.openAppHint())
        }
        val texts = IosSpokenTexts(platformLanguageTag())
        val result = attempts.capture ?: return QuestionRecording(null, heardSpeech = false, error = texts.microphoneFailed)
        if (result.limitReached) return QuestionRecording(null, heardSpeech = true, error = texts.questionTooLong, summary = result.summary)
        if (!result.energySpeech || result.pcm.isEmpty()) return QuestionRecording(null, heardSpeech = false, summary = result.summary)
        // "Answer only my voice": another voice's recording never reaches the model (the flow speaks the error).
        if (IosVoiceProfile.filterActive() && !IosVoiceProfile.check(result.pcm, "voice").answer) {
            PlatformLogger.i(TAG, "Recorded question not answered: \"Answer only my voice\" heard another voice")
            return QuestionRecording(null, heardSpeech = true, error = IosVoiceProfile.notWearerCue(), summary = result.summary)
        }
        val path = "${NSTemporaryDirectory()}cyanbridge-question-${platformCurrentTimeMillis()}.wav"
        if (!IosMediaPlatform.writeFile(path, QuestionAudio.wav(result.pcm))) {
            PlatformLogger.w(TAG, "Could not write the question recording to $path")
            return QuestionRecording(null, heardSpeech = true, error = texts.microphoneFailed)
        }
        PlatformLogger.i(TAG, "Question recorded via ${IosChatPlatform.currentInputName() ?: "?"}: ${result.pcm.size * 1000L / QuestionAudio.SAMPLE_RATE} ms -> $path")
        return QuestionRecording(path, heardSpeech = true, summary = result.summary)
    }

    // ── The capture both paths share ──

    /** One capture: 16 kHz PCM up to the endpoint, whether the energy gate heard speech, the recognized words. */
    private class Capture(
        val pcm: ShortArray,
        val energySpeech: Boolean,
        val text: String,
        val limitReached: Boolean,
        val summary: String,
        /** The input delivered digital silence (or nothing) at the start, and another HFP input can be tried. */
        val deadInput: Boolean = false,
    )

    private class CaptureAttempts(val capture: Capture?, val refusedInBackground: Boolean = false)

    /**
     * [capture] with its retries: a fresh engine when it did not start (the Bluetooth input can still be settling;
     * in the background iOS refuses it for good), and once per question the other HFP input when the chosen one
     * delivered digital silence (the tone plays again there). After a spoken cue ([spokenCue]) the first capture plays
     * no tone of its own.
     */
    private suspend fun captureQuestion(
        onsetTimeoutMs: Long,
        maxMs: Long,
        recognizer: SFSpeechRecognizer?,
        cueEndedAt: Long,
        spokenCue: Boolean = false,
    ): CaptureAttempts {
        var switched = false
        var failures = 0
        while (failures < 3) {
            val probe = !switched && IosChatPlatform.hasOtherGlassesInput()
            val toneAtStart = LISTENING_TONE && (!spokenCue || switched)
            val captured = capture(onsetTimeoutMs, maxMs, recognizer, cueEndedAt, probeDeadInput = probe, toneAtStart = toneAtStart)
            if (captured == null) {
                failures++
                PlatformLogger.w(TAG, "Microphone did not start (attempt $failures, ${IosBackgroundExecution.stateName})")
                // Retrying helps while the Bluetooth input switches, not against iOS's background rule.
                if (IosBackgroundExecution.isInBackground) return CaptureAttempts(null, refusedInBackground = true)
                delay(500L)
                continue
            }
            if (captured.deadInput && !switched) {
                switched = true
                if (IosChatPlatform.switchGlassesInput("digital silence on the chosen HFP input")) {
                    IosChatPlatform.awaitBluetoothInput()
                    continue
                }
            }
            return CaptureAttempts(captured)
        }
        return CaptureAttempts(null)
    }

    /** Input levels of a capture, from the raw tap samples (dBFS). */
    private class Levels {
        private var sumSquares = 0.0
        private var samples = 0L
        private var maxRms = 0.0

        fun add(chunk: ShortArray) {
            if (chunk.isEmpty()) return
            var sum = 0.0
            for (s in chunk) sum += s.toDouble() * s
            sumSquares += sum
            samples += chunk.size
            maxRms = max(maxRms, sqrt(sum / chunk.size))
        }

        val maxDbfs: Double get() = if (maxRms < 1e-9) -200.0 else 20 * log10(maxRms / 32_768.0)

        fun describe(): String = "max ${db(maxRms)} dBFS mean ${db(if (samples > 0) sqrt(sumSquares / samples) else 0.0)} dBFS"

        private fun db(rms: Double): String = if (rms < 1e-9) "-inf" else ((20 * log10(rms / 32_768.0) * 10).toLong() / 10.0).toString()
    }

    /**
     * Listens on the session's input (the glasses' HFP microphone when connected) until the endpoint. Null when the
     * engine did not start (the caller retries). With [recognizer] the audio also goes live to SFSpeech; without it
     * only the energy ends the capture. The tap converts each buffer to mono samples; resampling, endpointing and the
     * recognizer's results are handled here, on the question's (main) coroutine.
     */
    @OptIn(BetaInteropApi::class)
    private suspend fun capture(
        onsetTimeoutMs: Long,
        maxMs: Long,
        recognizer: SFSpeechRecognizer?,
        cueEndedAt: Long,
        probeDeadInput: Boolean,
        /** The listening tone marks the microphone ([LISTENING_TONE]); false after the spoken cue. */
        toneAtStart: Boolean = LISTENING_TONE,
    ): Capture? {
        val engine = AVAudioEngine()
        val input = engine.inputNode
        val format = input.outputFormatForBus(0u)
        // Without an input route (e.g. a session iOS refused) the format is 0 Hz / 0 channels and
        // installTap throws an Objective-C exception, which would end the app.
        if (format.sampleRate <= 0.0 || format.channelCount == 0u) {
            PlatformLogger.w(
                TAG,
                "No microphone input (format ${format.sampleRate} Hz, ${format.channelCount} ch, " +
                    "session active=${IosChatPlatform.isSessionActive}, ${IosBackgroundExecution.describe()}; ${describeSession()})",
            )
            return null
        }
        val skipMs = if (toneAtStart) TONE_SKIP_MS else SPOKEN_CUE_SKIP_MS
        val skipFrames = (format.sampleRate * skipMs / 1000.0).toLong()
        val request = recognizer?.let { r ->
            SFSpeechAudioBufferRecognitionRequest().also {
                it.shouldReportPartialResults = true
                // On-device needs Siri or Dictation turned on; without them it fails at once (kLSRErrorDomain 201) and
                // no live words arrive (no early photo, no word endpoint): the server recognizer then streams instead.
                if (r.supportsOnDeviceRecognition && !onDeviceRecognitionUnavailable) it.requiresOnDeviceRecognition = true
            }
        }
        val buffers = Channel<ShortArray>(Channel.UNLIMITED)
        var tapFrames = 0L // only touched on the tap's thread
        input.installTapOnBus(0u, bufferSize = 1024u, format = format) { buffer, _ ->
            if (buffer != null) {
                val start = tapFrames
                tapFrames += buffer.frameLength.toLong()
                // The tone (or the cue's tail) never reaches the recognizer.
                if (request != null && start >= skipFrames) request.appendAudioPCMBuffer(buffer)
                buffer.monoSamples()?.let { buffers.trySend(it) }
            }
        }
        engine.prepare()
        val startError = memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            if (engine.startAndReturnError(error.ptr)) null else (error.value ?: NSError.errorWithDomain("AVAudioEngine", 0, null))
        }
        if (startError != null) {
            PlatformLogger.w(
                TAG,
                "Audio engine did not start: '${audioSessionErrorName(startError.code)}' (${startError.code}) " +
                    "${startError.localizedDescription} (${IosBackgroundExecution.describe()})",
            )
            input.removeTapOnBus(0u)
            buffers.close()
            return null
        }
        val startedAt = platformElapsedRealtimeMillis()
        IosQuestionLatency.mark(QuestionLatencyStage.LISTENING)
        PlatformLogger.i(
            TAG,
            "Listening ${startedAt - cueEndedAt} ms after the route was ready: input ${format.sampleRate.toInt()} Hz " +
                "${format.channelCount} ch, ${describeSession()}, recognizer ${describeRecognizer(recognizer, request)}",
        )
        IosQuestionLatency.step("microphone open (${IosChatPlatform.currentInputName() ?: "?"})")
        val tone = toneAtStart && playListeningTone()
        val observers = observeAudioChanges(engine, startedAt)

        // Recognizer results arrive on its queue (the main queue), where this coroutine runs too.
        var text = ""
        var partials = 0
        var final = false
        var recognitionError: NSError? = null
        var lastTextAt = 0L
        val task: SFSpeechRecognitionTask? = if (recognizer != null && request != null) {
            recognizer.recognitionTaskWithRequest(request) { result, error ->
                val heard = result?.bestTranscription?.formattedString.orEmpty()
                if (heard.isNotBlank() && heard != text) {
                    text = heard
                    partials++
                    lastTextAt = platformElapsedRealtimeMillis()
                    PlatformLogger.i(TAG, "Partial #$partials +${lastTextAt - startedAt} ms: $heard")
                    if (partials == 1) IosQuestionLatency.step("first live words")
                    IosQuestionPhotoPrefetch.onPartial(heard)
                }
                if (result?.isFinal() == true) final = true
                if (error != null) {
                    recognitionError = error
                    if (error.domain == "kLSRErrorDomain" && error.code == 201L && !onDeviceRecognitionUnavailable) {
                        onDeviceRecognitionUnavailable = true
                        PlatformLogger.w(TAG, "On-device recognition unavailable (Siri and Dictation are off): live words use the server from the next question")
                    }
                }
            }
        } else {
            null
        }

        val recorder = QuestionPcmRecorder(format.sampleRate.toInt(), onsetTimeoutMs, VOICED_RMS, skipMs)
        // Levels of the tone / cue window (its echo shows the input is live) and of the question after it.
        val cueLevels = Levels()
        val levels = Levels()
        val probeLevels = Levels()
        val probeFrames = (format.sampleRate * INPUT_PROBE_MS / 1000.0).toLong()
        var framesSeen = 0L
        var probeLogged = false
        var deadInput = false
        var buffersReceived = 0
        var firstBufferAt = 0L
        var lastBufferAt = startedAt
        var endedBy = "cancelled"
        var stopped = false
        fun stopEngine() {
            if (stopped) return
            stopped = true
            engine.stop()
            input.removeTapOnBus(0u)
        }
        try {
            while (true) {
                val chunk = withTimeoutOrNull(POLL_MS) { buffers.receive() }
                val now = platformElapsedRealtimeMillis()
                if (chunk != null) {
                    buffersReceived++
                    if (firstBufferAt == 0L) firstBufferAt = now
                    lastBufferAt = now
                    if (framesSeen < skipFrames) cueLevels.add(chunk) else levels.add(chunk)
                    if (framesSeen < probeFrames) probeLevels.add(chunk)
                    framesSeen += chunk.size
                    recorder.append(chunk)
                }
                if (!probeLogged && framesSeen >= probeFrames) {
                    probeLogged = true
                    val silent = probeLevels.maxDbfs < DIGITAL_SILENCE_DBFS
                    PlatformLogger.i(
                        TAG,
                        "Input probe: first $INPUT_PROBE_MS ms ${probeLevels.describe()} on ${IosChatPlatform.currentInputName() ?: "?"}" +
                            (if (silent) " - digital silence" + (if (probeDeadInput) "; trying the other HFP input" else "") else ""),
                    )
                    deadInput = silent && probeDeadInput
                }
                val words = text.isNotBlank()
                endedBy = when {
                    deadInput -> "digital silence on this input"
                    probeDeadInput && firstBufferAt == 0L && now - startedAt >= INPUT_PROBE_NO_BUFFERS_MS -> {
                        deadInput = true
                        "no buffers from this input"
                    }
                    // A recognizer that gave up (1110 "no speech", an empty final) does not end the capture while the
                    // energy says someone talks: the second-chance transcription gets the whole question.
                    final && words -> "recognizer final result"
                    words && now - lastTextAt >= COMPLETE_SILENCE_MS -> "pause after the words"
                    recorder.decision == QuestionEndpoint.Decision.COMPLETE -> "energy endpoint"
                    recorder.decision == QuestionEndpoint.Decision.LIMIT_REACHED -> "length limit"
                    recorder.decision == QuestionEndpoint.Decision.NO_SPEECH && !words -> "no speech within ${onsetTimeoutMs} ms"
                    recognizer != null && recognitionError == null && !final && !words &&
                        now - startedAt >= onsetTimeoutMs + NO_WORDS_GRACE_MS -> "no words recognized"
                    now - lastBufferAt >= TAP_STALL_MS -> {
                        recorder.stalled("no microphone buffers for ${TAP_STALL_MS / 1000} s")
                        "microphone stalled"
                    }
                    now - startedAt >= maxMs -> {
                        recorder.stalled("maximum length")
                        "maximum length"
                    }
                    else -> null
                } ?: continue
                break
            }
            stopEngine()
            // Words still on their way: the recognizer's final result, briefly (only when someone spoke).
            if (task != null && request != null) {
                request.endAudio()
                if (!deadInput && !final && recognitionError == null && recorder.heardSpeech &&
                    (text.isBlank() || endedBy == "energy endpoint")
                ) {
                    withTimeoutOrNull(FINAL_RESULT_GRACE_MS) {
                        while (!final && recognitionError == null) delay(50L)
                    }
                }
            }
        } finally {
            stopEngine()
            buffers.close()
            task?.cancel()
            observers.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
            tonePlayer?.stop()
            tonePlayer = null
        }
        IosQuestionLatency.mark(QuestionLatencyStage.RECORDING_END)
        val endedAt = platformElapsedRealtimeMillis()
        val summary = "Capture ended by $endedBy after ${endedAt - startedAt} ms | tone=$tone | buffers=$buffersReceived, first " +
            (if (firstBufferAt > 0) "+${firstBufferAt - startedAt} ms after start (${firstBufferAt - cueEndedAt} ms after the route/cue)" else "never") +
            " | tone window ${cueLevels.describe()} | question ${levels.describe()} | ${recorder.summary()} | " +
            (if (recognizer == null) "no recognizer" else "recognizer partials=$partials final=$final error=${describeRecognitionError(recognitionError)} words=\"${text.take(80)}\"")
        PlatformLogger.i(TAG, summary)
        IosQuestionLatency.step("capture ended by $endedBy (${endedAt - startedAt} ms of audio)")
        return Capture(
            pcm = recorder.pcm(),
            energySpeech = recorder.heardSpeech,
            text = text,
            limitReached = recorder.decision == QuestionEndpoint.Decision.LIMIT_REACHED,
            summary = summary,
            deadInput = deadInput,
        )
    }

    /**
     * Live recognition found no words although the microphone heard speech: the captured audio is transcribed once
     * more from a file, letting iOS use its server recognizer (the live pass is on-device only when supported).
     */
    private suspend fun transcribeAgain(pcm: ShortArray, recognizer: SFSpeechRecognizer): String? {
        val path = "${NSTemporaryDirectory()}cyanbridge-question-retry.wav"
        if (!IosMediaPlatform.writeFile(path, QuestionAudio.wav(pcm))) return null
        val started = platformElapsedRealtimeMillis()
        val request = SFSpeechURLRecognitionRequest(uRL = NSURL.fileURLWithPath(path))
        request.shouldReportPartialResults = false
        request.requiresOnDeviceRecognition = false
        var error: NSError? = null
        val text = withTimeoutOrNull(SECOND_CHANCE_TIMEOUT_MS) {
            suspendCancellableCoroutine<String> { continuation ->
                val task = recognizer.recognitionTaskWithRequest(request) { result, failure ->
                    if (!continuation.isActive) return@recognitionTaskWithRequest
                    when {
                        result?.isFinal() == true -> continuation.resume(result.bestTranscription.formattedString)
                        failure != null -> {
                            error = failure
                            continuation.resume(result?.bestTranscription?.formattedString.orEmpty())
                        }
                    }
                }
                continuation.invokeOnCancellation { task.cancel() }
            }
        }.orEmpty().trim()
        platform.Foundation.NSFileManager.defaultManager.removeItemAtPath(path, null)
        PlatformLogger.i(
            TAG,
            "Second-chance transcription of ${pcm.size * 1000L / QuestionAudio.SAMPLE_RATE} ms (server allowed) in " +
                "${platformElapsedRealtimeMillis() - started} ms: \"$text\" error=${describeRecognitionError(error)}",
        )
        IosQuestionLatency.step(if (text.isEmpty()) "transcription: nothing heard" else "transcription ready")
        return text.ifEmpty { null }
    }

    /** The short listening tone through the session's output (the glasses' HFP speaker). */
    private fun playListeningTone(): Boolean {
        val player = AVAudioPlayer(data = toneWav.toNSData(), error = null)
        player.volume = TONE_VOLUME
        val playing = player.prepareToPlay() && player.play()
        if (playing) tonePlayer = player else PlatformLogger.w(TAG, "Listening tone did not play")
        return playing
    }

    /** Route changes and engine reconfigurations while listening (either can silence the input). */
    private fun observeAudioChanges(engine: AVAudioEngine, startedAt: Long): List<Any> {
        val center = NSNotificationCenter.defaultCenter
        val route = center.addObserverForName(AVAudioSessionRouteChangeNotification, `object` = null, queue = NSOperationQueue.mainQueue) { note ->
            val reason = (note?.userInfo?.get(AVAudioSessionRouteChangeReasonKey) as? NSNumber)?.unsignedLongValue
            PlatformLogger.w(
                TAG,
                "Route changed while listening (+${platformElapsedRealtimeMillis() - startedAt} ms, reason ${routeChangeReason(reason)}): ${describeSession()}",
            )
        }
        val configuration = center.addObserverForName(AVAudioEngineConfigurationChangeNotification, `object` = engine, queue = NSOperationQueue.mainQueue) { _ ->
            PlatformLogger.w(
                TAG,
                "Audio engine configuration changed while listening (+${platformElapsedRealtimeMillis() - startedAt} ms); the engine stopped: ${describeSession()}",
            )
        }
        return listOf(route, configuration)
    }

    private fun routeChangeReason(reason: ULong?): String = when (reason?.toInt()) {
        1 -> "new device"
        2 -> "old device unavailable"
        3 -> "category change"
        4 -> "override"
        6 -> "wake from sleep"
        7 -> "no suitable route"
        8 -> "route configuration change"
        else -> reason?.toString() ?: "?"
    }

    /** Category, mode, hardware rate, input channels and gain, I/O buffer and the route's ports. */
    private fun describeSession(): String {
        val session = AVAudioSession.sharedInstance()
        val route = session.currentRoute
        val inputs = route.inputs.filterIsInstance<AVAudioSessionPortDescription>().joinToString { "${it.portType}:${it.portName}" }
        val outputs = route.outputs.filterIsInstance<AVAudioSessionPortDescription>().joinToString { "${it.portType}:${it.portName}" }
        return "session ${session.category}/${session.mode} ${session.sampleRate.toInt()} Hz inCh=${session.inputNumberOfChannels} " +
            "gain=${session.inputGain} io=${(session.IOBufferDuration * 1000).toInt()} ms in=[$inputs] out=[$outputs]"
    }

    private fun describeRecognizer(recognizer: SFSpeechRecognizer?, request: SFSpeechAudioBufferRecognitionRequest?): String =
        if (recognizer == null || request == null) {
            "none"
        } else {
            "${recognizer.locale.localeIdentifier} available=${recognizer.isAvailable()} " +
                "supportsOnDevice=${recognizer.supportsOnDeviceRecognition} requiresOnDevice=${request.requiresOnDeviceRecognition}"
        }

    /**
     * kAFAssistantErrorDomain codes seen with live recognition: 1110 no speech detected, 1101 on-device recognition
     * failed (assets), 1107/1700 audio problems, 203 server "retry"/no speech, 209/216 cancelled.
     */
    private fun describeRecognitionError(error: NSError?): String {
        if (error == null) return "none"
        val name = when (error.code) {
            1110L -> " (no speech detected)"
            1101L -> " (on-device recognition failed)"
            203L -> " (retry / no speech)"
            216L, 209L, 301L -> " (cancelled)"
            else -> ""
        }
        return "${error.domain} ${error.code}$name ${error.localizedDescription}"
    }

    /** Channel 0 of a tap buffer as 16-bit samples (the input node delivers deinterleaved Float32). */
    private fun AVAudioPCMBuffer.monoSamples(): ShortArray? {
        val frames = frameLength.toInt()
        if (frames <= 0) return null
        val step = stride.toInt().coerceAtLeast(1)
        floatChannelData?.get(0)?.let { channel ->
            return ShortArray(frames) { i -> QuestionAudio.floatToPcm16(channel[i * step]) }
        }
        int16ChannelData?.get(0)?.let { channel ->
            return ShortArray(frames) { i -> channel[i * step] }
        }
        return null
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
        // The question's "first spoken chunk" (IosQuestionLatency) is the synthesizer starting this text.
        IosQuestionLatency.answerChunkQueued(chunk)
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
