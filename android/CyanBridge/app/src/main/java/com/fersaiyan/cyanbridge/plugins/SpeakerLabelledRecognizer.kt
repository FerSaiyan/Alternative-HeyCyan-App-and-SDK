package com.fersaiyan.cyanbridge.plugins

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.annotation.RequiresApi
import com.fersaiyan.cyanbridge.ai.speaker.PhraseAudioBuffer
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerLabel
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerLabelPolicy
import com.fersaiyan.cyanbridge.ai.speaker.VoiceProfile
import com.fersaiyan.cyanbridge.ai.transcription.OfflineQuestionTranscriber
import com.fersaiyan.cyanbridge.audio.AudioSessionCoordinator
import com.fersaiyan.cyanbridge.audio.AudioSessionGrant
import com.fersaiyan.cyanbridge.audio.AudioSessionHandle
import com.fersaiyan.cyanbridge.audio.AudioSessionListener
import com.fersaiyan.cyanbridge.audio.PcmRecorder
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale

/** What Hands-Free Translator and Live Caption Relay listen with; each finished phrase may carry a speaker label. */
internal interface PluginPhraseRecognizer {
    /** True when phrases carry [PluginPhrase.label] and [PluginPhrase.audio] (else every phrase is unlabelled). */
    val labelled: Boolean get() = false

    fun start(): Boolean
    fun stop()

    /** Feeds silence instead of the microphone for [ms] (the app's own loudspeaker output must not be recognized). */
    fun muteInput(ms: Long) = Unit
}

/** One finished phrase: [audio] (16 kHz PCM16) only from the labelled recognizer. */
internal class PluginPhrase(val text: String, val label: SpeakerLabel?, val audio: ShortArray?)

internal object PluginPhraseRecognizers {
    private const val TAG = "PluginPhraseRecognizer"
    /** A phrase is shown without a label rather than late. */
    private const val LABEL_TIMEOUT_MS = 2_000L

    /**
     * Local Models (plugins/speech, PluginSpeechSource): the plugin has each utterance's audio itself, so phrases are
     * labelled whenever a voice profile is enrolled ([SpeakerLabelPolicy.labelsEnabledOnLocalSpeech]), on any Android
     * version. The caller warms the profile ([prewarm]) when it is.
     */
    suspend fun localSpeechLabels(context: Context, flow: String): Boolean {
        val app = context.applicationContext
        val enrolled = withContext(Dispatchers.IO) { VoiceProfile.isEnrolled(app) }
        val on = SpeakerLabelPolicy.labelsEnabledOnLocalSpeech(enrolled)
        Log.i(TAG, "SPEAKER_GATE flow=$flow labels=$on path=local")
        return on
    }

    suspend fun prewarm(context: Context) {
        runCatching { VoiceProfile.prewarm(context.applicationContext) }.onFailure { Log.w(TAG, "Voice profile not warmed: ${it.message}") }
    }

    /** "You", "Other" or no label for one phrase's 16 kHz audio (the voice profile's check, at most 2 s). Numbers only in the log. */
    suspend fun label(context: Context, pcm: ShortArray, flow: String): SpeakerLabel? {
        val check = withTimeoutOrNull(LABEL_TIMEOUT_MS) { VoiceProfile.check(context.applicationContext, pcm, flow) }
        val label = check?.let { SpeakerLabelPolicy.label(it.reason) }
        Log.i(TAG, "SPEAKER_GATE flow=$flow label=${label?.name?.lowercase() ?: "none"} reason=${check?.reason ?: "timeout"} samples=${pcm.size}")
        return label
    }

