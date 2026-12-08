package com.fersaiyan.cyanbridge.ai.speaker

/**
 * Spoken approvals (Local Agent, Studio Bridge) with "Answer only my voice": the reply has to come
 * from the wearer. Another voice neither approves nor denies; the app says so and keeps waiting.
 */
object ApprovalVoicePolicy {
    enum class Capture {
        /** Android's speech recognizer records and transcribes the reply, as before (no check). */
        RECOGNIZER,
        /** The app records the reply, checks the speaker and transcribes it on the phone. */
        WEARER_CHECKED,
    }

    /**
     * The filter is off: unchanged. The filter is on but nothing on the phone can transcribe a
     * recording (no on-device recognizer for the language on Android 13+, no Parakeet): unchanged
     * too, and the caller logs the approval as unfiltered.
     */
    fun capture(filterActive: Boolean, onDeviceTranscriber: Boolean): Capture =
        if (filterActive && onDeviceTranscriber) Capture.WEARER_CHECKED else Capture.RECOGNIZER

    enum class Step {
        /** The wearer (or an unscorable reply: the check fails open) said this; classify it. */
        ACCEPT,
        /** A confident other voice: speak the not-your-voice cue and listen again. */
        NOT_WEARER_KEEP_WAITING,
        /** Nobody spoke, or nothing could be transcribed: the caller's "didn't catch that". */
        NO_REPLY,
    }

    fun step(text: String?, blockedByVoiceFilter: Boolean): Step = when {
        blockedByVoiceFilter -> Step.NOT_WEARER_KEEP_WAITING
        text.isNullOrBlank() -> Step.NO_REPLY
        else -> Step.ACCEPT
    }
}

/** Who said a captioned or translated phrase, by the wearer's voice profile. */
enum class SpeakerLabel { YOU, OTHER }

/**
 * Hands-Free Translator and Live Caption Relay tell the wearer's phrases from other people's (owner, 2026-12-07):
 * captions and the default translator leave the wearer's own phrases out; the two-way translator turns them into the
 * other person's language. Uncertain or too short phrases count as other people's: nobody is left uncaptioned.
 */
object SpeakerLabelPolicy {
    /**
     * Labels need an enrolled voice profile (enrollment carries the biometric consent; the "Answer only my voice"
     * switch is about questions and does not matter here) and the phrase audio, which only Android 13+ can hand to
     * the on-device recognizer from the app's own microphone. Otherwise nothing changes.
     */
    fun labelsEnabled(enrolled: Boolean, sdkInt: Int, onDeviceRecognizer: Boolean): Boolean =
        enrolled && sdkInt >= 33 && onDeviceRecognizer

    /**
     * On Local Models the plugins record the microphone themselves and hear each utterance with Parakeet or Gemma
     * (app plugins/speech, PluginSpeechMode): the utterance's audio is there on every Android version, so only the
     * enrolled voice profile counts.
     */
    fun labelsEnabledOnLocalSpeech(enrolled: Boolean): Boolean = enrolled

    /**
     * From a speaker check's verdict ([SpeakerCheck] reason in the app): a confident match is "You", a confident
     * other voice is "Other". Uncertain, too short, no model, errors: no label.
     */
    fun label(reason: String): SpeakerLabel? = when (reason) {
        "wearer" -> SpeakerLabel.YOU
        "not_wearer" -> SpeakerLabel.OTHER
        else -> null
    }

    /** Live Captions: the wearer's own phrases are not captioned (not shown, sent or saved). */
    fun caption(label: SpeakerLabel?): Boolean = label != SpeakerLabel.YOU

    /** Stored form in the plugins' saved history ("you" / "other"); null without a label. */
    fun stored(label: SpeakerLabel?): String? = label?.name?.lowercase()

    fun fromStored(value: String?): SpeakerLabel? = when (value) {
        "you" -> SpeakerLabel.YOU
        "other" -> SpeakerLabel.OTHER
        else -> null
    }
}

/** What Hands-Free Translator does with one finished phrase. */
object TranslatorPhrasePolicy {
    enum class Action {
        /** Not translated: no model call, nothing spoken or shown (the wearer's own phrase, default mode). */
        SKIP,
        /** Their language to yours, in the wearer's ear and on the glasses (today's behaviour). */
        TO_WEARER,
        /** Two-way: the wearer's phrase, re-recognized in their language, to the other person's, on the phone speaker. */
        TO_OTHER_PERSON,
    }

    fun action(label: SpeakerLabel?, twoWay: Boolean): Action = when {
        label != SpeakerLabel.YOU -> Action.TO_WEARER
        twoWay -> Action.TO_OTHER_PERSON
        else -> Action.SKIP
    }

