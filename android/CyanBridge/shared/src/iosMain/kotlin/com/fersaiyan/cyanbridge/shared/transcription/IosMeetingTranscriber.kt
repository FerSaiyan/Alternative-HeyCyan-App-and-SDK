package com.fersaiyan.cyanbridge.shared.transcription

import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModelSpec
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerWindowModel
import com.fersaiyan.cyanbridge.ai.speaker.TemplateResult
import com.fersaiyan.cyanbridge.shared.ai.RelayClient
import com.fersaiyan.cyanbridge.shared.ai.RelayMedia
import com.fersaiyan.cyanbridge.shared.ai.RelayTranscribeUnavailable
import com.fersaiyan.cyanbridge.shared.billing.ProTranscriptionModels
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.platform.IosHttpTransport
import com.fersaiyan.cyanbridge.shared.platform.IosOnDeviceTranscriber
import com.fersaiyan.cyanbridge.shared.platform.IosProRouting
import com.fersaiyan.cyanbridge.shared.platform.IosProSettingsStore
import com.fersaiyan.cyanbridge.shared.platform.IosRelaySettings
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.QuestionAudio
import com.fersaiyan.cyanbridge.shared.platform.platformLanguageTag
import com.fersaiyan.cyanbridge.shared.voiceprofile.IosVoiceProfile
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import platform.AVFAudio.AVAudioFile
import platform.AVFAudio.AVAudioPCMBuffer
import platform.Foundation.NSError
import platform.Foundation.NSURL
import kotlin.math.roundToInt

