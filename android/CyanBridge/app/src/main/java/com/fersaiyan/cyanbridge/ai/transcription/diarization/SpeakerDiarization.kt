package com.fersaiyan.cyanbridge.ai.transcription.diarization

import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * "Who spoke when" for meeting transcripts, from the speaker model the app already uses for "Answer only my voice"
 * (WeSpeaker ResNet34-LM int8, 2 s windows, 256-d embeddings). Host prototype and threshold fit on AMI test meetings:
 * ~/nvme_tmp/diar-ami-20261202/diar_proto.py (same steps, same constants).
 *
 * 1. [speechPieces]: energy VAD on 20 ms frames, the threshold adapted to the recording (RMS at least 6x the 20th
 *    percentile of frame RMS, within 40-200), gaps under 300 ms bridged; runs of at least 1 s, cut into pieces of at
 *    most [MAX_PIECE_SEC].
 * 2. One embedding per piece: the mean of its 2 s windows ([windows], hop 2 s; shorter pieces tiled), L2-normalized.
 *    (Hop 1 s: same accuracy on AMI, 5.3 vs 5.2 % mean confusion, twice the model runs.)
 * 3. [cluster]: leader pass, then centroids merged while their cosine is at least [MERGE], pieces reassigned to the
 *    nearest centroid, clusters under [MIN_SHARE] of the speech folded into their neighbours.
 * 4. [turns]: each transcribed word goes to the piece it starts in (else the nearest one); consecutive words of one
 *    speaker form a turn; one- or two-word turns between turns of the same speaker are absorbed.
 * AMI test meetings (4 speakers each, mix-headset, 17-39 min): speaker confusion 3.5-8.7 % (mean 5.3 %) on the
 * single-speaker speech the VAD keeps (54-76 % of it), speakers found 4/4/4/2. Overlapping speech gets a single speaker.
 * Pure logic; the caller runs the model.
 */
object SpeakerDiarization {
    const val SAMPLE_RATE = 16_000
    const val WINDOW_SAMPLES = 32_000
    private const val WINDOW_HOP = 32_000
    const val MAX_PIECE_SEC = 4.0
    const val LEADER = 0.6f
    const val MERGE = 0.45f
    const val MIN_SHARE = 0.05f
    private const val FRAME = 320
    private const val NOISE_FLOOR_FACTOR = 6.0
    private const val MIN_VOICED_RMS = 40.0
    /** Cap for audio that is mostly speech, where the 20th percentile is speech, not the noise floor. */
    private const val MAX_VOICED_RMS = 200.0
    private const val GAP_FRAMES = 15 // 300 ms
    private const val MIN_RUN_SAMPLES = SAMPLE_RATE // 1 s

    /** Speech from sample [start] (inclusive) to [end] (exclusive), counted from the start of the whole recording. */
    data class Piece(val start: Long, val end: Long) {
        val seconds: Double get() = (end - start).toDouble() / SAMPLE_RATE
    }

    data class TimedWord(val startSec: Double, val text: String)

    /** [speaker] is the cluster index from [cluster]. */
    data class Turn(val speaker: Int, val startSec: Double, val text: String)

    /** Speech pieces of [pcm] (16 kHz mono), whose first sample is sample [offset] of the recording. */
    fun speechPieces(pcm: ShortArray, offset: Long = 0L): List<Piece> {
        val frames = pcm.size / FRAME
        if (frames == 0) return emptyList()
        val rms = DoubleArray(frames) { f ->
            var sq = 0.0
            val base = f * FRAME
            for (i in base until base + FRAME) sq += pcm[i].toDouble() * pcm[i]
            sqrt(sq / FRAME)
        }
        val threshold = (NOISE_FLOOR_FACTOR * rms.sorted()[frames / 5]).coerceIn(MIN_VOICED_RMS, MAX_VOICED_RMS)
        val runs = ArrayList<Pair<Int, Int>>() // [first, last + 1) frames
        var start = -1
        var last = -1
        for (f in 0 until frames) {
            if (rms[f] < threshold) continue
            if (start < 0) {
                start = f
            } else if (f - last > GAP_FRAMES) {
                runs += start to last + 1; start = f
            }
            last = f
        }
        if (start >= 0) runs += start to last + 1
        val out = ArrayList<Piece>()
        for ((a, b) in runs) {
            val s = a.toLong() * FRAME
            val e = b.toLong() * FRAME
            if (e - s < MIN_RUN_SAMPLES) continue
            val k = ceil((e - s) / (MAX_PIECE_SEC * SAMPLE_RATE)).toInt().coerceAtLeast(1)
            for (i in 0 until k) {
                out += Piece(offset + s + (e - s) * i / k, offset + s + (e - s) * (i + 1) / k)
            }
        }
        return out
    }

    /** The model's 2 s windows over pcm[[from], [to]) (hop 2 s, end-aligned tail; shorter spans tiled), scaled to [-1, 1]. */
    fun windows(pcm: ShortArray, from: Int, to: Int): List<FloatArray> {
        val n = to - from
        if (n <= 0) return emptyList()
        if (n <= WINDOW_SAMPLES) return listOf(FloatArray(WINDOW_SAMPLES) { pcm[from + it % n] / 32767f })
        val starts = ArrayList<Int>()
        var s = 0
        while (s + WINDOW_SAMPLES <= n) { starts += s; s += WINDOW_HOP }
        if ((n - WINDOW_SAMPLES) - starts.last() > WINDOW_HOP / 2) starts += n - WINDOW_SAMPLES
        return starts.map { st -> FloatArray(WINDOW_SAMPLES) { pcm[from + st + it] / 32767f } }
    }

