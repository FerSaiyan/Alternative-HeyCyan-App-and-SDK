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
import com.fersaiyan.cyanbridge.ai.transcription.diarization.SpeakerDiarization
import com.fersaiyan.cyanbridge.ai.transcription.diarization.SpeakerDiarization.Piece
import com.fersaiyan.cyanbridge.ai.transcription.diarization.SpeakerDiarization.TimedWord
import com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetTranscriptionProvider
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
 * A meeting recording to text, chunk by chunk, with the app's transcription route ([MediaInferenceRoutingPolicy]):
 * Local Agent = Parakeet (this phone's NPU or CPU build; 300 s chunks) for its languages, else the Gemma transcription
 * (45 s chunks); Pro/Tasker = the relay's speech-to-text model (chunks sized to its request limit), else its older
 * audio path. When the words come with times (Parakeet, the relay's model) and [labelSpeakers] is on, the speech is
 * also split into speaker turns ([SpeakerDiarization], WeSpeaker on the CPU, clustered over the whole meeting); the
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
        val parakeet = if (route == AgentProviderType.LOCAL_AGENT) {
            ParakeetTranscriptionProvider(context, LocalMultimodalTranscriptionProvider(context))
        } else {
            null
        }
        val relay = when (route) {
            AgentProviderType.LOCAL_AGENT -> null
            AgentProviderType.PRO_SUBSCRIPTION -> RelayAudioTranscriptionProvider(
                context, modelOverride = ProSubscriptionAiPrefs.getQuestionsModel(context), name = "pro_audio",
            )
            AgentProviderType.TASKER -> RelayAudioTranscriptionProvider(context)
        }
        val plainProvider: TranscriptionProvider = parakeet ?: relay ?: LocalMultimodalTranscriptionProvider(context)
        val chunkSec = when {
            parakeet != null -> if (parakeet.willUseParakeet(null)) 300L else 45L
            else -> RelayAudioTranscriptionProvider.maxChunkSeconds(audio.length(), session.durationSec)
        }
        val engine = when {
            parakeet?.willUseParakeet(null) == true -> "Parakeet (on this phone)"
            parakeet != null -> "Gemma (on this phone)"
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
        val needPcm = parakeet != null || labelSpeakers
        try {
          coroutineScope {
            // The next part decodes while this one is transcribed (AAC decoding took ~27 s per 5 min on a mid-range phone).
            fun decodeAsync(index: Int) = if (needPcm && index < chunks.size) async(Dispatchers.IO) { decode16k(chunks[index]) } else null
            var nextPcm = decodeAsync(0)
            for ((i, chunk) in chunks.withIndex()) {
                val offsetSec = i * chunkSec.toDouble()
                onProgress(5 + 80 * i / chunks.size, "Transcribing part ${i + 1} of ${chunks.size} ($engine)")
                try {
                    val t0 = System.nanoTime()
                    val pcm = nextPcm?.await()
                    nextPcm = decodeAsync(i + 1)
                    val t1 = System.nanoTime()
                    val timed: List<TimedWord>? = when {
                        parakeet != null && pcm != null -> parakeet.transcribeWords(FloatArray(pcm.size) { pcm[it] / 32768f }, null)
                        relay != null -> runCatching { relay.transcribeWords(chunk, null) }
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
                                val chunkPieces = SpeakerDiarization.speechPieces(pcm, offset = (offsetSec * SpeakerDiarization.SAMPLE_RATE).toLong())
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
        val centroids = order.associateWith { c ->
            val acc = FloatArray(embeddings.first().size)
            clusterOfPiece.forEachIndexed { i, l ->
                if (l == c) for (d in acc.indices) acc[d] += embeddings[i][d] * pieces[i].seconds.toFloat()
            }
            unit(acc)
        }
        val template = if (VoiceProfile.isEnrolled(context)) {
            (runCatching { VoiceProfile.ensureTemplate(context, SpeakerModels.DEFAULT) }.getOrNull() as? TemplateResult.Ready)
                ?.template?.vector?.let(::unit)
        } else {
            null
        }
        var you = -1
        if (template != null && template.size == embeddings.first().size) {
            val scores = order.associateWith { SpeakerDiarization.dot(centroids.getValue(it), template) }
            val ranked = scores.entries.sortedByDescending { it.value }
            val best = ranked.first()
            val second = ranked.getOrNull(1)?.value ?: -1f
            if (best.value >= YOU_MIN_COSINE && best.value - second >= YOU_MIN_MARGIN) you = best.key
            Log.i(TAG, "Voice enrollment vs speakers: ${ranked.joinToString { "%.2f".format(Locale.US, it.value) }}")
        }
        var n = 0
        return order.associateWith { c -> if (c == you) "You" else "Speaker ${++n}" }
    }

    private fun decode16k(file: File): ShortArray {
        val pcm = AudioPcmDecoder.decodeMono(file)
        return if (pcm.sampleRate == SpeakerDiarization.SAMPLE_RATE) pcm.samples
        else AudioPcmDecoder.resampleLinear(pcm.samples, pcm.sampleRate, SpeakerDiarization.SAMPLE_RATE)
    }

    companion object {
        private const val TAG = "MeetingTranscriber"

        /** Starts the speaker model's download (11.6 MB) ahead of the first meeting that needs it. */
        fun prefetchSpeakerModel(context: Context) {
            if (!MeetingSparkNotesPreferences.isEnabled(context) || !MeetingSparkNotesPreferences.isLabelSpeakers(context)) return
            if (!SpeakerModelStore.isInstalled(context, SpeakerModels.DEFAULT)) SpeakerModelDownloads.start(context, SpeakerModels.DEFAULT)
        }
        /** Not fitted on data yet (no recordings of enrolled users): centroid vs enrollment template. */
        private const val YOU_MIN_COSINE = 0.5f
        private const val YOU_MIN_MARGIN = 0.1f

        fun clock(seconds: Double): String {
            val s = seconds.toLong().coerceAtLeast(0)
            return if (s >= 3600) "%d:%02d:%02d".format(Locale.US, s / 3600, s / 60 % 60, s % 60)
            else "%02d:%02d".format(Locale.US, s / 60, s % 60)
        }

        /** Paragraphs at pauses of 2 s or more between word starts, or every ~80 words. */
        fun paragraphs(words: List<TimedWord>): List<Pair<Double, String>> {
            val out = ArrayList<Pair<Double, String>>()
            var start = 0
            for (i in 1..words.size) {
                val split = i == words.size || words[i].startSec - words[i - 1].startSec >= 2.0 || i - start >= 80
                if (split) {
                    out += words[start].startSec to words.subList(start, i).joinToString(" ") { it.text.trim() }
                    start = i
                }
            }
            return out
        }

        private fun unit(v: FloatArray): FloatArray {
            val n = kotlin.math.sqrt(SpeakerDiarization.dot(v, v)).coerceAtLeast(1e-9f)
            return FloatArray(v.size) { v[it] / n }
        }
    }
}