    /**
     * The labelled recognizer when a voice profile is enrolled, the phone runs Android 13+ and its on-device
     * recognizer has [languageTag] (or the phone's language) installed ([SpeakerLabelPolicy.labelsEnabled]);
     * otherwise the shared [PluginVoiceRecognizer], unchanged, with no labels. Takes up to ~3 s.
     */
    suspend fun create(
        context: Context,
        languageTag: String?,
        flow: String,
        onPartialText: (String) -> Unit,
        onFinalText: (PluginPhrase) -> Unit,
        onError: (String) -> Unit,
        /** Paused for a glasses question (true) and listening again (false), PluginQuestionPause. */
        onPauseChanged: (paused: Boolean) -> Unit = {},
    ): PluginPhraseRecognizer {
        val app = context.applicationContext
        val enrolled = withContext(Dispatchers.IO) { VoiceProfile.isEnrolled(app) }
        val locale = if (enrolled && Build.VERSION.SDK_INT >= 33) {
            val requested = languageTag?.takeIf { it.isNotBlank() } ?: Locale.getDefault().toLanguageTag()
            OfflineQuestionTranscriber(app).installedLocale(requested)
        } else null
        if (SpeakerLabelPolicy.labelsEnabled(enrolled, Build.VERSION.SDK_INT, locale != null) && locale != null &&
            Build.VERSION.SDK_INT >= 33
        ) {
            Log.i(TAG, "SPEAKER_GATE flow=$flow labels=true")
            return SpeakerLabelledRecognizer(context, locale, flow, onPartialText, onFinalText, onError, onPauseChanged)
        }
        if (enrolled) {
            Log.i(TAG, "SPEAKER_GATE flow=$flow labels=false reason=${if (Build.VERSION.SDK_INT < 33) "api_below_33" else "no_on_device_locale"}")
        }
        val plain = PluginVoiceRecognizer(
            context, languageTag, onPartialText, { onFinalText(PluginPhrase(it, null, null)) }, onError, onPauseChanged,
        )
        return object : PluginPhraseRecognizer {
            override fun start(): Boolean = plain.start()
            override fun stop() = plain.stop()
        }
    }
}

/**
 * Continuous captioning that knows who spoke: the app records the microphone itself (the same
 * [AudioSessionRequest.ContinuousRecognition] session and Bluetooth route as [PluginVoiceRecognizer]) and feeds
 * Android's on-device recognizer through [RecognizerIntent.EXTRA_AUDIO_SOURCE] as one segmented session. The
 * audio of each recognized segment ([PhraseAudioBuffer]) is checked against the voice profile and the phrase is
 * labelled "You" or "Other" ([SpeakerLabelPolicy]); uncertain or short phrases get no label. The phrase goes to the
 * caller with its label and audio (the translator re-recognizes the wearer's phrases in their own language). Logs
 * numbers only.
 *
 * Glasses questions (PluginQuestionPause, owner 2026-12-08): when one starts, recognition ends and the session is
 * closed (microphone and route released; a phrase still being spoken is dropped); recognized phrases still being
 * labelled are delivered. Once the question is over a new session starts.
 */
