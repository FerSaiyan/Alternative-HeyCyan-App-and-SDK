package com.fersaiyan.cyanbridge.ai.speaker

import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpeakerFilterPoliciesTest {
    private fun tone(ms: Int) = ShortArray(16 * ms) { (4_000 * sin(2 * PI * 220 * it / 16_000.0)).toInt().toShort() }
    private fun silence(ms: Int) = ShortArray(16 * ms)

    @Test fun approvalsAreCheckedOnlyWithTheFilterOnAndAnOnDeviceTranscriber() {
        assertEquals(ApprovalVoicePolicy.Capture.WEARER_CHECKED, ApprovalVoicePolicy.capture(filterActive = true, onDeviceTranscriber = true))
        // Filter on, nothing to transcribe a recording: the old recognizer path (logged as unfiltered).
        assertEquals(ApprovalVoicePolicy.Capture.RECOGNIZER, ApprovalVoicePolicy.capture(filterActive = true, onDeviceTranscriber = false))
        assertEquals(ApprovalVoicePolicy.Capture.RECOGNIZER, ApprovalVoicePolicy.capture(filterActive = false, onDeviceTranscriber = true))
    }

    @Test fun anotherVoiceNeitherApprovesNorDeniesAndTheApprovalKeepsWaiting() {
        // Even when the other voice's words were transcribed, they are never classified.
        assertEquals(ApprovalVoicePolicy.Step.NOT_WEARER_KEEP_WAITING, ApprovalVoicePolicy.step("yes", blockedByVoiceFilter = true))
        assertEquals(ApprovalVoicePolicy.Step.NOT_WEARER_KEEP_WAITING, ApprovalVoicePolicy.step(null, blockedByVoiceFilter = true))
        assertEquals(ApprovalVoicePolicy.Step.ACCEPT, ApprovalVoicePolicy.step("no", blockedByVoiceFilter = false))
        assertEquals(ApprovalVoicePolicy.Step.NO_REPLY, ApprovalVoicePolicy.step(" ", blockedByVoiceFilter = false))
        assertEquals(ApprovalVoicePolicy.Step.NO_REPLY, ApprovalVoicePolicy.step(null, blockedByVoiceFilter = false))
    }

    @Test fun phrasesAreLabelledOnlyForConfidentVerdicts() {
        assertEquals(SpeakerLabel.YOU, SpeakerLabelPolicy.label("wearer"))
        assertEquals(SpeakerLabel.OTHER, SpeakerLabelPolicy.label("not_wearer"))
        listOf("uncertain", "too_short", "model_missing", "not_enrolled", "template_failed", "error").forEach {
            assertNull(SpeakerLabelPolicy.label(it), it)
        }
        SpeakerLabel.entries.forEach { assertEquals(it, SpeakerLabelPolicy.fromStored(SpeakerLabelPolicy.stored(it))) }
        assertNull(SpeakerLabelPolicy.fromStored(null))
    }

    @Test fun labelsNeedAProfileAndroid13AndAnOnDeviceRecognizerButNotTheQuestionSwitch() {
        assertTrue(SpeakerLabelPolicy.labelsEnabled(enrolled = true, sdkInt = 33, onDeviceRecognizer = true))
        assertFalse(SpeakerLabelPolicy.labelsEnabled(enrolled = true, sdkInt = 32, onDeviceRecognizer = true))
        assertFalse(SpeakerLabelPolicy.labelsEnabled(enrolled = false, sdkInt = 35, onDeviceRecognizer = true))
        assertFalse(SpeakerLabelPolicy.labelsEnabled(enrolled = true, sdkInt = 35, onDeviceRecognizer = false))
    }

    @Test fun captionsLeaveOutOnlyTheWearer() {
        assertFalse(SpeakerLabelPolicy.caption(SpeakerLabel.YOU))
        assertTrue(SpeakerLabelPolicy.caption(SpeakerLabel.OTHER))
        assertTrue(SpeakerLabelPolicy.caption(null), "uncertain phrases are captioned")
    }

    @Test fun translatorSkipsTheWearerByDefaultAndTranslatesThemForTheOtherPersonInTwoWay() {
        val p = TranslatorPhrasePolicy
        assertEquals(TranslatorPhrasePolicy.Action.SKIP, p.action(SpeakerLabel.YOU, twoWay = false))
        assertEquals(TranslatorPhrasePolicy.Action.TO_WEARER, p.action(SpeakerLabel.OTHER, twoWay = false))
        assertEquals(TranslatorPhrasePolicy.Action.TO_WEARER, p.action(null, twoWay = false))
        assertEquals(TranslatorPhrasePolicy.Action.TO_OTHER_PERSON, p.action(SpeakerLabel.YOU, twoWay = true))
        assertEquals(TranslatorPhrasePolicy.Action.TO_WEARER, p.action(SpeakerLabel.OTHER, twoWay = true))
        assertEquals(TranslatorPhrasePolicy.Action.TO_WEARER, p.action(null, twoWay = true), "uncertain goes to the wearer")
    }

    @Test fun twoWayNeedsAProfileAndroid13TheirLanguageAndBothRecognizers() {
        val p = TranslatorPhrasePolicy
        fun b(enrolled: Boolean = true, sdk: Int = 34, auto: Boolean = false, theirs: Boolean = true, yours: Boolean = true) =
            p.twoWayBlocker(enrolled, sdk, auto, theirs, yours)
        assertNull(b())
        assertEquals(TranslatorPhrasePolicy.TwoWayBlocker.NO_VOICE_PROFILE, b(enrolled = false, sdk = 30))
        assertEquals(TranslatorPhrasePolicy.TwoWayBlocker.ANDROID_TOO_OLD, b(sdk = 32))
        assertEquals(TranslatorPhrasePolicy.TwoWayBlocker.NEEDS_THEIR_LANGUAGE, b(auto = true))
        assertEquals(TranslatorPhrasePolicy.TwoWayBlocker.NO_ON_DEVICE_RECOGNIZER, b(yours = false))
        assertEquals(TranslatorPhrasePolicy.TwoWayBlocker.NO_ON_DEVICE_RECOGNIZER, b(theirs = false))
    }

    @Test fun localModelsSpeechLabelsAndTwoWayNeedOnlyTheProfileAndTheirLanguage() {
        // Local Models: the plugin records each utterance itself and Parakeet or Gemma hear it (any Android version).
        assertTrue(SpeakerLabelPolicy.labelsEnabledOnLocalSpeech(enrolled = true))
        assertFalse(SpeakerLabelPolicy.labelsEnabledOnLocalSpeech(enrolled = false))
        val p = TranslatorPhrasePolicy
        fun local(enrolled: Boolean = true, sdk: Int = 30, auto: Boolean = false) =
            p.twoWayBlocker(enrolled, sdk, auto, theirLanguageRecognizer = false, yourLanguageRecognizer = false, localSpeech = true)
        assertNull(local())
        assertNull(local(sdk = 34))
        assertEquals(TranslatorPhrasePolicy.TwoWayBlocker.NO_VOICE_PROFILE, local(enrolled = false))
        assertEquals(TranslatorPhrasePolicy.TwoWayBlocker.NEEDS_THEIR_LANGUAGE, local(auto = true))
        // The default skip / two-way / captions-others-only rules are the same on both paths.
        assertEquals(TranslatorPhrasePolicy.Action.SKIP, p.action(SpeakerLabel.YOU, twoWay = false))
        assertFalse(SpeakerLabelPolicy.caption(SpeakerLabel.YOU))
    }

    @Test fun aFinishedPhraseIsTakenWhole() {
        val buffer = PhraseAudioBuffer()
        // A pause inside the phrase, then the silence the recognizer ended the segment on.
        buffer.append(silence(200) + tone(800) + silence(400) + tone(600) + silence(500))
        assertEquals(16 * 2_500, buffer.takeSegment().size)
        assertEquals(0L, buffer.bufferedMs)
    }

    @Test fun theNextPhraseAlreadyUnderWayStaysForTheNextSegment() {
        val buffer = PhraseAudioBuffer()
        buffer.append(tone(1_000) + silence(400) + tone(300))
        val first = buffer.takeSegment()
        assertEquals(16 * 1_400, first.size)
        assertEquals(300L, buffer.bufferedMs)
        buffer.append(tone(500) + silence(400))
        assertEquals(16 * 1_200, buffer.takeSegment().size)
    }

    @Test fun oldestAudioIsDroppedPastTheLimit() {
        val buffer = PhraseAudioBuffer(maxMs = 1_000)
        buffer.append(tone(800))
        buffer.append(tone(800))
        assertEquals(1_000L, buffer.bufferedMs)
    }
}
