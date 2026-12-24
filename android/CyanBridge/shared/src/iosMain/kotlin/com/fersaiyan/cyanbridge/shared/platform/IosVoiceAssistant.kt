package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.assistant.AssistantSpeechStream
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerCheck
import com.fersaiyan.cyanbridge.ai.speaker.StreamingSpeakerScorer
import com.fersaiyan.cyanbridge.shared.assistant.EarlyStartListener
import com.fersaiyan.cyanbridge.shared.assistant.HeardQuestion
import com.fersaiyan.cyanbridge.shared.assistant.SpokenLatencyFeatures
import com.fersaiyan.cyanbridge.shared.audio.QuestionEndpoint
import com.fersaiyan.cyanbridge.shared.speech.MultilingualSpeechChunker
import com.fersaiyan.cyanbridge.shared.speech.StreamingTextNormalizer
import com.fersaiyan.cyanbridge.shared.voiceprofile.IosVoiceProfile
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioEngineConfigurationChangeNotification
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatInt16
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
 * the beep and the spoken "Pergunte."/"Ask." open it like Android ([SPOKEN_QUESTION_CUE]; a follow-up gets the beep
 * and "Anything else?", [questionCueFor]). One capture serves both paths: [ask]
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

    /** The flow name of a question asked about a glasses photo. */
    private const val PHOTO_QUESTION = "image"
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
     * ([IosChatPlatform.questionCue], in the app language), then the microphone, like Android's QuestionMicrophone;
     * a follow-up with the beep and "Anything else?" (Android's followUpCue). A voice-command setup answer (its prompt
     * was already spoken) keeps only the tone. False: only the tone when listening starts (iOS until 2.6.0).
     */
    internal const val SPOKEN_QUESTION_CUE = true

    /**
     * What is said after the beep before listening (Android QuestionMicrophone): "Pergunte." for a question, "Mais
     * alguma coisa?" for a follow-up, nothing for a voice-command setup answer (its prompt was just spoken).
     */
    internal fun questionCueFor(followUp: Boolean, dialogue: Boolean = false): String? = when {
        !SPOKEN_QUESTION_CUE || dialogue -> null
        followUp -> IosSpokenTexts(platformLanguageTag()).followUpCue
        else -> IosChatPlatform.questionCue()
    }
    private const val TONE_MS = 120
    /** Android waits 300 ms after starting its 240 ms beep before the cue; the same gap after our 120 ms tone. */
    private const val TONE_TO_CUE_MS = 180L

    /** Screen off: after "Ask." the glasses microphone is read this long after the synthesizer's end (its echo). */
    private const val BACKGROUND_CUE_TAIL_MS = com.fersaiyan.cyanbridge.shared.glasses.HeyCyanQuestionTiming.CUE_TAIL_MS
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

    /** The last question was not recorded because the user has not allowed it: "couldn't hear" would never help. */
    var permissionMissing = false
        private set

    /** True while a question is being recorded (from its cue to the closed microphone). */
    internal var isListening = false
        private set

    private suspend fun <T> listening(block: suspend () -> T): T {
        isListening = true
        try {
            return block()
        } finally {
            isListening = false
        }
    }

    /** The question, silence, or "not the wearer" ("Answer only my voice"); see [ask]. */
    suspend fun askChecked(
        initialTimeoutMs: Long,
        flow: String = "voice",
        maxQuestionMs: Long = MAX_QUESTION_MS,
        followUp: Boolean = false,
        dialogue: Boolean = false,
    ): HeardQuestion = listening { hearQuestion(initialTimeoutMs, flow, maxQuestionMs, followUp, dialogue) }

    private suspend fun hearQuestion(
        initialTimeoutMs: Long,
        flow: String,
        maxQuestionMs: Long,
        followUp: Boolean,
        dialogue: Boolean,
    ): HeardQuestion {
        IosQuestionPhotoPrefetch.newTurn(allowed = !dialogue)
        permissionMissing = !requestSpeechAuthorization() || !IosChatPlatform.requestMicrophonePermission()
        if (permissionMissing) {
            PlatformLogger.w(TAG, "Speech recognition or microphone permission missing")
            return HeardQuestion.Silence
        }
        // The app language, as Android's on-device transcriber (QuestionMicrophone languageTag).
        val language = platformLanguageTag()
        val recognizer = SFSpeechRecognizer(locale = NSLocale(localeIdentifier = language))
        if (!recognizer.isAvailable()) {
            PlatformLogger.w(TAG, "Speech recognition unavailable for $language")
            return HeardQuestion.Silence
        }
        // EyeVue: the photo first, then the question about it; a failed photo is explained by [IosPhotoQuestionWait].
        if (flow == PHOTO_QUESTION && !followUp && !(IosGlassesVoiceStream.awaitQuestionPhoto() && IosPhotoFirst.await())) return HeardQuestion.Silence
        val filter = IosVoiceProfile.filterActive()
        // Loads the speaker model and template while the user speaks, so the check after it only embeds.
        if (filter) IosVoiceProfile.prewarm()
        // Live words would come from Apple's server here: with the filter, record first and recognize after the check.
        val checkFirst = filter && !(recognizer.supportsOnDeviceRecognition && !onDeviceRecognitionUnavailable)
        // A wake photo with the screen off closed the stream "Hey Cyan" opened: open a new one.
        val freshStream = followUp || dialogue || IosQuestionPhotoPrefetch.takeStreamReleased()
        val fullCue = questionCueFor(followUp, dialogue)
        // EyeVue: its own Bluetooth microphone first, with the app open or not; the call link only when it does not stream.
        val ownMicrophone = IosGlassesVoiceStream.preferredInForeground
        val throughGlasses =
            if (ownMicrophone) captureFromGlasses(initialTimeoutMs, maxQuestionMs, recognizer.takeUnless { checkFirst }, fullCue) else null
        // The cue was already said for the glasses' microphone: a fallback only plays the tone.
        val cue = fullCue.takeUnless { ownMicrophone }
        val spokenCue = cue != null
        val attempts = throughGlasses?.let { CaptureAttempts(it) } ?: run {
            val cueEndedAt = openQuestionMicrophone(cue)
                ?: return microphoneUnavailableInBackground("record session", recognizer, freshStream, filter, flow, cue)
            captureQuestion(initialTimeoutMs, maxQuestionMs, recognizer.takeUnless { checkFirst }, cueEndedAt, spokenCue)
        }
        if (attempts.refusedInBackground) {
            return microphoneUnavailableInBackground("audio engine input", recognizer, freshStream, filter, flow, cue)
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
        val source = if (throughGlasses != null) "the glasses over Bluetooth" else IosChatPlatform.currentInputName() ?: "?"
        PlatformLogger.i(TAG, "Question via $source: ${question ?: "(silence)"}")
        // A question about the view starts its photo here when the live words did not already.
        question?.let { IosQuestionPhotoPrefetch.onPartial(it, listening = false) }
        return question?.let(HeardQuestion::Text) ?: HeardQuestion.Silence
    }

    /**
     * The question's audio session (Play-and-record preferring the glasses' HFP microphone) and the route switch,
     * shared by [ask] and [record]; with a [cue] also the beep and that spoken cue ([questionCueFor]). Returns
     * when the cue ended (without it the tone plays when the capture starts), or null when iOS refused the record
     * session in the background.
     */
    private suspend fun openQuestionMicrophone(cue: String?): Long? {
        // EyeVue: an open call link damages a photo on its way, so the photo finishes first.
        IosGlassesVoiceStream.awaitPhotoTransfer(CALL_LINK_PHOTO_WAIT_MS)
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
        if (cue != null) {
            IosGlassesWakeSound.awaitQuiet()
            // Android: the beep, then "Ask." (or "Anything else?") on the same (HFP) route, then listening.
            if (LISTENING_TONE && playListeningTone()) delay(TONE_MS + TONE_TO_CUE_MS)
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
        cue: String? = null,
    ): HeardQuestion {
        if (IosGlassesVoiceStream.vendorAttached) {
            logBackgroundRefusal(step, "listening through the glasses microphone over Bluetooth instead")
            cue?.let { speakCueInBackground(it) }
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
            question?.let { IosQuestionPhotoPrefetch.onPartial(it, listening = false) }
            IosQuestionLatency.step(if (question == null) "Bluetooth question: transcription empty" else "Bluetooth question transcribed")
            PlatformLogger.i(TAG, "Question via the glasses over Bluetooth: ${question ?: "(silence)"}")
            return question?.let(HeardQuestion::Text) ?: HeardQuestion.Silence
        }
        logBackgroundRefusal(step, "saying \"${IosChatPlatform.openAppHint()}\" and continuing without a question")
        IosChatPlatform.speakOpenAppHint()
        return HeardQuestion.Silence
    }

    /**
     * Screen off: "Ask." (or "Anything else?") on the speech route iOS allows in the background, before the glasses'
     * microphone stream is read. The stream keeps only audio that arrives after this, so the cue is not in the question.
     */
    private suspend fun speakCueInBackground(cue: String) {
        IosGlassesWakeSound.awaitQuiet()
        PlatformLogger.i(TAG, "Question cue with the screen off: \"$cue\", then the glasses microphone")
        try {
            IosChatPlatform.speak(cue)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            PlatformLogger.w(TAG, "Screen-off question cue not spoken: ${failure.message}")
        }
        // Its last syllable still plays on the glasses after the synthesizer reports the end.
        delay(BACKGROUND_CUE_TAIL_MS)
    }

    /**
     * Screen off, for a model that hears audio: the question through the glasses' microphone over Bluetooth (iOS refuses
     * the phone's record session in the background), checked by "Answer only my voice" and written as the same WAV.
     */
    private suspend fun recordThroughGlasses(step: String, followUp: Boolean, cue: String?, filter: Boolean, flow: String): QuestionRecording {
        logBackgroundRefusal(step, "recording through the glasses microphone over Bluetooth instead")
        cue?.let { speakCueInBackground(it) }
        // A wake photo (photo questions) or a follow-up has no wake-word stream left to reuse: open a new one at once.
        val streamReleased = IosQuestionPhotoPrefetch.takeStreamReleased()
        val freshStream = followUp || flow == "image" || streamReleased
        val heard = IosGlassesVoiceStream.captureQuestion(recognizer = null, onDevice = false, useWakeStream = !freshStream)
        val pcm = heard?.speechPcm()
        if (pcm == null || pcm.isEmpty()) {
            PlatformLogger.w(TAG, "The glasses microphone over Bluetooth gave no question (audio path)")
            return QuestionRecording(null, heardSpeech = false, summary = "glasses microphone over Bluetooth: no question")
        }
        if (filter && !IosVoiceProfile.check(pcm, flow).answer) {
            PlatformLogger.i(TAG, "Bluetooth question not answered: \"Answer only my voice\" heard another voice ($flow)")
            return QuestionRecording(null, heardSpeech = true, error = IosVoiceProfile.notWearerCue())
        }
        val path = "${NSTemporaryDirectory()}cyanbridge-question-${platformCurrentTimeMillis()}.wav"
        if (!IosMediaPlatform.writeFile(path, QuestionAudio.wav(pcm))) {
            PlatformLogger.w(TAG, "Could not write the Bluetooth question recording to $path")
            return QuestionRecording(null, heardSpeech = true, error = IosSpokenTexts(platformLanguageTag()).microphoneFailed)
        }
        val summary = "glasses microphone over Bluetooth: ${pcm.size * 1000L / QuestionAudio.SAMPLE_RATE} ms"
        PlatformLogger.i(TAG, "Question recorded via the glasses over Bluetooth: $summary -> $path")
        IosQuestionLatency.step("Bluetooth question recorded")
        return QuestionRecording(path, heardSpeech = true, summary = summary)
    }

    private fun logBackgroundRefusal(step: String, then: String) {
        PlatformLogger.w(
            IosBackgroundExecution.TAG,
            "Voice question: iOS did not let the app start the microphone from the background ($step). " +
                "Now $then (${IosBackgroundExecution.describe()})",
        )
    }

    // ── Recording for a model that hears audio (AUDIO_STRAIGHT_TO_MODEL) ──

    /**
     * Records a spoken question for a model that hears it: the same session, HFP route, tone and engine retries as
     * [ask], then 16 kHz mono PCM16 into a WAV file, ended like Android's question recorder ([QuestionEndpoint]:
     * speech must start within [onsetTimeoutMs], 1.8 s of silence ends it, 120 s is an error). In the background,
     * where iOS refuses the microphone, the returned error is [IosChatPlatform.openAppHint] (the flow speaks it).
     *
     * Like Android's QuestionMicrophone, "Answer only my voice" checks the recording before it leaves this method (another
     * voice: the error is "Not your voice.", nothing is kept). With the latency features ([SpokenLatencyFeatures]) the
     * check scores the question while it is recorded, and [earlyStart] hears its tentative ends (0.5 s pauses) as WAV
     * snapshots it owns. [flow] names the check in its log ("voice", or "image" for a photo question).
     */
    internal suspend fun record(
        onsetTimeoutMs: Long,
        followUp: Boolean = false,
        earlyStart: EarlyStartListener? = null,
        flow: String = "voice",
    ): QuestionRecording = listening { recordQuestion(onsetTimeoutMs, followUp, earlyStart, flow) }

    private suspend fun recordQuestion(
        onsetTimeoutMs: Long,
        followUp: Boolean,
        earlyStart: EarlyStartListener?,
        flow: String,
    ): QuestionRecording {
        val fullCue = questionCueFor(followUp)
        if (followUp) PlatformLogger.i(TAG, "Follow-up recording (beep + \"$fullCue\")")
        if (!IosChatPlatform.requestMicrophonePermission()) {
            PlatformLogger.w(TAG, "Microphone permission missing")
            return QuestionRecording(null, heardSpeech = false, error = IosSpokenTexts(platformLanguageTag()).microphonePermission)
        }
        // As in [hearQuestion]; [IosSpokenQuestions.runPhotoQuestion] explains a failed photo.
        if (flow == PHOTO_QUESTION && !followUp && !(IosGlassesVoiceStream.awaitQuestionPhoto() && IosPhotoFirst.await())) {
            return QuestionRecording(null, heardSpeech = false, summary = "the photo failed")
        }
        val filter = IosVoiceProfile.filterActive()
        // Loads the speaker model and template while the user speaks, so the check after it only embeds.
        if (filter) IosVoiceProfile.prewarm()
        val latency = SpokenLatencyFeatures.enabled()
        val tap = RecordingTap(earlyStart.takeIf { latency }, scoreWhileRecording = filter && latency)
        // EyeVue: as in [hearQuestion], its own Bluetooth microphone first.
        val ownMicrophone = IosGlassesVoiceStream.preferredInForeground
        val throughGlasses = try {
            if (ownMicrophone) captureFromGlasses(onsetTimeoutMs, MAX_RECORDING_MS, recognizer = null, cue = fullCue, observer = tap) else null
        } catch (failure: Throwable) {
            tap.cancel()
            throw failure
        }
        val cue = fullCue.takeUnless { ownMicrophone }
        val spokenCue = cue != null
        val attempts = throughGlasses?.let { CaptureAttempts(it) } ?: run {
            val cueEndedAt = openQuestionMicrophone(cue) ?: run {
                tap.cancel()
                if (IosGlassesVoiceStream.vendorAttached) return recordThroughGlasses("record session", followUp, cue, filter, flow)
                logBackgroundRefusal("record session", "ending the question with \"${IosChatPlatform.openAppHint()}\"")
                return QuestionRecording(null, heardSpeech = false, error = IosChatPlatform.openAppHint())
            }
            try {
                captureQuestion(onsetTimeoutMs, MAX_RECORDING_MS, recognizer = null, cueEndedAt = cueEndedAt, spokenCue = spokenCue, observer = tap)
            } catch (failure: Throwable) {
                tap.cancel()
                throw failure
            }
        }
        if (attempts.refusedInBackground) {
            tap.cancel()
            if (IosGlassesVoiceStream.vendorAttached) return recordThroughGlasses("audio engine input", followUp, cue, filter, flow)
            logBackgroundRefusal("audio engine input", "ending the question with \"${IosChatPlatform.openAppHint()}\"")
            return QuestionRecording(null, heardSpeech = false, error = IosChatPlatform.openAppHint())
        }
        val texts = IosSpokenTexts(platformLanguageTag())
        val result = attempts.capture ?: return QuestionRecording(null, heardSpeech = false, error = texts.microphoneFailed).also { tap.cancel() }
        if (result.limitReached) {
            tap.cancel()
            return QuestionRecording(null, heardSpeech = true, error = texts.questionTooLong, summary = result.summary)
        }
        if (!result.energySpeech || result.pcm.isEmpty()) {
            tap.cancel()
            return QuestionRecording(null, heardSpeech = false, summary = result.summary)
        }
        if (filter) {
            // Another voice: no model, provider or server hears it (Android processRecordedQuestion).
            val started = platformElapsedRealtimeMillis()
            val check = tap.finish(result.pcm, flow) ?: IosVoiceProfile.check(result.pcm, flow)
            IosQuestionLatency.step("voice check ${if (check.answer) "passed" else "blocked"} (${check.reason}, +${platformElapsedRealtimeMillis() - started} ms)")
            if (!check.answer) {
                PlatformLogger.i(TAG, "Question not answered: \"Answer only my voice\" heard another voice ($flow)")
                return QuestionRecording(null, heardSpeech = true, error = IosVoiceProfile.notWearerCue(), summary = result.summary)
            }
        } else {
            tap.cancel()
        }
        val path = "${NSTemporaryDirectory()}cyanbridge-question-${platformCurrentTimeMillis()}.wav"
        if (!IosMediaPlatform.writeFile(path, QuestionAudio.wav(result.pcm))) {
            PlatformLogger.w(TAG, "Could not write the question recording to $path")
            return QuestionRecording(null, heardSpeech = true, error = texts.microphoneFailed)
        }
        val source = if (throughGlasses != null) "the glasses over Bluetooth" else IosChatPlatform.currentInputName() ?: "?"
        PlatformLogger.i(TAG, "Question recorded via $source: ${result.pcm.size * 1000L / QuestionAudio.SAMPLE_RATE} ms -> $path")
        return QuestionRecording(path, heardSpeech = true, summary = result.summary)
    }

    // ── The glasses' own Bluetooth microphone (EyeVue) ──

    /** Android EyevueBleMicrophone.awaitQuietLink: the cue and the microphone wait this long for a photo on its way. */
    private const val PHOTO_WAIT_MS = 3_000L

    /** The call link damages the photo, not only slows it: it waits longer. */
    private const val CALL_LINK_PHOTO_WAIT_MS = 8_000L

    /** The glasses stop their stream by themselves about 1.5 s after speech ends: a gap this long ends the question. */
    private const val STREAM_END_MS = 1_200L

    /** Without audio frames the recorder's own onset clock stands still; this one does not. */
    private const val ONSET_STREAM_GRACE_MS = 3_000L

    /**
     * One question through [IosGlassesVoiceStream]'s packet microphone (Android EyevueBleMicrophone): the tone and the
     * [cue] on the playback route iOS allows in the background too, then the stream, ended like any recording
     * ([QuestionPcmRecorder]). No call link is opened. Null when the glasses did not stream: the caller falls back.
     */
    private suspend fun captureFromGlasses(
        onsetTimeoutMs: Long,
        maxMs: Long,
        recognizer: SFSpeechRecognizer?,
        cue: String?,
        observer: QuestionPcmObserver? = null,
    ): Capture? {
        IosGlassesVoiceStream.awaitPhotoTransfer(PHOTO_WAIT_MS)
        IosRecordingGuard.usePlaybackRoute()
        if (LISTENING_TONE && playListeningTone()) delay(TONE_MS + TONE_TO_CUE_MS)
        if (cue != null) speakCueInBackground(cue) else delay(BACKGROUND_CUE_TAIL_MS)
        val buffers = Channel<ShortArray>(Channel.UNLIMITED)
        val words = recognizer?.let { LiveWords(it, onDevice = !onDeviceRecognitionUnavailable) }
        try {
            val opened = IosGlassesVoiceStream.openContinuous { bytes ->
                val samples = ShortArray(bytes.size / 2) { i ->
                    ((bytes[2 * i].toInt() and 0xFF) or (bytes[2 * i + 1].toInt() shl 8)).toShort()
                }
                words?.append(samples)
                buffers.trySend(samples)
            }
            if (!opened) {
                PlatformLogger.w(TAG, "The glasses' Bluetooth microphone gave no audio (${IosBackgroundExecution.describe()}); trying the call microphone")
                IosQuestionLatency.step("glasses microphone over Bluetooth: no audio")
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.warn(
                    com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.QUESTION, "glasses Bluetooth microphone gave no audio",
                    mapOf("state" to IosBackgroundExecution.stateName),
                )
                return null
            }
            val startedAt = platformElapsedRealtimeMillis()
            IosQuestionLatency.mark(QuestionLatencyStage.LISTENING)
            IosQuestionLatency.step("microphone open (glasses over Bluetooth)")
            observer?.onCaptureStarted()
            val recorder = QuestionPcmRecorder(QuestionAudio.SAMPLE_RATE, onsetTimeoutMs, VOICED_RMS, headSkipMs = 0L, observer = observer)
            var lastBufferAt = startedAt
            var endedBy: String? = null
            while (endedBy == null) {
                withTimeoutOrNull(POLL_MS) { buffers.receive() }?.let { chunk ->
                    lastBufferAt = platformElapsedRealtimeMillis()
                    recorder.append(chunk)
                }
                val now = platformElapsedRealtimeMillis()
                endedBy = when {
                    words != null && words.pausedFor(COMPLETE_SILENCE_MS) -> "pause after the words"
                    recorder.decision == QuestionEndpoint.Decision.COMPLETE -> "energy endpoint"
                    recorder.decision == QuestionEndpoint.Decision.LIMIT_REACHED -> "length limit"
                    recorder.decision == QuestionEndpoint.Decision.NO_SPEECH && words?.text.isNullOrBlank() -> "no speech within $onsetTimeoutMs ms"
                    recorder.heardSpeech && now - lastBufferAt >= STREAM_END_MS -> {
                        recorder.stalled("the glasses ended their stream")
                        "end of the glasses' stream"
                    }
                    !recorder.heardSpeech && words?.text.isNullOrBlank() && now - startedAt >= onsetTimeoutMs + ONSET_STREAM_GRACE_MS -> {
                        recorder.stalled("no speech in time")
                        "no speech in time"
                    }
                    now - startedAt >= maxMs -> {
                        recorder.stalled("maximum length")
                        "maximum length"
                    }
                    else -> null
                }
            }
            // Closed before the recognizer's last words: the answer's photo or speech needs the link.
            IosGlassesVoiceStream.closeContinuous()
            if (words != null && (recorder.heardSpeech || words.text.isNotBlank())) words.finish(FINAL_RESULT_GRACE_MS)
            if (words?.onDeviceUnavailable == true) onDeviceRecognitionUnavailable = true
            IosQuestionLatency.mark(QuestionLatencyStage.RECORDING_END)
            val summary = "Glasses microphone over Bluetooth ended by $endedBy after ${platformElapsedRealtimeMillis() - startedAt} ms | " +
                "${recorder.summary()} | words=\"${words?.text.orEmpty().take(80)}\""
            PlatformLogger.i(TAG, summary)
            IosQuestionLatency.step("capture ended by $endedBy")
            return Capture(
                pcm = recorder.pcm(),
                energySpeech = recorder.heardSpeech,
                text = words?.text.orEmpty(),
                limitReached = recorder.decision == QuestionEndpoint.Decision.LIMIT_REACHED,
                summary = summary,
            )
        } finally {
            IosGlassesVoiceStream.closeContinuous()
            buffers.close()
            words?.cancel()
            tonePlayer?.stop()
            tonePlayer = null
        }
    }

    /** SFSpeech fed with 16 kHz samples while they arrive. */
    private class LiveWords(recognizer: SFSpeechRecognizer, onDevice: Boolean) {
        private val request = SFSpeechAudioBufferRecognitionRequest().apply {
            shouldReportPartialResults = true
            if (onDevice && recognizer.supportsOnDeviceRecognition) requiresOnDeviceRecognition = true
        }
        private val format = AVAudioFormat(
            commonFormat = AVAudioPCMFormatInt16, sampleRate = QuestionAudio.SAMPLE_RATE.toDouble(), channels = 1u, interleaved = true,
        )
        var text = ""
            private set
        private var ended = false
        private var lastTextAt = 0L

        /** On-device recognition needs Siri or Dictation on (kLSRErrorDomain 201). */
        var onDeviceUnavailable = false
            private set

        private val task: SFSpeechRecognitionTask = recognizer.recognitionTaskWithRequest(request) { result, error ->
            val heard = result?.bestTranscription?.formattedString.orEmpty()
            if (heard.isNotBlank() && heard != text) {
                if (text.isEmpty()) IosQuestionLatency.step("first live words")
                text = heard
                lastTextAt = platformElapsedRealtimeMillis()
                IosQuestionPhotoPrefetch.onPartial(heard)
            }
            if (error != null && error.domain == "kLSRErrorDomain" && error.code == 201L) onDeviceUnavailable = true
            if (result?.isFinal() == true || error != null) ended = true
        }

        fun append(samples: ShortArray) {
            if (samples.isEmpty()) return
            val buffer = AVAudioPCMBuffer(pCMFormat = format, frameCapacity = samples.size.toUInt()) ?: return
            val channel = buffer.int16ChannelData?.get(0) ?: return
            samples.forEachIndexed { i, sample -> channel[i] = sample }
            buffer.frameLength = samples.size.toUInt()
            request.appendAudioPCMBuffer(buffer)
        }

        /** Words were heard and none came for [silenceMs], or the recognizer is done with them. */
        fun pausedFor(silenceMs: Long): Boolean =
            text.isNotBlank() && (ended || platformElapsedRealtimeMillis() - lastTextAt >= silenceMs)

        suspend fun finish(waitMs: Long) {
            request.endAudio()
            withTimeoutOrNull(waitMs) { while (!ended) delay(30L) }
        }

        fun cancel() = task.cancel()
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
        /** Sees each attempt's question while it records ([record]: early start, the voice check). */
        observer: QuestionPcmObserver? = null,
    ): CaptureAttempts {
        var switched = false
        var failures = 0
        while (failures < 3) {
            val probe = !switched && IosChatPlatform.hasOtherGlassesInput()
            val toneAtStart = LISTENING_TONE && (!spokenCue || switched)
            val captured = capture(onsetTimeoutMs, maxMs, recognizer, cueEndedAt, probeDeadInput = probe, toneAtStart = toneAtStart, observer = observer)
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
        observer: QuestionPcmObserver? = null,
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

        observer?.onCaptureStarted()
        val recorder = QuestionPcmRecorder(format.sampleRate.toInt(), onsetTimeoutMs, VOICED_RMS, skipMs, observer)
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
 * What [IosVoiceQuestion.record] does while a question records (Android QuestionMicrophone.recordingObserver): tentative
 * ends go to [earlyStart] as WAV snapshots, and with [scoreWhileRecording] the "Answer only my voice" check scores the
 * question's windows as they come in ([StreamingSpeakerScorer]). A capture attempt that starts over (another HFP input)
 * starts the scoring over, so window offsets match the recording that is kept.
 */
private class RecordingTap(
    private val earlyStart: EarlyStartListener?,
    private val scoreWhileRecording: Boolean,
) : QuestionPcmObserver {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var scorer: StreamingSpeakerScorer? = null

    override val tentativeSilenceMs: Long? = if (earlyStart != null) SpokenLatencyFeatures.TENTATIVE_SILENCE_MS else null

    override fun onCaptureStarted() {
        scorer?.cancel()
        scorer = if (scoreWhileRecording) {
            runCatching { StreamingSpeakerScorer(IosVoiceProfile.engine, scope, log = { PlatformLogger.i("VoiceProfile", it) }) }.getOrNull()
        } else {
            null
        }
    }

    override fun onPcm(samples: ShortArray) {
        scorer?.onPcm(samples)
    }

    override fun onTentativeEnd(pcm: ShortArray) {
        val listener = earlyStart ?: return
        val path = "${NSTemporaryDirectory()}cyanbridge-question-early-${platformCurrentTimeMillis()}-${pcm.size}.wav"
        if (!IosMediaPlatform.writeFile(path, QuestionAudio.wav(pcm))) {
            PlatformLogger.w("IosVoiceQuestion", "EARLY_START snapshot not written ($path)")
            return
        }
        PlatformLogger.i("IosVoiceQuestion", "EARLY_START tentative end after ${pcm.size * 1000L / QuestionAudio.SAMPLE_RATE} ms of audio")
        IosQuestionLatency.step("tentative end (early start)")
        listener.onTentativeEnd(path)
    }

    override fun onSpeechResumed() {
        PlatformLogger.i("IosVoiceQuestion", "EARLY_START speech resumed after a tentative end")
        earlyStart?.onSpeechResumed()
    }

    /** The voice check of the kept recording with the windows scored while it recorded; null without scoring. */
    suspend fun finish(pcm: ShortArray, flow: String): SpeakerCheck? = try {
        scorer?.finish(pcm, flow)
    } finally {
        scope.cancel()
    }

    fun cancel() {
        scorer?.cancel()
        scope.cancel()
    }
}

/**
 * Speaks an LLM reply while it is generated, exactly as Android's StreamingSpeechSessionManager does: the shared
 * [MultilingualSpeechChunker] (Android's chunker, with its own idle and sentence-end timers) picks the chunks, each
 * chunk is normalized for speech in the app language ([StreamingTextNormalizer]: code, links, e-mails, lists), and
 * AVSpeechSynthesizer queues them.
 */
class IosStreamingSpeech(
    /** Runs once before the first chunk is spoken (e.g. switching the glasses to "speaking"). */
    private val beforeFirstChunk: suspend () -> Unit = {},
    /** The app language: the chunks' link/code/e-mail placeholders (Android: the session's app language tag). */
    private val languageTag: String = platformLanguageTag(),
) : AssistantSpeechStream {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val pendingChunks = mutableListOf<String>()
    private var gate: Job? = null
    private val chunker = MultilingualSpeechChunker(scope = scope) { _, raw ->
        // Android SpeechQueueController.enqueueChunk: what the synthesizer says is the normalized chunk.
        val chunk = StreamingTextNormalizer.normalizeForSpeech(raw, languageTag)
        if (chunk.isNotBlank()) speakChunk(chunk)
    }.also { it.startSession(SESSION) }

    private fun speakChunk(chunk: String) {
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

    /** Appends a token delta from the model (a cumulative callback is also understood, as on Android). */
    override fun append(text: String) = chunker.append(text, SESSION)

    /** Speaks whatever is left and waits until the glasses finished talking. */
    override suspend fun finish() {
        chunker.finish(SESSION)
        gate?.join()
        IosChatPlatform.awaitSpeechDone()
    }

    override fun cancel() {
        chunker.reset()
        gate?.cancel()
        pendingChunks.clear()
        IosChatPlatform.stopSpeaking()
    }

    private companion object {
        const val SESSION = 1L
    }
}
