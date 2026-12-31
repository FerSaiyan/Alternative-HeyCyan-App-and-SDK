package com.fersaiyan.cyanbridge.plugins.livecaptionrelay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.fersaiyan.cyanbridge.plugins.PluginSessions
import com.fersaiyan.cyanbridge.plugins.PluginTextModel
import com.fersaiyan.cyanbridge.plugins.PluginTurns
import com.fersaiyan.cyanbridge.plugins.speech.PluginSpeechInterpreter
import com.fersaiyan.cyanbridge.plugins.speech.PluginSpeechMode
import com.fersaiyan.cyanbridge.plugins.speech.PluginSpeechSource
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.plugins.PluginTranslation
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridge
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerLabel
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerLabelPolicy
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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Provides live phone captions from the selected Android microphone or connected glasses mic. Only other people are
 * captioned when a voice profile is enrolled (SpeakerLabelPolicy.caption, owner 2026-12-07). On Local Models the
 * service records utterances itself and Parakeet (8 GB+ RAM tier) or Gemma audio hears them (PluginSpeechMode, owner
 * 2026-12-06); on Pro the same utterances go to the relay's speech-to-text model the user chose (owner 2026-12-11);
 * with Tasker, Android's recognizer (labelled on Android 13+, PluginPhraseRecognizers).
 *
 * Glasses questions (owner 2026-12-08, PluginQuestionPause): on both paths captions pause while one runs (the capture
 * stops and releases the microphone; no model turn starts and a running one is stopped; nothing is shown on the
 * glasses) and resume on their own after it. A phrase heard before the question is captioned after it ([turns]).
 */
class LiveCaptionRelayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val captionStore = LiveCaptionRelayStore()
    private val translating = AtomicBoolean(false)
    /** Model turns and captions wait while a glasses question holds the plugins; a stopped turn runs again after it. */
    private val turns = PluginTurns(FLOW)
    private var voiceRecognizer: PluginPhraseRecognizer? = null
    /** Choosing the recognizer (labelled or not) takes a moment; a stop meanwhile cancels it. */
    private var startJob: Job? = null
    // Local Models and Pro: the microphone as utterances, transcribed by Parakeet, Gemma or the cloud (PluginSpeechMode), in order.
    private var speechSource: PluginSpeechSource? = null
    private var interpreter: PluginSpeechInterpreter? = null
    private var utterances: Channel<ShortArray>? = null

    override fun onCreate() {
        super.onCreate()
        LiveCaptionRelayNotificationHelper.ensureChannel(this)
        captionStore.load(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startCaptioning()
            ACTION_STOP -> stopCaptioning()
            null -> stopSelf()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        glasses.close()
        PluginSessions.end(NativePluginIds.LIVE_CAPTION_RELAY)
        voiceRecognizer?.stop()
        speechSource?.stop()
        utterances?.close()
        interpreter?.close()
        scope.cancel()
        super.onDestroy()
    }

    private fun startCaptioning() {
        if (voiceRecognizer != null || speechSource != null || startJob?.isActive == true) return
        if (!startPluginVoiceForeground(
                service = this,
                notificationId = LiveCaptionRelayNotificationHelper.NOTIFICATION_ID,
                notification = LiveCaptionRelayNotificationHelper.buildNotification(this, "Starting live captions..."),
            )
        ) {
            Log.w(TAG, "Missing microphone or notification permission")
            stopSelf()
            return
        }

        val sourceLanguage = LiveCaptionRelayPreferences.getSourceLanguage(this)
        startJob = scope.launch(Dispatchers.Main) {
            val mode = PluginSpeechMode.choose(this@LiveCaptionRelayService, sourceLanguage)
            Log.i(TAG, "Speech mode $mode (source $sourceLanguage)")
            if (mode != PluginSpeechMode.ANDROID) {
                startLocalSpeech(mode, sourceLanguage)
                return@launch
            }
            // With a voice profile (Android 13+), the wearer's own phrases are not captioned (SpeakerLabelPolicy.caption).
            val recognizer = PluginPhraseRecognizers.create(
                context = this@LiveCaptionRelayService,
                languageTag = sourceLanguage,
                flow = "captions",
                onPartialText = { partial ->
                    // A translated caption appears once its sentence is over.
                    if (!LiveCaptionRelayPreferences.isTranslationEnabled(this@LiveCaptionRelayService)) glasses.partial(partial)
                    LiveCaptionRelayNotificationHelper.updateNotification(
                        this@LiveCaptionRelayService,
                        "Listening: ${partial.take(NOTIFICATION_TEXT_LIMIT)}",
                    )
                },
                onFinalText = { phrase ->
                    if (SpeakerLabelPolicy.caption(phrase.label)) saveCaption(phrase.text, phrase.label)
                    else Log.i(TAG, "Phrase not captioned speaker=you chars=${phrase.text.length}")
                },
                onError = { message ->
                    Log.w(TAG, message)
                    LiveCaptionRelayNotificationHelper.updateNotification(this@LiveCaptionRelayService, message)
                },
                onPauseChanged = ::onQuestionPause,
            )
            if (!recognizer.start()) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return@launch
            }
            voiceRecognizer = recognizer
            onListening()
        }
    }

    private fun onListening() {
        running = true
        glasses.open()
        PluginSessions.begin(this, NativePluginIds.LIVE_CAPTION_RELAY, com.fersaiyan.cyanbridge.R.string.plugin_voice_name_captions) {
            LiveCaptionRelayService.stop(it)
        }
        LiveCaptionRelayNotificationHelper.updateNotification(
            this,
            if (questionPaused) getString(com.fersaiyan.cyanbridge.R.string.plugin_paused_for_question) else LISTENING_TEXT,
        )
    }

    /** The capture paused for a glasses question, or listens again after it (PluginQuestionPause). */
    @Volatile private var questionPaused = false
    private val glasses = GlassesCaptions("captions", GlassesBridge.display)

    private fun onQuestionPause(paused: Boolean) {
        questionPaused = paused
        LiveCaptionRelayNotificationHelper.updateNotification(
            this,
            if (paused) getString(com.fersaiyan.cyanbridge.R.string.plugin_paused_for_question) else LISTENING_TEXT,
        )
    }

    /**
     * Local Models and Pro: utterances from [PluginSpeechSource], in order. With a voice profile (any Android version: the
     * audio is the plugin's own) the wearer's utterances are dropped before any model call; the rest are captioned
     * with their label. Main thread.
     */
    private suspend fun startLocalSpeech(mode: PluginSpeechMode, sourceLanguage: String) {
        val labels = PluginPhraseRecognizers.localSpeechLabels(this, FLOW)
        if (labels) scope.launch { PluginPhraseRecognizers.prewarm(this@LiveCaptionRelayService) }
        // A cloud transcription that failed (network, quota used up): that utterance is skipped and the reason shown.
        val heard = PluginSpeechInterpreter(this, mode, onCloudFailure = { error ->
            LiveCaptionRelayNotificationHelper.updateNotification(this, PluginSpeechInterpreter.cloudFailureText(error))
        })
        val queue = Channel<ShortArray>(capacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val source = PluginSpeechSource(
            context = this,
            onUtterance = { queue.trySend(it) },
            onError = { message -> Log.w(TAG, message); LiveCaptionRelayNotificationHelper.updateNotification(this, message) },
            onPauseChanged = ::onQuestionPause,
        )
        if (!source.start()) {
            heard.close()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        scope.launch {
            for (samples in queue) {
                runCatching { captionUtterance(heard, samples, sourceLanguage, labels) }
                    .onFailure { Log.e(TAG, "Caption of an utterance failed", it) }
            }
        }
        interpreter = heard
        speechSource = source
        utterances = queue
        Log.i(TAG, "Captions local mode=$mode labelled=$labels")
        onListening()
    }

    /** One utterance: heard in [turns] (a glasses question stops it and it runs again after it), shown after it. */
    private suspend fun captionUtterance(heard: PluginSpeechInterpreter, samples: ShortArray, sourceLanguage: String, labels: Boolean) {
        when (val caption = turns.run { hearUtterance(heard, samples, sourceLanguage, labels) }) {
            null -> Unit
            is HeardCaption.Done -> {
                turns.awaitResumed()
                withContext(Dispatchers.Main) { persistCaption(caption.entry) }
            }
            is HeardCaption.Text -> withContext(Dispatchers.Main) { saveCaption(caption.text, caption.label) }
        }
    }

    private sealed interface HeardCaption {
        class Done(val entry: CaptionEntry) : HeardCaption
        class Text(val text: String, val label: SpeakerLabel?) : HeardCaption
    }

    private suspend fun hearUtterance(heard: PluginSpeechInterpreter, samples: ShortArray, sourceLanguage: String, labels: Boolean): HeardCaption? {
        val label = if (labels) PluginPhraseRecognizers.label(this, samples, FLOW) else null
        if (!SpeakerLabelPolicy.caption(label)) {
            Log.i(TAG, "Utterance not captioned speaker=you samples=${samples.size}")
            return null
        }
        val target = LiveCaptionRelayPreferences.getTargetLanguage(this)
        if (heard.mode == PluginSpeechMode.GEMMA_AUDIO && LiveCaptionRelayPreferences.isTranslationEnabled(this)) {
            // One Gemma turn gives both lines (transcript, then translation).
            val both = heard.translateAudio(samples, sourceLanguage, target) ?: return null
            return HeardCaption.Done(
                CaptionEntry(
                    timestampMs = System.currentTimeMillis(),
                    originalText = both.original ?: both.translated,
                    translatedText = both.translated,
                    sourceLanguage = sourceLanguage,
                    targetLanguage = target,
                    confidence = 0f,
                    speaker = SpeakerLabelPolicy.stored(label),
                ),
            )
        }
        return heard.transcribe(samples, sourceLanguage)?.let { HeardCaption.Text(it, label) }
    }

    private fun stopCaptioning() {
        startJob?.cancel()
        startJob = null
        voiceRecognizer?.stop()
        voiceRecognizer = null
        speechSource?.stop()
        speechSource = null
        utterances?.close()
        utterances = null
        interpreter?.close()
        interpreter = null
        running = false
        glasses.close()
        PluginSessions.end(NativePluginIds.LIVE_CAPTION_RELAY)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** A caption from a phrase; shown (and translated) only while no glasses question holds the plugins. */
    private fun saveCaption(text: String, label: SpeakerLabel? = null) {
        val speaker = SpeakerLabelPolicy.stored(label)
        val sourceLanguage = LiveCaptionRelayPreferences.getSourceLanguage(this)
        fun untranslated() = CaptionEntry(
            timestampMs = System.currentTimeMillis(),
            originalText = text,
            translatedText = null,
            sourceLanguage = sourceLanguage,
            targetLanguage = null,
            confidence = 0f,
            speaker = speaker,
        )
        if (!LiveCaptionRelayPreferences.isTranslationEnabled(this) || !translating.compareAndSet(false, true)) {
            val caption = untranslated()
            scope.launch(Dispatchers.Main) {
                turns.awaitResumed()
                persistCaption(caption)
            }
            return
        }
        scope.launch {
            try {
                val targetLanguage = LiveCaptionRelayPreferences.getTargetLanguage(this@LiveCaptionRelayService)
                val translated = turns.run { translateCaption(text, sourceLanguage, targetLanguage) }
                turns.awaitResumed()
                persistCaption(
                    CaptionEntry(
                        timestampMs = System.currentTimeMillis(),
                        originalText = text,
                        translatedText = translated,
                        sourceLanguage = sourceLanguage,
                        targetLanguage = targetLanguage,
                        confidence = 0f,
                        speaker = speaker,
                    ),
                )
            } catch (error: Throwable) {
                if (error is kotlin.coroutines.cancellation.CancellationException) throw error
                Log.e(TAG, "Caption processing failed", error)
                turns.awaitResumed()
                persistCaption(untranslated())
            } finally {
                translating.set(false)
            }
        }
    }

    private fun persistCaption(caption: CaptionEntry) {
        captionStore.addCaption(caption, LiveCaptionRelayPreferences.getMaxHistory(this))
        captionStore.persist(this, LiveCaptionRelayPreferences.getMaxHistory(this))
        val displayText = caption.translatedText ?: caption.originalText
        LiveCaptionRelayNotificationHelper.updateNotification(
            this,
            "Caption: ${displayText.take(NOTIFICATION_TEXT_LIMIT)}",
        )
        glasses.final(displayText, caption.originalText, caption.sourceLanguage, caption.targetLanguage)
    }

    private suspend fun translateCaption(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
    ): String? {
        val customPrompt = LiveCaptionRelayPreferences.getCustomPrompt(this)
        val prompt = buildString {
            append("Translate this live caption from $sourceLanguage to $targetLanguage. ")
            append("Return only the translated caption. Caption: \"$text\". ")
            if (customPrompt.isNotBlank()) append("Additional instructions: $customPrompt")
        }
        return PluginTextModel.complete(
            context = this,
            chatIdPrefix = "live_caption",
            prompt = prompt,
            cloudModelId = LiveCaptionRelayPreferences.getCloudModelId(this),
        ).fold(
            onSuccess = { PluginTranslation.cleanReply(it) },
            onFailure = { error ->
                Log.e(TAG, "Caption translation failed", error)
                null
            },
        )
    }

    companion object {
        /** True while the service listens (its recognizer started); voice commands and the shortcut read it. */
        @Volatile private var running = false

        fun isRunning(): Boolean = running

        private const val TAG = "LiveCaptionRelay"
        private const val FLOW = "captions"
        private const val NOTIFICATION_TEXT_LIMIT = 100
        private const val LISTENING_TEXT = "Listening for speech..."

        const val ACTION_START = "com.fersaiyan.cyanbridge.ACTION_START_CAPTION"
        const val ACTION_STOP = "com.fersaiyan.cyanbridge.ACTION_STOP_CAPTION"

        fun start(context: Context) {
            startPluginVoiceService(
                context,
                Intent(context, LiveCaptionRelayService::class.java).setAction(ACTION_START),
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, LiveCaptionRelayService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
