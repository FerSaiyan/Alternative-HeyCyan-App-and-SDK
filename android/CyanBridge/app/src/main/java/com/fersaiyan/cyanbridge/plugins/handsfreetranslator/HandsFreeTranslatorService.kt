package com.fersaiyan.cyanbridge.plugins.handsfreetranslator

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.util.Log
import com.fersaiyan.cyanbridge.plugins.PluginSessions
import com.fersaiyan.cyanbridge.plugins.PluginTextModel
import com.fersaiyan.cyanbridge.plugins.PluginTurns
import com.fersaiyan.cyanbridge.plugins.speech.PluginSpeechInterpreter
import com.fersaiyan.cyanbridge.plugins.speech.PluginSpeechMode
import com.fersaiyan.cyanbridge.plugins.speech.PluginSpeechSource
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.plugins.PluginTranslation
import com.fersaiyan.cyanbridge.audio.TtsProgressObserver
import com.fersaiyan.cyanbridge.audio.TtsSpeaker
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridge
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerLabel
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerLabelPolicy
import com.fersaiyan.cyanbridge.ai.speaker.TranslatorPhrasePolicy
import com.fersaiyan.cyanbridge.plugins.PluginPhrase
import com.fersaiyan.cyanbridge.plugins.PluginPhraseRecognizer
import com.fersaiyan.cyanbridge.plugins.PluginPhraseRecognizers
import com.fersaiyan.cyanbridge.plugins.startPluginVoiceForeground
import com.fersaiyan.cyanbridge.plugins.startPluginVoiceService
import com.fersaiyan.cyanbridge.shared.display.GlassesCaptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Translates recognized speech from the phone or a connected Bluetooth glasses microphone.
 *
 * Who is speaking (owner 2026-12-07): with a voice profile, each phrase is labelled "You" or "Other"; the wearer's own
 * phrases are not translated by default, and "Two-way conversation" turns them into the other person's language on
 * the phone loudspeaker (TranslatorPhrasePolicy).
 *
 * How speech is heard (owner 2026-12-06): on Local Models the service records utterances itself (PluginSpeechSource)
 * and Parakeet (8 GB+ RAM tier) or Gemma audio hears them (PluginSpeechMode); on Pro (owner 2026-12-11) the same
 * utterances go to the relay's speech-to-text model the user chose (PluginSpeechMode.CLOUD); with Tasker, Android's
 * recognizer (labelled on Android 13+ with EXTRA_AUDIO_SOURCE, PluginPhraseRecognizers).
 *
 * Glasses questions (owner 2026-12-08, PluginQuestionPause): on both paths the translator pauses while one runs (its
 * capture stops and releases the microphone; its own speech stops; no model turn starts and a running one is stopped)
 * and resumes on its own after it. A phrase heard before the question is translated after it ([turns]).
 */
class HandsFreeTranslatorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val translatorStore = HandsFreeTranslatorStore()
    private val translating = AtomicBoolean(false)
    /** Model turns wait while a glasses question holds the plugins, and run again if one stopped them. */
    private val turns = PluginTurns(FLOW)
    private var voiceRecognizer: PluginPhraseRecognizer? = null
    /** Choosing the recognizer (labelled or not) takes a moment; a stop meanwhile cancels it. */
    private var startJob: Job? = null
    // Local Models and Pro: the microphone as utterances, heard by Parakeet, Gemma or the cloud (PluginSpeechMode).
    private var speechSource: PluginSpeechSource? = null
    private var interpreter: PluginSpeechInterpreter? = null
    /** Local Models: utterances are labelled You / Other (a voice profile is enrolled). */
    @Volatile private var localLabels = false
    /** Local Models, two-way: until this time ([android.os.SystemClock.elapsedRealtime]) the microphone counts as silent. */
    @Volatile private var localMutedUntil = 0L
    private var tts: TtsSpeaker? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    override fun onCreate() {
        super.onCreate()
        HandsFreeTranslatorNotificationHelper.ensureChannel(this)
        translatorStore.load(this)
        tts = TtsSpeaker(this, TAG, onInit = { _, ok ->
            Log.i(TAG, "Translation TTS initialization successful=$ok")
            if (!ok) {
                HandsFreeTranslatorNotificationHelper.updateNotification(
                    this, "Translator active; spoken output unavailable (TTS initialization failed)",
                )
            }
        }).also { speaker ->
            speaker.progressObserver = object : TtsProgressObserver {
                override fun onStart(utteranceId: String?) { Log.d(TAG, "Translation speech started") }
                override fun onDone(utteranceId: String?) { Log.d(TAG, "Translation speech finished") }
                override fun onError(utteranceId: String?, errorCode: Int?) {
                    if (errorCode == null) {
                        Log.w(TAG, "Translation speech synthesis failed")
                    } else {
                        Log.w(TAG, "Translation speech synthesis failed errorCode=$errorCode")
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startTranslation()
            ACTION_STOP -> stopTranslation()
            ACTION_TRANSLATE_PHRASE -> intent.getStringExtra(EXTRA_PHRASE)?.let { translatePhrase(it) }
            null -> stopSelf()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        glasses.close()
        PluginSessions.end(NativePluginIds.HANDS_FREE_TRANSLATOR)
        voiceRecognizer?.stop()
        speechSource?.stop()
        interpreter?.close()
        loudspeaker?.shutdown()
        mainHandler.removeCallbacksAndMessages(null)
        tts?.shutdown()
        tts = null
        scope.cancel()
        super.onDestroy()
    }

    private fun startTranslation() {
        if (voiceRecognizer != null || speechSource != null || startJob?.isActive == true) return
        if (!startPluginVoiceForeground(
                service = this,
                notificationId = HandsFreeTranslatorNotificationHelper.NOTIFICATION_ID,
                notification = HandsFreeTranslatorNotificationHelper.buildNotification(this, "Starting translator..."),
            )
        ) {
            Log.w(TAG, "Missing microphone or notification permission")
            stopSelf()
            return
        }

        val languageTag = HandsFreeTranslatorPreferences
            .getSourceLanguage(this)
            .takeIf { !HandsFreeTranslatorPreferences.isAutoDetect(this) }
        startJob = scope.launch(Dispatchers.Main) {
            val mode = PluginSpeechMode.choose(this@HandsFreeTranslatorService, languageTag)
            Log.i(TAG, "Speech mode $mode (source ${languageTag ?: "auto"})")
            if (mode != PluginSpeechMode.ANDROID) {
                startLocalSpeech(mode)
                return@launch
            }
            // With a voice profile (Android 13+), each phrase is labelled "You" or "Other" (TranslatorPhrasePolicy).
            val recognizer = PluginPhraseRecognizers.create(
                context = this@HandsFreeTranslatorService,
                languageTag = languageTag,
                flow = "translator",
                onPartialText = { partial ->
                    HandsFreeTranslatorNotificationHelper.updateNotification(
                        this@HandsFreeTranslatorService,
                        "Listening: ${partial.take(NOTIFICATION_TEXT_LIMIT)}",
                    )
                },
                onFinalText = ::onPhrase,
                onError = { message ->
                    Log.w(TAG, message)
                    HandsFreeTranslatorNotificationHelper.updateNotification(this@HandsFreeTranslatorService, message)
                },
                onPauseChanged = ::onQuestionPause,
            )
            if (!recognizer.start()) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return@launch
            }
            voiceRecognizer = recognizer
            twoWay = recognizer.labelled && HandsFreeTranslatorPreferences.isTwoWay(this@HandsFreeTranslatorService) &&
                TranslatorTwoWay.blocker(this@HandsFreeTranslatorService) == null
            if (twoWay) loudspeaker = LoudspeakerSpeech(this@HandsFreeTranslatorService)
            Log.i(TAG, "Translator labelled=${recognizer.labelled} twoWay=$twoWay")
            onListening()
        }
    }

    private fun onListening() {
        running = true
        glasses.open()
        PluginSessions.begin(this, NativePluginIds.HANDS_FREE_TRANSLATOR, com.fersaiyan.cyanbridge.R.string.plugin_voice_name_translate) {
            HandsFreeTranslatorService.stop(it)
        }
        HandsFreeTranslatorNotificationHelper.updateNotification(
            this,
            if (questionPaused) getString(com.fersaiyan.cyanbridge.R.string.plugin_paused_for_question) else LISTENING_TEXT,
        )
    }

    /** The capture paused for a glasses question, or listens again after it (PluginQuestionPause). */
    @Volatile private var questionPaused = false
    private val glasses = GlassesCaptions("translator", GlassesBridge.display)

    private fun onQuestionPause(paused: Boolean) {
        questionPaused = paused
        if (paused) {
            // The question's cue and answer own the glasses audio: a translation still being spoken stops (it was
            // already shown and stored).
            if (tts?.isSpeaking == true) {
                Log.i(TAG, "Translation speech stopped for a glasses question")
                tts?.stop()
            }
        }
        HandsFreeTranslatorNotificationHelper.updateNotification(
            this,
            if (paused) getString(com.fersaiyan.cyanbridge.R.string.plugin_paused_for_question) else LISTENING_TEXT,
        )
    }

    /**
     * Local Models and Pro: utterances from [PluginSpeechSource], labelled when a voice profile is enrolled (any Android
     * version: the audio is the plugin's own), then [onUtterance]. Main thread.
     */
    private suspend fun startLocalSpeech(mode: PluginSpeechMode) {
        localLabels = PluginPhraseRecognizers.localSpeechLabels(this, FLOW)
        if (localLabels) scope.launch { PluginPhraseRecognizers.prewarm(this@HandsFreeTranslatorService) }
        // A cloud transcription that failed (network, quota used up): that utterance is skipped and the reason shown.
        val heard = PluginSpeechInterpreter(this, mode, onCloudFailure = { error ->
            HandsFreeTranslatorNotificationHelper.updateNotification(this, PluginSpeechInterpreter.cloudFailureText(error))
        })
        val source = PluginSpeechSource(
            context = this,
            onUtterance = ::onUtterance,
            onError = { message -> Log.w(TAG, message); HandsFreeTranslatorNotificationHelper.updateNotification(this, message) },
            // Its own translation (glasses TTS, or the two-way loudspeaker and its echo) is never heard as speech.
            muted = { tts?.isSpeaking == true || android.os.SystemClock.elapsedRealtime() < localMutedUntil },
            onPauseChanged = ::onQuestionPause,
        )
        if (!source.start()) {
            heard.close()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        interpreter = heard
        speechSource = source
        twoWay = localLabels && HandsFreeTranslatorPreferences.isTwoWay(this) && TranslatorTwoWay.blocker(this) == null
        if (twoWay) loudspeaker = LoudspeakerSpeech(this)
        Log.i(TAG, "Translator local mode=$mode labelled=$localLabels twoWay=$twoWay")
        onListening()
    }

    /** Two-way conversation is on for this run (decided when listening starts). */
    @Volatile private var twoWay = false
    private var loudspeaker: LoudspeakerSpeech? = null

    /** One finished phrase: skipped, translated for the wearer, or (two-way) for the other person. */
    private fun onPhrase(phrase: PluginPhrase) {
        when (TranslatorPhrasePolicy.action(phrase.label, twoWay)) {
            TranslatorPhrasePolicy.Action.SKIP -> Log.i(TAG, "Phrase skipped speaker=you chars=${phrase.text.length}")
            TranslatorPhrasePolicy.Action.TO_WEARER -> translatePhrase(phrase.text, phrase.label)
            TranslatorPhrasePolicy.Action.TO_OTHER_PERSON -> translateForOtherPerson(phrase)
        }
    }

    /**
     * Two-way: the wearer spoke their own language, but the session recognizes the other person's. The phrase's audio
     * is recognized again in the wearer's language (on-device, [OfflineQuestionTranscriber]), translated into the other
     * person's language and spoken on the phone's loudspeaker, with the microphone muted meanwhile so that speech is
     * not translated back.
     */
    private fun translateForOtherPerson(phrase: PluginPhrase) {
        val audio = phrase.audio ?: return
        if (!translating.compareAndSet(false, true)) return
        scope.launch {
            try {
                val theirLanguage = HandsFreeTranslatorPreferences.getSourceLanguage(this@HandsFreeTranslatorService)
                val yourLanguage = HandsFreeTranslatorPreferences.getTargetLanguage(this@HandsFreeTranslatorService)
                val translation = turns.run {
                    val text = TranslatorTwoWay.recognize(this@HandsFreeTranslatorService, audio, yourLanguage)
                    if (text == null) {
                        Log.i(TAG, "Own phrase not recognized in the wearer's language; not translated")
                        null
                    } else {
                        generateTranslation(text, yourLanguage, theirLanguage, autoDetect = false)
                            ?.copy(speaker = SpeakerLabelPolicy.stored(SpeakerLabel.YOU))
                    }
                } ?: return@launch
                turns.awaitResumed()
                speakForOtherPerson(translation, theirLanguage)
            } catch (error: Throwable) {
                Log.e(TAG, "Failed to translate the wearer's phrase", error)
            } finally {
                translating.set(false)
            }
        }
    }

    /** Two-way: stores the wearer's translated phrase and speaks it on the loudspeaker with the microphone muted. */
    private suspend fun speakForOtherPerson(translation: TranslationEntry, theirLanguage: String) {
        val maxHistory = HandsFreeTranslatorPreferences.getMaxHistory(this)
        translatorStore.addTranslation(translation, maxHistory)
        translatorStore.persist(this, maxHistory)
        HandsFreeTranslatorNotificationHelper.updateNotification(
            this,
            "For them: ${translation.translatedText.take(NOTIFICATION_TEXT_LIMIT)}",
        )
        val speaker = loudspeaker ?: return
        val utterance = speaker.synthesize(translation.translatedText, TranslatorTwoWay.locale(theirLanguage)) ?: run {
            Log.w(TAG, "No speech for the other person's language")
            return
        }
        val muteMs = utterance.durationMs + TranslatorTwoWay.ECHO_TAIL_MS
        voiceRecognizer?.muteInput(muteMs)
        localMutedUntil = maxOf(localMutedUntil, android.os.SystemClock.elapsedRealtime() + muteMs)
        speaker.speak(utterance)
    }

    /**
     * One utterance on Local Models or Pro (owner 2026-12-06 routes, 2026-12-07 speaker rules): labelled when a voice
     * profile is enrolled; the wearer's own phrase is skipped before any model call by default, or (two-way) heard in
     * the wearer's language and spoken to the other person; everyone else's is Parakeet's (Pro: the cloud's) transcript
     * translated as text, or (below the 8 GB tier, zh/ja/ko) translated by Gemma straight from the audio. Utterances
     * that arrive while one is being translated are dropped, like phrases. One heard before a glasses question is translated after it.
     */
    private fun onUtterance(samples: ShortArray) {
        val heard = interpreter ?: return
        if (!translating.compareAndSet(false, true)) return
        scope.launch {
            var handedOff = false
            try {
                val target = HandsFreeTranslatorPreferences.getTargetLanguage(this@HandsFreeTranslatorService)
                when (val outcome = turns.run { hearUtterance(heard, samples, target) }) {
                    UtteranceOutcome.None -> Unit
                    is UtteranceOutcome.ForOtherPerson -> {
                        turns.awaitResumed()
                        speakForOtherPerson(outcome.translation, outcome.theirLanguage)
                    }
                    is UtteranceOutcome.Transcript -> {
                        translating.set(false)
                        handedOff = true
                        translatePhrase(outcome.text, outcome.label)
                    }
                    is UtteranceOutcome.ForWearer -> {
                        turns.awaitResumed()
                        deliver(outcome.translation)
                    }
                }
            } catch (error: Throwable) {
                Log.e(TAG, "Failed to translate an utterance", error)
            } finally {
                if (!handedOff) translating.set(false)
            }
        }
    }

    private sealed interface UtteranceOutcome {
        data object None : UtteranceOutcome
        class ForOtherPerson(val translation: TranslationEntry, val theirLanguage: String) : UtteranceOutcome
        class Transcript(val text: String, val label: SpeakerLabel?) : UtteranceOutcome
        class ForWearer(val translation: TranslationEntry) : UtteranceOutcome
    }

    /** The model work for one utterance (run in [turns]: a glasses question stops it and it runs again after it). */
    private suspend fun hearUtterance(heard: PluginSpeechInterpreter, samples: ShortArray, target: String): UtteranceOutcome {
        val label = if (localLabels) PluginPhraseRecognizers.label(this, samples, FLOW) else null
        val autoDetect = HandsFreeTranslatorPreferences.isAutoDetect(this)
        val source = HandsFreeTranslatorPreferences.getSourceLanguage(this).takeIf { !autoDetect }
        return when (TranslatorPhrasePolicy.action(label, twoWay)) {
            TranslatorPhrasePolicy.Action.SKIP -> {
                Log.i(TAG, "Utterance skipped speaker=you samples=${samples.size}")
                UtteranceOutcome.None
            }
            TranslatorPhrasePolicy.Action.TO_OTHER_PERSON -> {
                // Their language is fixed in two-way (no auto-detect); the wearer speaks the target language.
                val theirs = HandsFreeTranslatorPreferences.getSourceLanguage(this)
                val translation = if (heard.mode == PluginSpeechMode.CLOUD ||
                    heard.mode == PluginSpeechMode.PARAKEET && com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetModels.supports(target)
                ) {
                    heard.transcribe(samples, target)?.let { generateTranslation(it, target, theirs, autoDetect = false) }
                } else {
                    heard.translateAudio(samples, target, theirs)?.let { result -> localEntry(result, target, theirs) }
                }?.copy(speaker = SpeakerLabelPolicy.stored(SpeakerLabel.YOU))
                if (translation == null) {
                    Log.i(TAG, "Own utterance not heard in the wearer's language; not translated")
                    UtteranceOutcome.None
                } else {
                    UtteranceOutcome.ForOtherPerson(translation, theirs)
                }
            }
            TranslatorPhrasePolicy.Action.TO_WEARER -> if (heard.mode.transcribesFirst) {
                heard.transcribe(samples, source)?.let { UtteranceOutcome.Transcript(it, label) } ?: UtteranceOutcome.None
            } else {
                heard.translateAudio(samples, source, target)
                    ?.let { UtteranceOutcome.ForWearer(localEntry(it, source ?: "auto", target).copy(speaker = SpeakerLabelPolicy.stored(label))) }
                    ?: UtteranceOutcome.None
            }
        }
    }

    private fun localEntry(result: PluginSpeechInterpreter.Heard, source: String, target: String) = TranslationEntry(
        timestampMs = System.currentTimeMillis(),
        originalText = result.original.orEmpty(),
        translatedText = result.translated,
        sourceLanguage = source,
        targetLanguage = target,
        confidence = 1f,
    )

    private fun stopTranslation() {
        startJob?.cancel()
        startJob = null
        voiceRecognizer?.stop()
        voiceRecognizer = null
        speechSource?.stop()
        speechSource = null
        interpreter?.close()
        interpreter = null
        running = false
        glasses.close()
        PluginSessions.end(NativePluginIds.HANDS_FREE_TRANSLATOR)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun translatePhrase(phrase: String, label: SpeakerLabel? = null) {
        if (!translating.compareAndSet(false, true)) return
        scope.launch {
            try {
                val sourceLanguage = HandsFreeTranslatorPreferences.getSourceLanguage(this@HandsFreeTranslatorService)
                val targetLanguage = HandsFreeTranslatorPreferences.getTargetLanguage(this@HandsFreeTranslatorService)
                val autoDetect = HandsFreeTranslatorPreferences.isAutoDetect(this@HandsFreeTranslatorService)
                // A phrase heard before a glasses question is translated, spoken and shown after it.
                val translation = turns.run { generateTranslation(phrase, sourceLanguage, targetLanguage, autoDetect) }
                    ?.copy(speaker = SpeakerLabelPolicy.stored(label))
                if (translation != null) {
                    turns.awaitResumed()
                    deliver(translation)
                }
            } catch (error: Throwable) {
                Log.e(TAG, "Failed to translate speech", error)
                HandsFreeTranslatorNotificationHelper.updateNotification(
                    this@HandsFreeTranslatorService,
                    "Translation failed. Check your AI connection.",
                )
            } finally {
                translating.set(false)
            }
        }
    }

    /** Stores, speaks (when chosen, always in two-way) and shows a translation for the wearer. */
    private suspend fun deliver(translation: TranslationEntry) {
        val maxHistory = HandsFreeTranslatorPreferences.getMaxHistory(this)
        translatorStore.addTranslation(translation, maxHistory)
        translatorStore.persist(this, maxHistory)
        // Two-way: the other person's words are always spoken into the wearer's ear.
        if (twoWay || HandsFreeTranslatorPreferences.isSpeakTranslation(this)) {
            val text = translation.translatedText
            val language = translation.targetLanguage
            // A translation can finish before Android binds the TTS engine.
            // Keep the newest phrase instead of silently showing text only.
            if (tts?.isInitialized == false) Log.i(TAG, "Translation speech queued until TTS initialization")
            tts?.whenReady { mainHandler.post { speakTranslation(text, language) } }
        }
        HandsFreeTranslatorNotificationHelper.updateNotification(
            this,
            "Translation: ${translation.translatedText.take(NOTIFICATION_TEXT_LIMIT)}",
        )
        glasses.final(translation.translatedText, translation.originalText, translation.sourceLanguage, translation.targetLanguage)
    }

    private suspend fun generateTranslation(
        phrase: String,
        sourceLanguage: String,
        targetLanguage: String,
        autoDetect: Boolean,
    ): TranslationEntry? {
        // RAG profile NONE: translation uses only the current phrase and language settings.
        val customPrompt = HandsFreeTranslatorPreferences.getCustomPrompt(this)
        val prompt = buildString {
            append("Translate the following speech. ")
            if (autoDetect) append("Auto-detect its source language. ") else append("Source language: $sourceLanguage. ")
            append("Target language: $targetLanguage. ")
            append("Return only the translation. Speech: \"$phrase\". ")
            if (customPrompt.isNotBlank()) append("Additional instructions: $customPrompt")
        }
        return PluginTextModel.complete(
            context = this,
            chatIdPrefix = "translator",
            prompt = prompt,
            cloudModelId = HandsFreeTranslatorPreferences.getCloudModelId(this),
        ).fold(
            onSuccess = { response ->
                val translated = PluginTranslation.cleanReply(response) ?: return@fold null
                TranslationEntry(
                    timestampMs = System.currentTimeMillis(),
                    originalText = phrase,
                    translatedText = translated,
                    sourceLanguage = if (autoDetect) detectLanguage(phrase) else sourceLanguage,
                    targetLanguage = targetLanguage,
                    confidence = 1f,
                )
            },
            onFailure = { error ->
                Log.e(TAG, "Translation request failed", error)
                null
            },
        )
    }

    private fun detectLanguage(text: String): String = when {
        text.matches(Regex(".*[\\u4e00-\\u9fff].*")) -> "zh"
        text.matches(Regex(".*[\\u3040-\\u309f\\u30a0-\\u30ff].*")) -> "ja"
        text.matches(Regex(".*[\\uac00-\\ud7af].*")) -> "ko"
        else -> "en"
    }

    private fun speakTranslation(text: String, language: String) {
        val engine = tts ?: return
        val locale = when (language) {
            "en" -> Locale.US
            "es" -> Locale("es", "ES")
            "fr" -> Locale.FRANCE
            "de" -> Locale.GERMANY
            "it" -> Locale.ITALY
            "pt" -> Locale("pt", "BR")
            "zh" -> Locale.CHINA
            "ja" -> Locale.JAPAN
            "ko" -> Locale.KOREA
            else -> Locale.forLanguageTag(language).takeIf { it.language.isNotBlank() } ?: Locale.US
        }
        val languageResult = engine.setLanguage(locale)
        if (languageResult == TextToSpeech.LANG_MISSING_DATA ||
            languageResult == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            Log.w(TAG, "Translation TTS language unavailable tag=$language")
            HandsFreeTranslatorNotificationHelper.updateNotification(
                this, "Translation shown; install a TTS voice for $language to hear it",
            )
            return
        }

        // PluginVoiceRecognizer already negotiates the Bluetooth microphone's
        // communication device; route synthesized speech with matching audio attributes.
        // If the glasses expose only A2DP, use the system's current media output route.
        val communicationDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.communicationDevice
        } else null
        val hasBluetoothCommunication = communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                communicationDevice?.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        val bluetoothMediaConnected = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
        }
        val usage = if (hasBluetoothCommunication || !bluetoothMediaConnected) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else AudioAttributes.USAGE_MEDIA
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .setUsage(usage)
                .build(),
        )
        Log.i(
            TAG,
            "Translation output usage=$usage communicationDevice=${communicationDevice?.type} " +
                "bluetoothMediaConnected=$bluetoothMediaConnected language=$language",
        )
        if (!engine.speak(text, "translation_utterance")) {
            Log.w(TAG, "Translation TTS speak() failed")
            HandsFreeTranslatorNotificationHelper.updateNotification(
                this, "Translation shown; speech playback failed on the selected audio route",
            )
        }
    }

    companion object {
        /** True while the service listens (its recognizer started); voice commands and the shortcut read it. */
        @Volatile private var running = false

        fun isRunning(): Boolean = running

        private const val TAG = "HandsFreeTranslator"
        private const val FLOW = "translator"
        private const val NOTIFICATION_TEXT_LIMIT = 100
        private const val LISTENING_TEXT = "Listening for speech to translate..."

        const val ACTION_START = "com.fersaiyan.cyanbridge.ACTION_START_TRANSLATOR"
        const val ACTION_STOP = "com.fersaiyan.cyanbridge.ACTION_STOP_TRANSLATOR"
        const val ACTION_TRANSLATE_PHRASE = "com.fersaiyan.cyanbridge.ACTION_TRANSLATE_PHRASE"
        const val EXTRA_PHRASE = "phrase"

        fun start(context: Context) {
            startPluginVoiceService(
                context,
                Intent(context, HandsFreeTranslatorService::class.java).setAction(ACTION_START),
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, HandsFreeTranslatorService::class.java).setAction(ACTION_STOP),
            )
        }

        fun translate(context: Context, phrase: String) {
            startPluginVoiceService(
                context,
                Intent(context, HandsFreeTranslatorService::class.java)
                    .setAction(ACTION_TRANSLATE_PHRASE)
                    .putExtra(EXTRA_PHRASE, phrase),
            )
        }
    }
}