/**
 * A meeting recording to text on the iPhone, Android's MeetingTranscriber order: on Pro, the speech-to-text model chosen
 * for the plugins ([ProTranscriptionModels], owner 2026-12-11): Gemini in the cloud, or Parakeet, on this iPhone
 * ([IosParakeet]) when its files are here and in the cloud otherwise (the authenticated /api/pro/transcribe, then
 * /audio-query, as Android's RelayAudioTranscriptionProvider); without Pro, Parakeet on this iPhone for its 25 languages
 * whenever its files are here, otherwise Apple's speech recognizer in short parts. With timed words (Parakeet, the relay's model) and [labelSpeakers], speaker turns
 * come from [SpeakerDiarization] over the voice-profile speaker model; the one matching the user's enrollment is "You".
 * Throws with a message for the user when nothing could be transcribed.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosMeetingTranscriber {
    class Result(val markdown: String, val plain: String, val speakers: Int, val labelled: Boolean, val engine: String)

    private enum class Engine { PARAKEET, CLOUD, APPLE }

    private val relay by lazy { RelayClient(IosRelaySettings, IosHttpTransport) }

    suspend fun transcribe(
        path: String,
        labelSpeakers: Boolean,
        timestamps: Boolean,
        onProgress: (String) -> Unit,
    ): Result = withContext(Dispatchers.Default) {
        onProgress(getString(Res.string.meeting_rec_preparing))
        val language = platformLanguageTag()
        val audio = IosAudioFile(path)
        val pro = IosProRouting.isActive
        val cloudModel = proModel(language)
        var engine = when {
            IosParakeet.canRun(language) && (!pro || ProTranscriptionModels.isParakeet(cloudModel)) -> Engine.PARAKEET
            pro -> Engine.CLOUD
            else -> Engine.APPLE
        }
        // Android's Local rule: a Local user's meeting starts Parakeet's download (unmetered network only); Pro does not.
        if (engine != Engine.PARAKEET && !pro) IosParakeet.ensureDownloadStarted(language)
        var parakeet: ParakeetPipelineHandle? = null
        if (engine == Engine.PARAKEET) {
            parakeet = runCatching { IosParakeet.open() }
                .onFailure { PlatformLogger.w(TAG, "Parakeet did not open (${it.message}); using ${if (pro) "the relay" else "Apple's recognizer"}") }
                .getOrNull()
            if (parakeet == null) engine = if (pro) Engine.CLOUD else Engine.APPLE
        }
        val chunkSec = when (engine) {
            Engine.PARAKEET -> 300
            Engine.CLOUD -> CLOUD_CHUNK_SEC
            Engine.APPLE -> APPLE_CHUNK_SEC
        }
        val engineName = when (engine) {
            Engine.PARAKEET -> getString(Res.string.meeting_rec_engine_parakeet)
            Engine.CLOUD -> getString(Res.string.pro_stt_engine_cloud, ProTranscriptionModels.label(cloudModel, proModels()))
            Engine.APPLE -> getString(Res.string.meeting_rec_engine_apple)
        }
        val speakers = if (labelSpeakers && engine != Engine.APPLE && IosVoiceProfile.available) SpeakerTrack() else null
        val words = ArrayList<SpeakerDiarization.TimedWord>()
        val texts = ArrayList<String>()
        var allTimed = engine != Engine.APPLE
        val parts = ((audio.durationSec + chunkSec - 1) / chunkSec).toInt().coerceAtLeast(1)
        val job = currentCoroutineContext()[Job]
        try {
            for (i in 0 until parts) {
                currentCoroutineContext().ensureActive()
                onProgress(getString(Res.string.meeting_rec_transcribing_part, i + 1, parts) + " ($engineName)")
                val offsetSec = i * chunkSec.toDouble()
                val pcm = audio.read16kMono(offsetSec, chunkSec.toDouble())
                if (pcm.size < SpeakerDiarization.SAMPLE_RATE / 4) continue
                // No voice: not transcribed, since speech-to-text engines can invent words for silence (as Android).
                if (SpeakerDiarization.speechPieces(toPcm16(pcm)).isEmpty()) continue
                val timed: List<SpeakerDiarization.TimedWord>? = when (engine) {
                    Engine.PARAKEET -> parakeet!!.pipeline.transcribeWords(pcm, cancelled = { job?.isActive == false })
                    Engine.CLOUD -> cloudWords(pcm, language, timed = speakers != null, model = cloudModel)
                    Engine.APPLE -> null
                }
                if (timed != null) {
                    words += timed.map { it.copy(startSec = it.startSec + offsetSec) }
                    texts += timed.joinToString(" ") { it.text }
                    speakers?.add(pcm, offsetSec)
                } else {
                    allTimed = false
                    val text = when (engine) {
                        Engine.CLOUD -> cloudText(pcm, language, cloudModel)
                        else -> IosOnDeviceTranscriber.transcribe(QuestionAudio.wav(toPcm16(pcm)), "audio/wav")
                    }
                    texts += text.trim()
                }
            }
        } finally {
            parakeet?.close()
        }
        val labelled = speakers != null && allTimed && words.isNotEmpty() && speakers.hasSpeech
        val result = if (labelled) {
            onProgress(getString(Res.string.meeting_rec_labelling_speakers))
            speakers.result(words, timestamps, engineName)
        } else if (allTimed && words.isNotEmpty()) {
            val paragraphs = MeetingTranscriptFormat.paragraphs(words)
            Result(
                markdown = paragraphs.joinToString("\n\n") { (t, text) -> (if (timestamps) "[${MeetingTranscriptFormat.clock(t)}] " else "") + text },
                plain = paragraphs.joinToString("\n\n") { it.second },
                speakers = 0,
                labelled = false,
                engine = engineName,
            )
        } else {
            val text = texts.filter { it.isNotBlank() }.joinToString("\n\n")
            Result(text, text, 0, false, engineName)
        }
        speakers?.close()
        if (result.plain.isBlank()) error(getString(Res.string.meeting_rec_no_speech))
        PlatformLogger.i(TAG, "Meeting transcribed by $engine: ${audio.durationSec} s, ${words.size} timed words, ${result.speakers} speakers")
        result
    }

    /** Words with times from the relay's speech-to-text model, or null when it has none here (then [cloudText]). */
    private suspend fun cloudWords(pcm: FloatArray, language: String, timed: Boolean, model: String): List<SpeakerDiarization.TimedWord>? {
        if (!timed || dedicatedUnavailable) return null
        val result = try {
            relay.transcribe(wav(pcm), "audio/wav", language, timestamps = true, fallbackModel = IosProSettingsStore.questionsModel, model = model)
        } catch (e: RelayTranscribeUnavailable) {
            PlatformLogger.i(TAG, "Relay has no dedicated transcription (${e.message}); using audio-query")
            dedicatedUnavailable = true
            return null
        }
        if (result.usedFallback || result.words.isEmpty()) return null
        return result.words.map { SpeakerDiarization.TimedWord(it.startSec, it.text) }
    }

    private suspend fun cloudText(pcm: FloatArray, language: String, model: String): String {
        if (!dedicatedUnavailable) {
            try {
                return relay.transcribe(
                    wav(pcm), "audio/wav", language, timestamps = false, fallbackModel = IosProSettingsStore.questionsModel, model = model,
                ).text
            } catch (e: RelayTranscribeUnavailable) {
                dedicatedUnavailable = true
            }
        }
        val prompt = "Transcribe this audio accurately. Return only the plain transcript without markdown or commentary. " +
            "Primary language hint: $language."
        return relay.audioQuery(wav(pcm), prompt = prompt, modelOverride = IosProSettingsStore.questionsModel).getOrThrow().trim()
    }

    private fun wav(pcm: FloatArray): RelayMedia {
        val bytes = QuestionAudio.wav(toPcm16(pcm))
        return RelayMedia("meeting.wav") { bytes }
    }

    /**
     * Speaker pieces and embeddings over the whole meeting, from the voice profile's speaker model (opened here, its own
     * instance; questions keep theirs).
     */
    private class SpeakerTrack {
        private var model: SpeakerWindowModel? = null
        private var spec: SpeakerModelSpec? = null
        private var tried = false
        val pieces = ArrayList<SpeakerDiarization.Piece>()
        val embeddings = ArrayList<FloatArray>()
        val hasSpeech: Boolean get() = pieces.isNotEmpty()

        suspend fun add(pcm: FloatArray, offsetSec: Double) {
            val m = model() ?: return
            val shorts = toPcm16(pcm)
            val base = (offsetSec * SpeakerDiarization.SAMPLE_RATE).toLong()
            for (p in SpeakerDiarization.speechPieces(shorts, offset = base)) {
                val windows = SpeakerDiarization.windows(shorts, (p.start - base).toInt(), (p.end - base).toInt())
                if (windows.isEmpty()) continue
                pieces += p
                embeddings += SpeakerDiarization.pieceEmbedding(windows.map(m::embed))
            }
        }

        /** The model the voice profile uses, waiting up to 90 s for its download (as Android); null without it. */
        private suspend fun model(): SpeakerWindowModel? {
            if (tried) return model
            tried = true
            val models = IosVoiceProfile.models
            val wanted = models.activeSpec()
            var waited = 0
            while (!models.isInstalled(wanted) && waited < 90) {
                if (waited == 0) models.startDownload(wanted)
                delay(1000); waited++
            }
            model = runCatching { models.open(wanted) }
                .onFailure { PlatformLogger.w(TAG, "Speaker model failed to load: ${it.message}") }.getOrNull()
            spec = wanted.takeIf { model != null }
            if (model == null) PlatformLogger.w(TAG, "Speaker model not available; transcript without speaker labels")
            return model
        }

        suspend fun result(words: List<SpeakerDiarization.TimedWord>, timestamps: Boolean, engine: String): Result {
            val clusters = SpeakerDiarization.cluster(embeddings, DoubleArray(pieces.size) { pieces[it].seconds })
            val turns = SpeakerDiarization.turns(words, pieces, clusters)
            val order = turns.map { it.speaker }.distinct()
            val centroids = MeetingTranscriptFormat.centroids(order, clusters, pieces, embeddings)
            val template = spec?.takeIf { IosVoiceProfile.isEnrolled() }?.let { s ->
                (runCatching { IosVoiceProfile.engine.ensureTemplate(s) }.getOrNull() as? TemplateResult.Ready)?.template?.vector
            }
            val you = MeetingTranscriptFormat.youCluster(centroids, template) { scores ->
                PlatformLogger.i(TAG, "Voice enrollment vs speakers: ${scores.joinToString { ((it * 100).roundToInt() / 100.0).toString() }}")
            }
            val youName = getString(Res.string.meeting_rec_speaker_you)
            val labels = (1..order.size).map { getString(Res.string.meeting_rec_speaker_n, it) }
            val speakerNames = MeetingTranscriptFormat.names(order, you, youName) { labels[it - 1] }
            return Result(
                markdown = turns.joinToString("\n\n") { t ->
                    "**${speakerNames.getValue(t.speaker)}**" + (if (timestamps) " · ${MeetingTranscriptFormat.clock(t.startSec)}" else "") + "\n" + t.text
                },
                plain = turns.joinToString("\n\n") { "${speakerNames.getValue(it.speaker)}: ${it.text}" },
                speakers = order.size,
                labelled = true,
                engine = engine,
            )
        }

        fun close() {
            runCatching { model?.close() }
            model = null
        }
    }

    companion object {
        private const val TAG = "IosMeetingTranscriber"

        /** The engine the next meeting will use, for Spark Meetings settings ("Transcription: ..."). */
        suspend fun engineName(): String {
            val language = platformLanguageTag()
            val pro = IosProRouting.isActive
            val model = proModel(language)
            return when {
                IosParakeet.canRun(language) && (!pro || ProTranscriptionModels.isParakeet(model)) ->
                    getString(Res.string.meeting_rec_engine_parakeet)
                pro -> getString(Res.string.pro_stt_engine_cloud, ProTranscriptionModels.label(model, proModels()))
                else -> getString(Res.string.meeting_rec_engine_apple)
            }
        }

        private fun proModels() = ProTranscriptionModels.offered(ProPrefs.Ai.store())

        /** Pro's chosen speech-to-text model for meetings in [language] (Gemini for Chinese, Japanese and Korean). */
        private fun proModel(language: String): String {
            val store = ProPrefs.Ai.store()
            return ProTranscriptionModels.forLanguage(ProTranscriptionModels.selected(store), language, ProTranscriptionModels.offered(store))
        }
        /** 16 kHz PCM16 WAV parts that fit one /api/pro/transcribe request (3.2 MB): 90 s = 2.88 MB. */
        private const val CLOUD_CHUNK_SEC = 90
        /** Apple's recognizer handles about a minute per request. */
        private const val APPLE_CHUNK_SEC = 50

        /** Set once the relay said it has no dedicated transcription; reset when the app restarts (as Android). */
        private var dedicatedUnavailable = false

        internal fun toPcm16(pcm: FloatArray): ShortArray =
            ShortArray(pcm.size) { (pcm[it].coerceIn(-1f, 1f) * 32767f).toInt().toShort() }
    }
}

