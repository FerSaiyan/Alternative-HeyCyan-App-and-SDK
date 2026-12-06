package com.fersaiyan.cyanbridge.ai.speaker

import com.fersaiyan.cyanbridge.shared.audio.PcmEnergy

/**
 * "Answer only my voice" for a live, streaming session (Gemini Live): hold each utterance's onset locally, check the
 * speaker, then flush the held audio in one burst and stream the rest of the utterance live. Audio of an utterance
 * that the check rejects is never sent.
 *
 * Pure and clock-free (time is counted in samples), so Android and iOS can share it: feed every microphone frame
 * (16 kHz mono PCM16, any frame size) to [onFrame] and act on the returned [Event]s in order; run each
 * [Event.Check] with the voice profile (VoiceProfile.check on Android, VoiceProfileEngine.check on iOS) and report it
 * through [onCheckResult]. Frames keep arriving while a check runs; they are held too.
 *
 * Per utterance: IDLE (nothing sent; a short pre-roll is kept) → HOLDING (onset seen, audio held) → CHECKING (check
 * requested, audio still held) → OPEN (held audio sent as one burst, then live) or BLOCKED (held audio dropped,
 * nothing sent until the utterance ends) → IDLE after [Config.endSilenceMs] of silence. Like the question check it
 * fails open: a check that errs, finds too little speech, or takes longer than [Config.checkTimeoutMs] passes.
 *
 * Costs, by design: the first [Config.checkAfterVoicedMs] of each utterance plus the check (a few ms on a GPU/NPU,
 * ~40-200 ms on a CPU) reach the model late, then all at once; barge-in over the model's reply is delayed by the
 * same amount. Speech that runs on without a pause of [Config.endSilenceMs] is one utterance: a second voice that
 * joins mid-utterance is not re-checked.
 */
class HoldThenBurstGate(private val config: Config = Config()) {
    data class Config(
        val sampleRate: Int = SpeakerMath.SAMPLE_RATE,
        /** Audio kept from before the onset, so the first syllable is not cut off. */
        val preRollMs: Long = 300,
        /** A voiced run this long starts an utterance (QuestionEndpoint's minimum onset). */
        val onsetMs: Long = 80,
        /** Voiced speech held before the check runs: enough for one scored window (0.8 s trimmed) plus margin. */
        val checkAfterVoicedMs: Long = 1_200,
        /** Hold at most this long after the onset before checking what there is. */
        val maxHoldMs: Long = 2_500,
        /** Silence that ends an utterance. */
        val endSilenceMs: Long = 700,
        /** A check that has not answered after this much further audio fails open. */
        val checkTimeoutMs: Long = 1_500,
        /** RMS a frame must reach to count as voiced (the question endpoint's threshold). */
        val voicedRms: Double = SpeakerMath.VOICED_RMS,
    )

    enum class State { IDLE, HOLDING, CHECKING, OPEN, BLOCKED }

    sealed interface Event {
        /** Send [pcm] to the live session now: [burst] is the held onset of a passed utterance, else live audio. */
        class Send(val pcm: ShortArray, val burst: Boolean) : Event

        /** Nothing of this frame may be sent; a platform that needs a steady stream may send [samples] zeros. */
        class Silence(val samples: Int) : Event

        /** Check the speaker of [pcm] (the held utterance so far) and report it with [onCheckResult]([id], ...). */
        class Check(val id: Int, val pcm: ShortArray) : Event

        /** The utterance passed ([reason]: wearer, uncertain, too_short, timeout, ...) after [heldMs] of holding. */
        data class Passed(val reason: String, val heldMs: Long) : Event

        /** The utterance was another voice: its audio was dropped and nothing of it was sent. */
        data class Blocked(val reason: String) : Event
    }

    var state: State = State.IDLE
        private set

    private val preRoll = ArrayDeque<ShortArray>()
    private var preRollSamples = 0
    private val held = ArrayList<ShortArray>()
    private var heldSamples = 0
    private var voicedRunSamples = 0
    private var heldVoicedSamples = 0
    private var silentSamples = 0
    private var samplesSinceCheck = 0
    private var checkId = 0

