package com.fersaiyan.cyanbridge.ai.speaker

import com.fersaiyan.cyanbridge.shared.audio.PcmEnergy

/**
 * "Answer only my voice" for a continuous Gemini Live microphone: the hold-then-burst gate.
 *
 * Silence goes to Live unchanged. At speech onset (a 20 ms frame at [Config.voicedRms], the
 * question endpoint's threshold) the gate stops sending and holds the audio. As soon as the held
 * utterance has enough voiced audio to score ([Config.minVoicedMs] voiced and
 * [Config.minScoredSamples] of trimmed speech, the same minimum as a question) it asks for one
 * speaker check ([Output.check]); the caller runs it off the audio thread and reports back with
 * [onCheckResult]. Then:
 * - wearer or uncertain (the check's `answer` is true): the held audio goes out at once, in one
 *   burst, and the rest of the utterance streams live, so there is no lasting delay;
 * - a confident other voice: the held audio and the rest of the utterance are replaced by
 *   digital silence of the same length.
 *
 * An utterance ends after [Config.utteranceGapMs] of silence; the next one is checked again.
 * Everything fails open: an utterance that ends before it can be scored is flushed when it ends,
 * a check that has not answered after [Config.checkTimeoutMs] flushes, and an utterance that
 * stays unscorable for [Config.maxUnscoredHoldMs] (sparse speech) flushes.
 *
 * Why silence instead of nothing while blocked: Live's server-side activity detection then sees a
 * continuous stream, so a turn it may have opened (on the pre-roll, or on the wearer's speech just
 * before) ends normally instead of waiting on a stalled stream, and the stream stays in step with
 * the wall clock. It costs what the always-on stream costs today (silence is streamed between
 * turns anyway).
 *
 * While blocked, the gate holds and checks again after [Config.blockRecheckMs] of continuous
 * blocked audio, so the wearer who speaks right after another voice (no gap) or in steady noise is
 * not shut out for long.
 *
 * Audio is 16 kHz mono PCM16 little endian, in chunks of any size. Time for gaps and holds is
 * counted in audio samples; only the check timeout uses the caller's clock. Not thread safe: the
 * caller serialises calls (GeminiLiveClient holds its PCM lock). Pure Kotlin, no platform calls.
 */
class LiveSpeakerGate(private val config: Config = Config()) {
    data class Config(
        val sampleRateHz: Int = SpeakerMath.SAMPLE_RATE,
        val frameSamples: Int = SpeakerMath.FRAME_SAMPLES,
        val voicedRms: Double = SpeakerMath.VOICED_RMS,
        /** Audio before the onset that is scored with the utterance (it was already sent). */
        val preRollMs: Long = 200,
        /**
         * Silence that ends an utterance. Live's own end of speech is 500 ms of silence
         * (GeminiLiveProtocol silenceDurationMs); a short reply held to the end goes out with this
         * much silence behind it, so Live ends the turn on arrival and the reply is ~140 ms later
         * than without the gate. Pauses inside a sentence are shorter.
         */
        val utteranceGapMs: Long = 640,
        /** A check that has not answered by then fails open (the held audio is sent). */
        val checkTimeoutMs: Long = 1_500,
        /** Speech that cannot be scored after this much held audio is sent (fails open). */
        val maxUnscoredHoldMs: Long = 2_500,
        /** While blocking, hold and check again after this much continuous blocked audio. */
        val blockRecheckMs: Long = 2_000,
        val minVoicedMs: Long = 500,
        val minScoredSamples: Int = 12_800,
    )

    enum class State { IDLE, HOLDING, PASSING, BLOCKING }

    /** Why held audio was released or dropped; for the numbers-only log line. */
    enum class Decision {
        /** The check heard the wearer, or was uncertain: burst, then live. */
        PASS,
        /** A confident other voice: the held audio was replaced by silence. */
        BLOCK,
        /** The check did not answer in time. */
        TIMEOUT,
        /** The utterance ended before it could be scored. */
        SHORT,
        /** Too little voiced audio to score after [Config.maxUnscoredHoldMs]. */
        UNSCORED,
        /** The caller paused or stopped the stream ([flush]). */
        FLUSHED,
    }

    /** One release of held audio: [holdMs] of audio was held, [burstBytes] went out at once (silence when blocked). */
    data class Event(val decision: Decision, val holdMs: Long, val burstBytes: Int, val checkMs: Long?)