/**
 * A recording read part by part as 16 kHz mono float (AVAudioFile: AAC .m4a from the meeting recorder, or audio restored
 * from Android), so an hour-long meeting never sits in memory at once.
 */
@OptIn(ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)
internal class IosAudioFile(path: String) {
    private val file: AVAudioFile = memScoped {
        val failure = alloc<ObjCObjectVar<NSError?>>()
        val opened = AVAudioFile(forReading = NSURL.fileURLWithPath(path), error = failure.ptr)
        failure.value?.let { error("The recording cannot be read: ${it.localizedDescription}") }
        opened
    }
    private val rate = file.processingFormat.sampleRate
    private val channels = file.processingFormat.channelCount.toInt()
    val durationSec: Long = (file.length / rate).toLong().coerceAtLeast(0)

    /** [lengthSec] of audio from [startSec], mono 16 kHz in [-1, 1] (shorter at the end). */
    fun read16kMono(startSec: Double, lengthSec: Double): FloatArray {
        val start = (startSec * rate).toLong()
        if (start >= file.length) return FloatArray(0)
        val frames = minOf((lengthSec * rate).toLong(), file.length - start).toInt()
        val buffer = AVAudioPCMBuffer(pCMFormat = file.processingFormat, frameCapacity = frames.toUInt())
        file.framePosition = start
        check(file.readIntoBuffer(buffer, frameCount = frames.toUInt(), error = null)) { "The recording could not be read" }
        val n = buffer.frameLength.toInt()
        val data = buffer.floatChannelData ?: error("The recording is not in a readable format")
        val mono = FloatArray(n)
        for (ch in 0 until channels) {
            val samples = data[ch] ?: continue
            for (i in 0 until n) mono[i] += samples[i] / channels
        }
        return if (rate.roundToInt() == SpeakerDiarization.SAMPLE_RATE) mono else resample(mono, rate, SpeakerDiarization.SAMPLE_RATE.toDouble())
    }

    private fun resample(input: FloatArray, from: Double, to: Double): FloatArray {
        val out = FloatArray((input.size * to / from).toInt())
        val step = from / to
        for (i in out.indices) {
            val pos = i * step
            val a = pos.toInt()
            val b = minOf(a + 1, input.size - 1)
            val f = (pos - a).toFloat()
            out[i] = input[a] * (1 - f) + input[b] * f
        }
        return out
    }
}