@RequiresApi(33)
internal class SpeakerLabelledRecognizer(
    context: Context,
    private val locale: String,
    private val flow: String,
    private val onPartialText: (String) -> Unit,
    private val onFinalText: (PluginPhrase) -> Unit,
    private val onError: (String) -> Unit,
    private val onPauseChanged: (paused: Boolean) -> Unit = {},
) : PluginPhraseRecognizer {
    override val labelled: Boolean get() = true

    /** Until this time ([SystemClock.elapsedRealtime]) the recognizer and the phrase audio get silence. */
    @Volatile private var mutedUntil = 0L

    override fun muteInput(ms: Long) {
        mutedUntil = maxOf(mutedUntil, android.os.SystemClock.elapsedRealtime() + ms)
    }
    private val appContext = context.applicationContext
    private val owner = context.javaClass.simpleName
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pauseId = "$owner@${System.identityHashCode(this)}"
    /** Started by its plugin (until [stop]); [running] = a session is open and recognition may run. */
    @Volatile private var started = false
    @Volatile private var running = false
    @Volatile private var session: AudioSessionHandle? = null
    private var inputDevice: AudioDeviceInfo? = null

    // Main thread only.
    private var recognizer: SpeechRecognizer? = null
    private var pipe: Array<ParcelFileDescriptor>? = null
    private var recorder: PcmRecorder? = null
    private var captureJob: Job? = null

    private val phraseAudio = PhraseAudioBuffer()
    private val phrases = Channel<Pair<String, ShortArray>>(Channel.UNLIMITED)
    private val restartRunnable = Runnable { startListening() }

    private val sessionListener = object : AudioSessionListener {
        override fun onSuspended() {
            handler.post {
                Log.i(TAG, "$owner pausing labelled recognition while another session uses the microphone")
                handler.removeCallbacks(restartRunnable)
                endListening()
            }
        }

        override fun onResumed() {
            handler.post { scheduleRestart(ROUTE_SETTLE_MS) }
        }
    }

    private val participant = object : PluginQuestionPause.Participant {
        override fun onPause() {
            if (!started) return
            close()
            onPauseChanged(true)
        }

        override fun onResume() {
            if (!started) return
            if (open()) onPauseChanged(false)
        }
    }

    override fun start(): Boolean {
        if (started) return true
        started = true
        // Phrases are labelled in order, one check at a time, then delivered on the main thread (also those
        // recognized just before a glasses question paused the plugin).
        scope.launch {
            for ((text, pcm) in phrases) {
                val label = labelFor(pcm)
                withContext(Dispatchers.Main) { if (started) onFinalText(PluginPhrase(text, label, pcm)) }
            }
        }
        scope.launch { VoiceProfile.prewarm(appContext) }
        if (!PluginQuestionPause.register(pauseId, participant)) {
            // A glasses question holds the plugins: recognition starts once it is over.
            onPauseChanged(true)
            return true
        }
        if (open()) return true
        stop()
        return false
    }

    /** Opens the session and starts listening on it. */
    private fun open(): Boolean {
        if (running) return true
        val handle = when (
            val grant = AudioSessionCoordinator.open(appContext, AudioSessionRequest.ContinuousRecognition(owner), sessionListener)
        ) {
            is AudioSessionGrant.Granted -> grant.handle
            is AudioSessionGrant.Denied -> {
                onError("Another voice plugin is already listening")
                return false
            }
        }
        session = handle
        running = true
        handler.post {
            val route = handle.connectRouteNow()
            inputDevice = route.inputDevice
            Log.i(TAG, "Labelled recognition route bluetooth=${route.bluetoothActive} locale=$locale")
            if (handle.isActive) handler.postDelayed(restartRunnable, ROUTE_SETTLE_MS)
        }
        return true
    }

    /** Ends listening and closes the session (microphone and route); labelling of recognized phrases goes on. */
    private fun close() {
        running = false
        val handle = session
        session = null
        handler.post {
            handler.removeCallbacks(restartRunnable)
            endListening()
        }
        handle?.close()
    }

    override fun stop() {
        started = false
        PluginQuestionPause.unregister(pauseId)
        close()
        phrases.close()
        handler.post { scope.cancel() }
    }

    private suspend fun labelFor(pcm: ShortArray): SpeakerLabel? = PluginPhraseRecognizers.label(appContext, pcm, flow)

    /** Opens the recorder, the pipe and an on-device segmented session over it. Main thread. */
    private fun startListening() {
        if (!running) return
        val handle = session?.takeIf { it.isActive } ?: return
        endListening()
        val newRecorder = try {
            handle.openRecorder(
                source = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRateHz = SAMPLE_RATE,
                bufferBytes = { minBuffer -> maxOf(minBuffer * 2, 2_560) },
                preferredDevice = inputDevice,
            )
        } catch (error: Exception) {
            onError("Microphone could not initialize")
            scheduleRestart(RETRY_DELAY_MS)
            return
        }
        if (!newRecorder.start()) {
            handle.closeRecorder(newRecorder)
            onError("Microphone could not start")
            scheduleRestart(RETRY_DELAY_MS)
            return
        }
        val newPipe = ParcelFileDescriptor.createPipe()
        val newRecognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext).also { it.setRecognitionListener(listener) }
        recorder = newRecorder
        pipe = newPipe
        recognizer = newRecognizer
        synchronized(phraseAudio) { phraseAudio.clear() }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, newPipe[0])
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_200L)
        }
        runCatching { newRecognizer.startListening(intent) }.onFailure {
            onError("Could not start speech recognition: ${it.message ?: "unknown error"}")
            endListening()
            scheduleRestart(RETRY_DELAY_MS)
            return
        }
        captureJob = scope.launch(Dispatchers.IO) {
            val samples = ShortArray(FRAME_SAMPLES)
            val bytes = ByteArray(FRAME_SAMPLES * 2)
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(newPipe[1]).use { output ->
                    while (isActive) {
                        val count = newRecorder.read(samples, 0, samples.size, blocking = true)
                        if (count < 0) break
                        if (count == 0) continue
                        // The app's own loudspeaker output (two-way translator) is never recognized or scored.
                        if (android.os.SystemClock.elapsedRealtime() < mutedUntil) samples.fill(0, 0, count)
                        synchronized(phraseAudio) { phraseAudio.append(samples, 0, count) }
                        for (i in 0 until count) {
                            bytes[2 * i] = (samples[i].toInt() and 0xff).toByte()
                            bytes[2 * i + 1] = ((samples[i].toInt() shr 8) and 0xff).toByte()
                        }
                        output.write(bytes, 0, count * 2)
                    }
                }
            } catch (closed: IOException) {
                // The session ended (pipe closed): the next session opens a new pipe.
            }
        }
    }

    /** Ends the current recognizer session, its pipe and recorder. Main thread. */
    private fun endListening() {
        captureJob?.cancel()
        captureJob = null
        recorder?.let { active -> session?.closeRecorder(active) ?: active.close() }
        recorder = null
        pipe?.forEach { runCatching { it.close() } }
        pipe = null
        recognizer?.let { active ->
            runCatching { active.cancel() }
            runCatching { active.destroy() }
        }
        recognizer = null
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            if (!running) return
            if (error !in TRANSIENT_ERRORS) onError("Speech recognition error: $error")
            scheduleRestart(if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) RETRY_DELAY_MS else RESTART_DELAY_MS)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            partialResults.bestRecognition()?.let(onPartialText)
        }

        override fun onSegmentResults(segmentResults: Bundle) {
            val text = segmentResults.bestRecognition() ?: return
            val audio = synchronized(phraseAudio) { phraseAudio.takeSegment() }
            phrases.trySend(text to audio)
        }

        override fun onResults(results: Bundle?) {
            // A segmented session reports segments; a final result (some services) is one more phrase.
            results.bestRecognition()?.let { text ->
                val audio = synchronized(phraseAudio) { phraseAudio.takeSegment() }
                phrases.trySend(text to audio)
            }
            scheduleRestart(RESTART_DELAY_MS)
        }

        override fun onEndOfSegmentedSession() {
            scheduleRestart(RESTART_DELAY_MS)
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!running || session?.isActive != true) return
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, delayMs)
    }

    private fun Bundle?.bestRecognition(): String? =
        this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf { it.isNotBlank() }

    private companion object {
        const val TAG = "SpeakerLabelledRecognizer"
        const val SAMPLE_RATE = 16_000
        const val FRAME_SAMPLES = 320
        const val ROUTE_SETTLE_MS = 350L
        const val RESTART_DELAY_MS = 250L
        const val RETRY_DELAY_MS = 1_000L

        val TRANSIENT_ERRORS = setOf(
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
            SpeechRecognizer.ERROR_CLIENT,
        )
    }
}