    /** Speaker check to run on [pcm] (pre-roll and the held utterance); answer with [onCheckResult] and [id]. */
    class CheckRequest(val id: Int, val pcm: ShortArray)

    /** What to send now, in order; a check to start; a decision to log. */
    class Output(val send: List<ByteArray>, val check: CheckRequest? = null, val event: Event? = null) {
        companion object {
            val NONE = Output(emptyList())
        }
    }

    var state: State = State.IDLE
        private set

    private val preRoll = ArrayDeque<ShortArray>()
    private var preRollSamples = 0
    private val held = mutableListOf<ByteArray>()
    private var heldSamples = 0L
    private var heldVoicedSamples = 0L
    /** Pre-roll plus held audio, for scoring; built only while holding. */
    private var scoring = ShortArray(0)
    private var scoringSize = 0
    private var trailingSilence = 0L
    private var blockedSamples = 0L
    private var nextCheckId = 1
    private var pendingCheck: Int? = null
    private var checkStartedAtMs = 0L

    private val gapSamples get() = config.utteranceGapMs * config.sampleRateHz / 1000
    private fun ms(samples: Long) = samples * 1000 / config.sampleRateHz

    /** Offers one microphone chunk; returns what to send now (possibly nothing while holding). */
    fun offer(chunk: ByteArray, nowMs: Long): Output {
        if (chunk.size < 2) return Output.NONE
        val pcm = toShorts(chunk)
        val energy = energy(pcm)
        return when (state) {
            State.IDLE -> if (energy.voiced > 0) {
                startHold(chunk, pcm, energy, withPreRoll = true)
                afterHeld(nowMs)
            } else {
                rememberPreRoll(pcm)
                Output(listOf(chunk))
            }
            State.HOLDING -> {
                hold(chunk, pcm, energy)
                afterHeld(nowMs)
            }
            State.PASSING -> {
                trackSilence(pcm.size, energy)
                if (trailingSilence >= gapSamples) toIdle()
                Output(listOf(chunk))
            }
            State.BLOCKING -> {
                trackSilence(pcm.size, energy)
                blockedSamples += pcm.size
                when {
                    trailingSilence >= gapSamples -> {
                        toIdle()
                        Output(listOf(ByteArray(chunk.size)))
                    }
                    energy.voiced > 0 && ms(blockedSamples) >= config.blockRecheckMs -> {
                        // Check again: the other voice may have handed over to the wearer without a gap.
                        startHold(chunk, pcm, energy, withPreRoll = false)
                        afterHeld(nowMs)
                    }
                    else -> Output(listOf(ByteArray(chunk.size)))
                }
            }
        }
    }

    /** The speaker check for [id] answered: [answer] false only for a confident other voice. */
    fun onCheckResult(id: Int, answer: Boolean, nowMs: Long): Output {
        if (state != State.HOLDING || pendingCheck != id) return Output.NONE
        val checkMs = nowMs - checkStartedAtMs
        return if (answer) release(Decision.PASS, checkMs) else block(checkMs)
    }

    /** Checks the timeout when no audio arrives (the caller schedules this after [Config.checkTimeoutMs]). */
    fun poll(nowMs: Long): Output {
        if (state != State.HOLDING || pendingCheck == null) return Output.NONE
        if (nowMs - checkStartedAtMs < config.checkTimeoutMs) return Output.NONE
        return release(Decision.TIMEOUT, nowMs - checkStartedAtMs)
    }

    /** Releases held audio (fails open) and returns to idle; for a paused or stopping stream. */
    fun flush(): Output {
        val out = if (state == State.HOLDING) release(Decision.FLUSHED, null) else Output.NONE
        toIdle()
        clearPreRoll()
        return out
    }

    /** Drops everything (a new session). */
    fun reset() {
        held.clear()
        heldSamples = 0
        heldVoicedSamples = 0
        scoringSize = 0
        pendingCheck = null
        clearPreRoll()
        toIdle()
    }

    private fun startHold(chunk: ByteArray, pcm: ShortArray, energy: Energy, withPreRoll: Boolean) {
        state = State.HOLDING
        held.clear()
        heldSamples = 0
        heldVoicedSamples = 0
        scoringSize = 0
        pendingCheck = null
        trailingSilence = 0
        if (withPreRoll) preRoll.forEach(::appendScoring)
        clearPreRoll()
        hold(chunk, pcm, energy)
    }

