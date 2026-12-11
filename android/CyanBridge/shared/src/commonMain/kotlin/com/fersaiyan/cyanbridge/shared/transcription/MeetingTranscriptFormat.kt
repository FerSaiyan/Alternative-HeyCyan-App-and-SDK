package com.fersaiyan.cyanbridge.shared.transcription

import kotlin.math.sqrt

/**
 * Meeting transcripts from timed words (Android: MeetingTranscriber, iOS: IosMeetingTranscriber): paragraphs, speaker
 * turns and which speaker is the user, by their voice enrollment ("Answer only my voice").
 */
object MeetingTranscriptFormat {
    /** Not fitted on data yet (no recordings of enrolled users): centroid vs enrollment template. */
    const val YOU_MIN_COSINE = 0.5f
    const val YOU_MIN_MARGIN = 0.1f

    /** "mm:ss", or "h:mm:ss" from an hour. */
    fun clock(seconds: Double): String {
        val s = seconds.toLong().coerceAtLeast(0)
        fun two(v: Long) = v.toString().padStart(2, '0')
        return if (s >= 3600) "${s / 3600}:${two(s / 60 % 60)}:${two(s % 60)}" else "${two(s / 60)}:${two(s % 60)}"
    }

    /** Paragraphs at pauses of 2 s or more between word starts, or every ~80 words. */
    fun paragraphs(words: List<SpeakerDiarization.TimedWord>): List<Pair<Double, String>> {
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

    /** Each cluster's centroid (pieces weighted by their length), unit length. */
    fun centroids(
        clusters: List<Int>,
        clusterOfPiece: IntArray,
        pieces: List<SpeakerDiarization.Piece>,
        embeddings: List<FloatArray>,
    ): Map<Int, FloatArray> = clusters.associateWith { c ->
        val acc = FloatArray(embeddings.first().size)
        clusterOfPiece.forEachIndexed { i, l ->
            if (l == c) for (d in acc.indices) acc[d] += embeddings[i][d] * pieces[i].seconds.toFloat()
        }
        unit(acc)
    }

    /**
     * The cluster whose centroid clearly matches the enrollment [template] (cosine at least [YOU_MIN_COSINE] and
     * [YOU_MIN_MARGIN] above the next), or -1. [log] gets the scores, numbers only.
     */
    fun youCluster(centroids: Map<Int, FloatArray>, template: FloatArray?, log: (List<Float>) -> Unit = {}): Int {
        if (template == null || centroids.isEmpty()) return -1
        val t = unit(template)
        if (t.size != centroids.values.first().size) return -1
        val ranked = centroids.entries.map { it.key to SpeakerDiarization.dot(it.value, t) }.sortedByDescending { it.second }
        log(ranked.map { it.second })
        val best = ranked.first()
        val second = ranked.getOrNull(1)?.second ?: -1f
        return if (best.second >= YOU_MIN_COSINE && best.second - second >= YOU_MIN_MARGIN) best.first else -1
    }

    /** Names per cluster in order of first appearance: [you] for [youCluster], [speaker] (1, 2, ...) for the others. */
    fun names(order: List<Int>, youCluster: Int, you: String, speaker: (Int) -> String): Map<Int, String> {
        var n = 0
        return order.associateWith { c -> if (c == youCluster) you else speaker(++n) }
    }

    fun unit(v: FloatArray): FloatArray {
        val n = sqrt(SpeakerDiarization.dot(v, v)).coerceAtLeast(1e-9f)
        return FloatArray(v.size) { v[it] / n }
    }
}
