package com.fersaiyan.cyanbridge.ai.transcription.diarization

import com.fersaiyan.cyanbridge.shared.transcription.SpeakerDiarization
import com.fersaiyan.cyanbridge.ai.transcription.AudioPcmDecoder
import com.fersaiyan.cyanbridge.shared.transcription.SpeakerDiarization.Piece
import com.fersaiyan.cyanbridge.shared.transcription.SpeakerDiarization.TimedWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class SpeakerDiarizationTest {
    private fun tone(seconds: Double, amp: Double) = ShortArray((seconds * 16_000).toInt()) { (amp * sin(2 * PI * 220 * it / 16_000)).toInt().toShort() }
    private fun silence(seconds: Double) = ShortArray((seconds * 16_000).toInt()) { (Random(it).nextInt(-5, 6)).toShort() }

    @Test fun `speech pieces bridge short gaps, drop short runs and cut long ones with a capped threshold for mostly-speech audio`() {
        // 2 s speech, 0.2 s gap (bridged), 2 s speech, 1 s silence, 0.5 s blip (dropped), 1 s silence, 9 s speech.
        val pcm = tone(2.0, 3000.0) + silence(0.2) + tone(2.0, 3000.0) + silence(1.0) + tone(0.5, 3000.0) +
            silence(1.0) + tone(9.0, 3000.0) + silence(1.0)
        val pieces = SpeakerDiarization.speechPieces(pcm, offset = 16_000L)
        assertEquals(2 + 3, pieces.size) // 4.2 s run -> 2 pieces (max 4 s), 9 s run -> 3
        assertEquals(16_000L, pieces.first().start)
        assertEquals(4.2, pieces[0].seconds + pieces[1].seconds, 0.03)
        assertTrue(pieces.drop(1).all { it.seconds <= SpeakerDiarization.MAX_PIECE_SEC + 1e-9 })
    }

    @Test fun `three voices are found and numbered by first appearance`() {
        val rnd = Random(7)
        fun unit(v: FloatArray) = v.also { val n = kotlin.math.sqrt(v.sumOf { (it * it).toDouble() }).toFloat(); for (i in v.indices) v[i] /= n }
        val voices = List(3) { unit(FloatArray(256) { rnd.nextFloat() - 0.5f }) }
        val order = listOf(2, 2, 0, 1, 0, 2, 1, 1, 0, 2)
        val emb = order.map { v -> unit(FloatArray(256) { voices[v][it] + 0.02f * (rnd.nextFloat() - 0.5f) }) }
        val labels = SpeakerDiarization.cluster(emb, DoubleArray(emb.size) { 3.0 })
        assertEquals(listOf(0, 0, 1, 2, 1, 0, 2, 2, 1, 0), labels.toList())
    }

    @Test fun `words follow their piece and short interruptions are absorbed`() {
        val pieces = listOf(Piece(0, 48_000), Piece(48_000, 64_000), Piece(64_000, 128_000), Piece(160_000, 200_000))
        val speakers = intArrayOf(1, 0, 1, 0)
        val words = listOf(
            TimedWord(0.1, "Hello"), TimedWord(0.6, "everyone,"), TimedWord(1.2, "welcome."),
            TimedWord(3.2, "Hi."), // piece 1, speaker 0, but alone between speaker 1 runs
            TimedWord(4.2, "Let's"), TimedWord(4.6, "start."),
            TimedWord(9.6, "Thanks"), TimedWord(9.8, "for"), TimedWord(10.1, "having"), TimedWord(10.4, "me."), // nearest: piece 3
        )
        val turns = SpeakerDiarization.turns(words, pieces, speakers)
        assertEquals(2, turns.size)
        assertEquals(1, turns[0].speaker) // cluster ids
        assertEquals("Hello everyone, welcome. Hi. Let's start.", turns[0].text)
        assertEquals(0, turns[1].speaker)
        assertEquals(9.6, turns[1].startSec, 1e-9)
    }

    /** Local only: the Kotlin port against the host prototype on an AMI meeting (~/nvme_tmp/diar-ami-20261202). */
    @Test fun `matches the host prototype on an AMI meeting`() {
        val dir = File(System.getProperty("user.home"), "nvme_tmp/diar-ami-20261202")
        val wav = File(dir, "data/ES2004a.wav")
        val ref = File(dir, "parity_ES2004a.txt")
        assumeTrue("AMI parity fixture not on this machine", wav.isFile && ref.isFile)
        val rows = ref.readLines().drop(1).map { it.split(' ') }
        val pcm = AudioPcmDecoder.decodeMono(wav).samples
        val pieces = SpeakerDiarization.speechPieces(pcm)
        assertEquals(rows.map { it[0].toLong() to it[1].toLong() }, pieces.map { it.start to it.end })
        val emb = rows.map { r -> FloatArray(256) { r[3 + it].toFloat() } }
        val labels = SpeakerDiarization.cluster(emb, DoubleArray(pieces.size) { pieces[it].seconds })
        val agree = labels.indices.count { labels[it] == rows[it][2].toInt() }
        assertTrue("labels agree on $agree/${labels.size}", agree >= labels.size * 0.98)
    }
}