    private fun hold(chunk: ByteArray, pcm: ShortArray, energy: Energy) {
        held += chunk
        heldSamples += pcm.size
        heldVoicedSamples += energy.voiced
        trackSilence(pcm.size, energy)
        appendScoring(pcm)
    }

    /** After a held chunk: fail-open rules, then the check once the utterance can be scored. */
    private fun afterHeld(nowMs: Long): Output {
        val pending = pendingCheck
        if (pending != null) {
            return if (nowMs - checkStartedAtMs >= config.checkTimeoutMs) release(Decision.TIMEOUT, nowMs - checkStartedAtMs)
            else Output.NONE
        }
        if (trailingSilence >= gapSamples) return release(Decision.SHORT, null)
        if (scorable()) {
            val id = nextCheckId++
            pendingCheck = id
            checkStartedAtMs = nowMs
            return Output(emptyList(), check = CheckRequest(id, scoring.copyOf(scoringSize)))
        }
        if (ms(heldSamples) >= config.maxUnscoredHoldMs) return release(Decision.UNSCORED, null)
        return Output.NONE
    }

    private fun scorable(): Boolean {
        if (ms(heldVoicedSamples) < config.minVoicedMs) return false
        return SpeakerMath.trimToSpeech(scoring.copyOf(scoringSize)).size >= config.minScoredSamples
    }

    /** Sends the held audio now; the rest of the utterance streams live (or the gate idles after a gap). */
    private fun release(decision: Decision, checkMs: Long?): Output {
        val burst = held.toList()
        val event = Event(decision, ms(heldSamples), burst.sumOf { it.size }, checkMs)
        endHold(next = State.PASSING)
        return Output(burst, event = event)
    }

    /** Replaces the held audio by silence of the same length; the rest of the utterance is silenced too. */
    private fun block(checkMs: Long): Output {
        val silence = held.map { ByteArray(it.size) }
        val event = Event(Decision.BLOCK, ms(heldSamples), silence.sumOf { it.size }, checkMs)
        endHold(next = State.BLOCKING)
        blockedSamples = 0
        return Output(silence, event = event)
    }

    private fun endHold(next: State) {
        held.clear()
        heldSamples = 0
        heldVoicedSamples = 0
        scoringSize = 0
        pendingCheck = null
        state = next
        if (trailingSilence >= gapSamples) toIdle()
    }

    private fun toIdle() {
        state = State.IDLE
        blockedSamples = 0
    }

    private fun trackSilence(samples: Int, energy: Energy) {
        trailingSilence = if (energy.voiced > 0) energy.trailingSilence.toLong() else trailingSilence + samples
    }

    private fun rememberPreRoll(pcm: ShortArray) {
        preRoll.addLast(pcm)
        preRollSamples += pcm.size
        val limit = config.preRollMs * config.sampleRateHz / 1000
        while (preRoll.size > 1 && preRollSamples - preRoll.first().size >= limit) {
            preRollSamples -= preRoll.removeFirst().size
        }
    }

    private fun clearPreRoll() {
        preRoll.clear()
        preRollSamples = 0
    }

    private fun appendScoring(pcm: ShortArray) {
        if (scoringSize + pcm.size > scoring.size) {
            scoring = scoring.copyOf(maxOf(scoring.size * 2, scoringSize + pcm.size, config.sampleRateHz))
        }
        pcm.copyInto(scoring, scoringSize)
        scoringSize += pcm.size
    }

    /** Voiced samples in a chunk (20 ms frames at the voiced threshold) and the silence after its last voiced frame. */
    private class Energy(val voiced: Int, val trailingSilence: Int)

    private fun energy(pcm: ShortArray): Energy {
        var voiced = 0
        var lastVoicedEnd = -1
        var offset = 0
        while (offset < pcm.size) {
            val count = minOf(config.frameSamples, pcm.size - offset)
            if (PcmEnergy.rms(pcm, offset, count) >= config.voicedRms) {
                voiced += count
                lastVoicedEnd = offset + count
            }
            offset += count
        }
        return Energy(voiced, if (lastVoicedEnd < 0) pcm.size else pcm.size - lastVoicedEnd)
    }

    private fun toShorts(bytes: ByteArray): ShortArray =
        ShortArray(bytes.size / 2) { i -> ((bytes[2 * i + 1].toInt() shl 8) or (bytes[2 * i].toInt() and 0xff)).toShort() }
}
