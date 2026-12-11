package com.fersaiyan.cyanbridge.plugins.meetingsparknotes

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.ai.router.MediaInferenceRoutingPolicy
import com.fersaiyan.cyanbridge.ai.speaker.LiteRtSpeakerEmbedder
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModelDownloads
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModelStore
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModels
import com.fersaiyan.cyanbridge.ai.speaker.TemplateResult
import com.fersaiyan.cyanbridge.ai.speaker.VoiceProfile
import com.fersaiyan.cyanbridge.ai.transcription.AudioPcmDecoder
import com.fersaiyan.cyanbridge.ai.transcription.LocalMultimodalTranscriptionProvider
import com.fersaiyan.cyanbridge.ai.transcription.Mp4AudioChunker
import com.fersaiyan.cyanbridge.ai.transcription.RelayAudioTranscriptionProvider
import com.fersaiyan.cyanbridge.ai.transcription.TranscriptionProvider
import com.fersaiyan.cyanbridge.shared.transcription.MeetingTranscriptFormat
import com.fersaiyan.cyanbridge.shared.transcription.SpeakerDiarization
import com.fersaiyan.cyanbridge.shared.transcription.SpeakerDiarization.Piece
import com.fersaiyan.cyanbridge.shared.transcription.SpeakerDiarization.TimedWord
import com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetModels
import com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetTranscriptionProvider
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import com.fersaiyan.cyanbridge.shared.billing.ProTranscriptionModels
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs
import com.fersaiyan.cyanbridge.shared.prefs.store
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import com.fersaiyan.cyanbridge.data.local.entity.CaptureSession
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * A meeting recording to text, chunk by chunk, by the app's transcription route ([MediaInferenceRoutingPolicy]):
 * - Local Agent: Parakeet (this phone's NPU or CPU build; 300 s chunks) for its languages, else the Gemma
 *   transcription (45 s chunks);
 * - Pro (owner 2026-12-11): the speech-to-text model chosen for the plugins ([ProTranscriptionModels]): Gemini in the
 *   cloud, or Parakeet, on this phone when its files are installed (free, same model) and in the cloud otherwise
 *   ([proPlan]); cloud chunks are sized to the relay's request limit;
 * - Tasker: Parakeet when its files are already installed ([ParakeetTranscriptionProvider.forRoute]), else the relay's
 *   speech-to-text model, else its older audio path.
 * When the words come with times (Parakeet, the relay's model) and [labelSpeakers] is on, the speech is also split into
 * speaker turns ([SpeakerDiarization], WeSpeaker on the CPU, clustered over the whole meeting); the
 * cluster matching the user's "Answer only my voice" enrollment is named "You".
 */
internal class MeetingTranscriber(private val context: Context) {
    class Result(
        /** For the note: Markdown, speaker turns or timestamped paragraphs when available. */
        val markdown: String,
        /** For the summarizer: "Speaker 1: ..." turns or paragraphs, separated by blank lines. */
        val plain: String,
        val speakers: Int,
        val labelled: Boolean,
        val engine: String,
    )

    suspend fun transcribe(
        session: CaptureSession,
        labelSpeakers: Boolean,
        timestamps: Boolean,
        onProgress: (percent: Int, detail: String) -> Unit,
    ): Result = withContext(Dispatchers.IO) {
        val audio = File(session.audioPath)
        val route = MediaInferenceRoutingPolicy.resolve(context)
        val pro = if (route == AgentProviderType.PRO_SUBSCRIPTION) proPlan(context) else null
        val relay = when (route) {
            AgentProviderType.LOCAL_AGENT -> null
            AgentProviderType.PRO_SUBSCRIPTION -> RelayAudioTranscriptionProvider(
                context, modelOverride = ProSubscriptionAiPrefs.getQuestionsModel(context), name = "pro_audio",
                transcriptionModel = pro?.model,
            )
            AgentProviderType.TASKER -> RelayAudioTranscriptionProvider(context)
        }
        // Parakeet when it can run here (Local; Tasker: files already installed; Pro: Parakeet chosen and installed),
        // so the words come with times and speakers can be labelled; the relay only when it cannot.
        val parakeet = if (pro != null && !pro.parakeetOnPhone) null else ParakeetTranscriptionProvider.forRoute(
            context, route, local = { LocalMultimodalTranscriptionProvider(context) }, cloud = { relay!! },
        )
        // A part Parakeet could not do goes to the route's other engine directly (the relay, or Parakeet's own
        // fallback to the Gemma transcription on Local).
        val plainProvider: TranscriptionProvider = relay ?: parakeet ?: LocalMultimodalTranscriptionProvider(context)
        val useParakeet = parakeet?.willUseParakeet(null) == true
        val chunkSec = when {
            useParakeet -> 300L
            parakeet != null -> 45L
            else -> RelayAudioTranscriptionProvider.maxChunkSeconds(audio.length(), session.durationSec)
        }
        val engine = when {
            useParakeet -> "Parakeet (on this phone)"
            parakeet != null -> "Gemma (on this phone)"
            pro != null -> "${pro.label} (cloud)"
            else -> "cloud speech-to-text"
        }
        val speakerSpec = SpeakerModels.DEFAULT
        if (labelSpeakers && !SpeakerModelStore.isInstalled(context, speakerSpec)) SpeakerModelDownloads.start(context, speakerSpec)

        onProgress(3, "Preparing the recording")
        val chunks = Mp4AudioChunker(context).chunk(audio, sessionId = session.id, chunkDurationSec = chunkSec).ifEmpty { listOf(audio) }
        val words = ArrayList<TimedWord>()
        val texts = ArrayList<String>()
        val pieces = ArrayList<Piece>()
        val embeddings = ArrayList<FloatArray>()
        var allTimed = true
        var embedder: LiteRtSpeakerEmbedder? = null
        try {
          coroutineScope {
            // The next part decodes while this one is transcribed (AAC decoding took ~27 s per 5 min on a mid-range phone).
            fun decodeAsync(index: Int) = if (index < chunks.size) async(Dispatchers.IO) {
                runCatching { decode16k(chunks[index]) }.onFailure { Log.w(TAG, "Decoding part ${index + 1} failed: ${it.message}") }.getOrNull()
            } else null
            var nextPcm = decodeAsync(0)
            for ((i, chunk) in chunks.withIndex()) {
                val offsetSec = i * chunkSec.toDouble()
                onProgress(5 + 80 * i / chunks.size, "Transcribing part ${i + 1} of ${chunks.size} ($engine)")
                try {
                    val t0 = System.nanoTime()
                    val pcm = nextPcm?.await()
                    nextPcm = decodeAsync(i + 1)
                    val t1 = System.nanoTime()
                    val speech = pcm?.let { SpeakerDiarization.speechPieces(it, offset = (offsetSec * SpeakerDiarization.SAMPLE_RATE).toLong()) }
                    // Speech-to-text engines can invent words for silence (a cloud one wrote a sentence for a silent recording).
                    if (speech != null && speech.isEmpty()) {
                        Log.i(TAG, "Part ${i + 1}: no voice, not transcribed")
                        continue
                    }
                    val timed: List<TimedWord>? = when {
                        parakeet != null && pcm != null -> parakeet.transcribeWords(FloatArray(pcm.size) { pcm[it] / 32768f }, null)
                        relay != null && parakeet == null -> runCatching { relay.transcribeWords(chunk, null) }
                            .onFailure { Log.w(TAG, "Timed cloud transcription failed: ${it.message}") }.getOrNull()
                        else -> null
                    }
                    val t2 = System.nanoTime()
                    if (timed != null) {
                        words += timed.map { it.copy(startSec = it.startSec + offsetSec) }
                        texts += timed.joinToString(" ") { it.text }
                        if (labelSpeakers && pcm != null) {
                            val model = embedder ?: speakerEmbedder(speakerSpec)?.also { embedder = it }
                            if (model != null) {
                                val chunkPieces = speech.orEmpty()
                                val base = (offsetSec * SpeakerDiarization.SAMPLE_RATE).toLong()
                                var windows = 0
                                for (p in chunkPieces) {
                                    val w = SpeakerDiarization.windows(pcm, (p.start - base).toInt(), (p.end - base).toInt())
                                    if (w.isEmpty()) continue
                                    windows += w.size
                                    pieces += p
                                    embeddings += SpeakerDiarization.pieceEmbedding(w.map(model::embed))
                                }
                                Log.i(TAG, "Part ${i + 1}: ${chunkPieces.size} speech pieces, $windows speaker windows in " +
                                    "${(System.nanoTime() - t2) / 1_000_000} ms")
                            }
                        }
                        Log.i(TAG, "Part ${i + 1}: waited ${(t1 - t0) / 1_000_000} ms for decoding, transcription ${(t2 - t1) / 1_000_000} ms")
                    } else {
                        allTimed = false
                        texts += plainProvider.transcribe(chunk, "audio/mp4", null).trim()
                    }
                } finally {
                    if (chunk.absolutePath != audio.absolutePath) runCatching { chunk.delete() }
                }
            }
          }
        } finally {
            embedder?.close()
            chunks.forEach { if (it.absolutePath != audio.absolutePath) runCatching { it.delete() } }
        }
        onProgress(88, "Putting the transcript together")
        val labelled = labelSpeakers && allTimed && pieces.isNotEmpty() && words.isNotEmpty()
        if (labelled) {
            val speakers = SpeakerDiarization.cluster(embeddings, DoubleArray(pieces.size) { pieces[it].seconds })
            val turns = SpeakerDiarization.turns(words, pieces, speakers)
            val names = speakerNames(turns, pieces, speakers, embeddings)
            Result(
                markdown = turns.joinToString("\n\n") { t ->
                    "**${names.getValue(t.speaker)}**" + (if (timestamps) " · ${clock(t.startSec)}" else "") + "\n" + t.text
                },
                plain = turns.joinToString("\n\n") { "${names.getValue(it.speaker)}: ${it.text}" },
                speakers = names.size,
                labelled = true,
                engine = engine,
            )
        } else if (allTimed && words.isNotEmpty()) {
            val paragraphs = paragraphs(words)
            Result(
                markdown = paragraphs.joinToString("\n\n") { (t, text) -> (if (timestamps) "[${clock(t)}] " else "") + text },
                plain = paragraphs.joinToString("\n\n") { it.second },
                speakers = 0,
                labelled = false,
                engine = engine,
            )
        } else {
            val text = texts.filter { it.isNotBlank() }.joinToString("\n\n")
            Result(markdown = text, plain = text, speakers = 0, labelled = false, engine = engine)
        }
    }

    /** The CPU speaker model (its own instance: "Answer only my voice" keeps using VoiceProfile's), waiting up to 90 s
     *  for its download (11.6 MB); null if it is not there by then. */
    private suspend fun speakerEmbedder(spec: com.fersaiyan.cyanbridge.ai.speaker.SpeakerModelSpec): LiteRtSpeakerEmbedder? {
        var waited = 0
        while (!SpeakerModelStore.isInstalled(context, spec) && waited < 90) { delay(1000); waited++ }
        val file = SpeakerModelStore.resolve(context, spec) ?: run {
            Log.w(TAG, "Speaker model not installed; transcript without speaker labels")
            return null
        }
        return runCatching { LiteRtSpeakerEmbedder(spec, file, threads = 4) }
            .onFailure { Log.w(TAG, "Speaker model failed to load: ${it.message}") }.getOrNull()
    }

    /**
     * Names per cluster id: "You" for the cluster matching the user's voice enrollment (if any, clearly), "Speaker n"
     * for the others, numbered in order of first appearance in [turns].
     */
    private suspend fun speakerNames(
        turns: List<SpeakerDiarization.Turn>,
        pieces: List<Piece>,
        clusterOfPiece: IntArray,
        embeddings: List<FloatArray>,
    ): Map<Int, String> {
        val order = turns.map { it.speaker }.distinct()
        val centroids = MeetingTranscriptFormat.centroids(order, clusterOfPiece, pieces, embeddings)
        val template = if (VoiceProfile.isEnrolled(context)) {
            (runCatching { VoiceProfile.ensureTemplate(context, SpeakerModels.DEFAULT) }.getOrNull() as? TemplateResult.Ready)
                ?.template?.vector
        } else {
            null
        }
        val you = MeetingTranscriptFormat.youCluster(centroids, template) { scores ->
            Log.i(TAG, "Voice enrollment vs speakers: ${scores.joinToString { "%.2f".format(Locale.US, it) }}")
        }
        return MeetingTranscriptFormat.names(order, you, "You") { "Speaker $it" }
    }

    private fun decode16k(file: File): ShortArray {
        val pcm = AudioPcmDecoder.decodeMono(file)
        return if (pcm.sampleRate == SpeakerDiarization.SAMPLE_RATE) pcm.samples
        else AudioPcmDecoder.resampleLinear(pcm.samples, pcm.sampleRate, SpeakerDiarization.SAMPLE_RATE)
    }

    /** Pro's speech-to-text for meetings: the chosen [model] (Gemini for zh/ja/ko), Parakeet on this phone when it can. */
    class ProPlan(val model: String, val label: String, val parakeetOnPhone: Boolean)

    companion object {
        private const val TAG = "MeetingTranscriber"

        /**
         * Pro: Gemini in the cloud, or Parakeet: on this phone when its files are installed and the app language is one
         * of its 25 (free, same model), else in the cloud. Chinese, Japanese and Korean use Gemini.
         */
        fun proPlan(context: Context): ProPlan {
            val store = ProPrefs.Ai.store(context)
            val models = ProTranscriptionModels.offered(store)
            val language = ImageQuestionPreferences.get(context).appLanguageTag.ifBlank { Locale.getDefault().toLanguageTag() }
            val model = ProTranscriptionModels.forLanguage(ProTranscriptionModels.selected(store), language, models)
            val onPhone = ProTranscriptionModels.isParakeet(model) && ParakeetModels.supports(language) && ParakeetModels.isInstalled(context)
            return ProPlan(model, ProTranscriptionModels.label(model, models), onPhone)
        }

        /** Starts the speaker model's download (11.6 MB) ahead of the first meeting that needs it. */
        fun prefetchSpeakerModel(context: Context) {
            if (!MeetingSparkNotesPreferences.isEnabled(context) || !MeetingSparkNotesPreferences.isLabelSpeakers(context)) return
            if (!SpeakerModelStore.isInstalled(context, SpeakerModels.DEFAULT)) SpeakerModelDownloads.start(context, SpeakerModels.DEFAULT)
        }

        fun clock(seconds: Double): String = MeetingTranscriptFormat.clock(seconds)

        /** Paragraphs at pauses of 2 s or more between word starts, or every ~80 words. */
        fun paragraphs(words: List<TimedWord>): List<Pair<Double, String>> = MeetingTranscriptFormat.paragraphs(words)
    }
}