    private fun ms(samples: Int): Long = samples * 1000L / config.sampleRate

    fun onFrame(frame: ShortArray): List<Event> {
        if (frame.isEmpty()) return emptyList()
        val voiced = PcmEnergy.rms(frame) >= config.voicedRms
        if (voiced) {
            voicedRunSamples += frame.size
            silentSamples = 0
        } else {
            voicedRunSamples = 0
            // Capped: only "at least endSilenceMs" matters, and a long idle stream must not overflow.
            silentSamples = minOf(silentSamples + frame.size, config.sampleRate * 60)
        }
        val ended = ms(silentSamples) >= config.endSilenceMs
        return when (state) {
            State.IDLE -> {
                keepPreRoll(frame)
                if (ms(voicedRunSamples) >= config.onsetMs) {
                    held.clear()
                    heldSamples = 0
                    preRoll.forEach(::hold)
                    preRoll.clear()
                    preRollSamples = 0
                    heldVoicedSamples = voicedRunSamples
                    state = State.HOLDING
                }
                listOf(Event.Silence(frame.size))
            }
            State.HOLDING -> {
                hold(frame)
                if (voiced) heldVoicedSamples += frame.size
                if (ended || ms(heldVoicedSamples) >= config.checkAfterVoicedMs || ms(heldSamples) >= config.maxHoldMs) {
                    state = State.CHECKING
                    samplesSinceCheck = 0
                    checkId++
                    listOf(Event.Silence(frame.size), Event.Check(checkId, heldPcm()))
                } else {
                    listOf(Event.Silence(frame.size))
                }
            }
            State.CHECKING -> {
                hold(frame)
                samplesSinceCheck += frame.size
                if (ms(samplesSinceCheck) >= config.checkTimeoutMs) {
                    checkId++ // the late answer is ignored
                    pass("timeout", ended)
                } else {
                    listOf(Event.Silence(frame.size))
                }
            }
            State.OPEN -> {
                if (ended) toIdle()
                listOf(Event.Send(frame, burst = false))
            }
            State.BLOCKED -> {
                if (ended) toIdle()
                listOf(Event.Silence(frame.size))
            }
        }
    }

    /** The answer to [Event.Check] [id]: [answer] false only for a confident other voice. Stale answers are ignored. */
    fun onCheckResult(id: Int, answer: Boolean, reason: String): List<Event> {
        if (state != State.CHECKING || id != checkId) return emptyList()
        val ended = ms(silentSamples) >= config.endSilenceMs
        if (answer) return pass(reason, ended)
        dropHeld()
        if (ended) toIdle() else state = State.BLOCKED
        return listOf(Event.Blocked(reason))
    }

    /** Forget everything (a new session, or the microphone restarted). */
    fun reset() {
        dropHeld()
        toIdle()
        voicedRunSamples = 0
        checkId++
    }

    private fun pass(reason: String, ended: Boolean): List<Event> {
        val heldMs = ms(heldSamples)
        val burst = heldPcm()
        dropHeld()
        if (ended) toIdle() else state = State.OPEN
        return listOf(Event.Passed(reason, heldMs), Event.Send(burst, burst = true))
    }

    private fun toIdle() {
        state = State.IDLE
        preRoll.clear()
        preRollSamples = 0
        silentSamples = 0
    }

    private fun keepPreRoll(frame: ShortArray) {
        preRoll.addLast(frame.copyOf())
        preRollSamples += frame.size
        val limit = (config.preRollMs * config.sampleRate / 1000).toInt()
        while (preRoll.size > 1 && preRollSamples - preRoll.first().size >= limit) {
            preRollSamples -= preRoll.removeFirst().size
        }
    }

    private fun hold(frame: ShortArray) {
        held += frame.copyOf()
        heldSamples += frame.size
    }

    private fun dropHeld() {
        held.clear()
        heldSamples = 0
        heldVoicedSamples = 0
        samplesSinceCheck = 0
    }

    private fun heldPcm(): ShortArray {
        val out = ShortArray(heldSamples)
        var at = 0
        held.forEach { it.copyInto(out, at); at += it.size }
        return out
    }
}