    /** Why "Two-way conversation" cannot be turned on here; null when it can. */
    enum class TwoWayBlocker { NO_VOICE_PROFILE, ANDROID_TOO_OLD, NO_ON_DEVICE_RECOGNIZER, NEEDS_THEIR_LANGUAGE }

    /**
     * Two-way needs the labels ([SpeakerLabelPolicy.labelsEnabled]), a fixed "their language" (the source setting; with
     * auto-detect the wearer's phrases would have no target) and on-device recognition of both languages (the
     * wearer's phrases are recognized again in their own language).
     */
    fun twoWayBlocker(
        enrolled: Boolean,
        sdkInt: Int,
        autoDetect: Boolean,
        theirLanguageRecognizer: Boolean,
        yourLanguageRecognizer: Boolean,
        /**
         * Local Models: the plugin hears utterances with Parakeet or Gemma ([SpeakerLabelPolicy.labelsEnabledOnLocalSpeech]),
         * which also hear the wearer's phrases in their language: no Android version or on-device recognizer needed.
         */
        localSpeech: Boolean = false,
    ): TwoWayBlocker? = when {
        !enrolled -> TwoWayBlocker.NO_VOICE_PROFILE
        !localSpeech && sdkInt < 33 -> TwoWayBlocker.ANDROID_TOO_OLD
        autoDetect -> TwoWayBlocker.NEEDS_THEIR_LANGUAGE
        !localSpeech && (!theirLanguageRecognizer || !yourLanguageRecognizer) -> TwoWayBlocker.NO_ON_DEVICE_RECOGNIZER
        else -> null
    }
}

/**
 * The audio of each recognized phrase in a continuous captioning stream. The microphone appends
 * everything it feeds the recognizer; when the recognizer reports a finished segment,
 * [takeSegment] returns the audio since the previous segment. Speech that started after a pause
 * at the very end (the next phrase, already under way when the result arrived) stays for the next
 * segment, so one phrase is not scored with the start of another.
 */
class PhraseAudioBuffer(
    private val sampleRateHz: Int = SpeakerMath.SAMPLE_RATE,
    private val frameSamples: Int = SpeakerMath.FRAME_SAMPLES,
    private val voicedRms: Double = SpeakerMath.VOICED_RMS,
    /** Silence that separates the next phrase's start from the finished one. */
    private val splitGapMs: Long = 300,
    /** Oldest audio is dropped beyond this (a long monologue is scored on its last part). */
    private val maxMs: Long = 30_000,
) {
    private var buffer = ShortArray(sampleRateHz)
    private var size = 0

    val bufferedMs: Long get() = size * 1000L / sampleRateHz

    fun append(pcm: ShortArray, offset: Int = 0, count: Int = pcm.size - offset) {
        if (count <= 0) return
        if (size + count > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, size + count))
        pcm.copyInto(buffer, size, offset, offset + count)
        size += count
        val max = (maxMs * sampleRateHz / 1000).toInt()
        if (size > max) {
            buffer.copyInto(buffer, 0, size - max, size)
            size = max
        }
    }

    fun takeSegment(): ShortArray {
        val cut = nextPhraseStart()
        val segment = buffer.copyOf(cut)
        buffer.copyInto(buffer, 0, cut, size)
        size -= cut
        return segment
    }

    fun clear() {
        size = 0
    }

    /**
     * Where the next phrase starts. A buffer that ends in [splitGapMs] of silence is one finished
     * phrase (the recognizer ended it on that silence): everything. A buffer that ends in speech
     * has the next phrase under way: it starts after the last silence of at least [splitGapMs],
     * when there is speech before that silence.
     */
    private fun nextPhraseStart(): Int {
        val frames = size / frameSamples
        if (frames == 0) return size
        val voiced = BooleanArray(frames) { f ->
            com.fersaiyan.cyanbridge.shared.audio.PcmEnergy.rms(buffer, f * frameSamples, frameSamples) >= voicedRms
        }
        val gapFrames = (splitGapMs * sampleRateHz / 1000 / frameSamples).toInt().coerceAtLeast(1)
        var f = frames - 1
        while (f >= 0 && !voiced[f]) f--
        if (f < 0 || frames - 1 - f >= gapFrames) return size
        // Walk back over the tail's speech (short pauses inside it included) to a long enough silence.
        var silent = 0
        while (f >= 0) {
            if (voiced[f]) {
                silent = 0
            } else {
                silent++
                if (silent >= gapFrames) {
                    val tailStart = f + silent
                    val speechBefore = (0 until f).any { voiced[it] }
                    return if (speechBefore) tailStart * frameSamples else size
                }
            }
            f--
        }
        return size
    }
}