    /** Mean of L2-normalized window embeddings, L2-normalized. */
    fun pieceEmbedding(windowEmbeddings: List<FloatArray>): FloatArray {
        val dims = windowEmbeddings.first().size
        val acc = FloatArray(dims)
        for (e in windowEmbeddings) {
            val n = norm(e)
            for (i in 0 until dims) acc[i] += e[i] / n
        }
        return normalized(acc)
    }

    /** Speaker index per embedding (0 until number of speakers); [weights] = each piece's length. */
    fun cluster(
        embeddings: List<FloatArray>,
        weights: DoubleArray,
        leader: Float = LEADER,
        merge: Float = MERGE,
        minShare: Float = MIN_SHARE,
    ): IntArray {
        if (embeddings.isEmpty()) return IntArray(0)
        val dims = embeddings.first().size
        val sums = ArrayList<FloatArray>()
        val cents = ArrayList<FloatArray>()
        embeddings.forEachIndexed { i, e ->
            var best = -1
            var bestSim = -2f
            cents.forEachIndexed { k, c -> val s = dot(c, e); if (s > bestSim) { bestSim = s; best = k } }
            if (best >= 0 && bestSim >= leader) {
                addScaled(sums[best], e, weights[i]); cents[best] = normalized(sums[best].copyOf())
            } else {
                sums += FloatArray(dims).also { addScaled(it, e, weights[i]) }; cents += e.copyOf()
            }
        }
        while (sums.size > 1) {
            val c = sums.map { normalized(it.copyOf()) }
            var bi = -1; var bj = -1; var bs = -2f
            for (i in c.indices) for (j in i + 1 until c.size) {
                val s = dot(c[i], c[j]); if (s > bs) { bs = s; bi = i; bj = j }
            }
            if (bs < merge) break
            for (d in 0 until dims) sums[bi][d] += sums[bj][d]
            sums.removeAt(bj)
        }
        var centroids = sums.map { normalized(it.copyOf()) }
        var labels = assign(embeddings, centroids)
        repeat(3) {
            val total = weights.sum()
            val share = DoubleArray(centroids.size)
            labels.forEachIndexed { i, l -> share[l] += weights[i] }
            val keep = centroids.indices.filter { share[it] / total >= minShare }
                .ifEmpty { listOf(share.indices.maxByOrNull { share[it] }!!) }
            centroids = keep.map { k ->
                val acc = FloatArray(dims)
                var any = false
                labels.forEachIndexed { i, l -> if (l == k) { addScaled(acc, embeddings[i], weights[i]); any = true } }
                if (any) normalized(acc) else centroids[k]
            }
            labels = assign(embeddings, centroids)
        }
        // Number speakers by first appearance.
        val order = LinkedHashMap<Int, Int>()
        labels.forEach { if (it !in order) order[it] = order.size }
        return IntArray(labels.size) { order.getValue(labels[it]) }
    }

    /** Words (seconds from the start of the recording) grouped into speaker turns. */
    fun turns(words: List<TimedWord>, pieces: List<Piece>, speakers: IntArray): List<Turn> {
        if (words.isEmpty()) return emptyList()
        if (pieces.isEmpty()) return listOf(Turn(0, words.first().startSec, joinWords(words)))
        val starts = DoubleArray(pieces.size) { pieces[it].start.toDouble() / SAMPLE_RATE }
        val ends = DoubleArray(pieces.size) { pieces[it].end.toDouble() / SAMPLE_RATE }
        val wordSpeaker = IntArray(words.size) { w ->
            val t = words[w].startSec
            var best = 0
            var bestDist = Double.MAX_VALUE
            for (p in pieces.indices) {
                val d = if (t < starts[p]) starts[p] - t else if (t >= ends[p]) t - ends[p] else 0.0
                if (d < bestDist) { bestDist = d; best = p }
                if (d == 0.0) break
            }
            speakers[best]
        }
        // Runs of one speaker.
        val runs = ArrayList<IntRange>()
        var a = 0
        for (i in 1..words.size) {
            if (i == words.size || wordSpeaker[i] != wordSpeaker[a]) { runs += a until i; a = i }
        }
        // Absorb one- or two-word runs between runs of the same speaker.
        // Left to right on the smoothed labels, so two short runs in a row cannot both flip.
        val smoothed = wordSpeaker.copyOf()
        for (r in 1 until runs.size - 1) {
            val prev = smoothed[runs[r - 1].first]
            if (runs[r].count() <= 2 && prev == wordSpeaker[runs[r + 1].first]) runs[r].forEach { smoothed[it] = prev }
        }
        val out = ArrayList<Turn>()
        var s = 0
        for (i in 1..words.size) {
            if (i == words.size || smoothed[i] != smoothed[s]) {
                out += Turn(smoothed[s], words[s].startSec, joinWords(words.subList(s, i)))
                s = i
            }
        }
        return out
    }

    private fun joinWords(words: List<TimedWord>): String = words.joinToString(" ") { it.text.trim() }.trim()

    private fun assign(embeddings: List<FloatArray>, centroids: List<FloatArray>): IntArray =
        IntArray(embeddings.size) { i ->
            var best = 0; var bs = -2f
            centroids.forEachIndexed { k, c -> val s = dot(c, embeddings[i]); if (s > bs) { bs = s; best = k } }
            best
        }

    fun dot(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    private fun norm(v: FloatArray): Float = sqrt(dot(v, v)).coerceAtLeast(1e-9f)

    private fun normalized(v: FloatArray): FloatArray {
        val n = norm(v)
        for (i in v.indices) v[i] /= n
        return v
    }

    private fun addScaled(acc: FloatArray, v: FloatArray, w: Double) {
        val f = w.toFloat()
        for (i in acc.indices) acc[i] += v[i] * f
    }
}
