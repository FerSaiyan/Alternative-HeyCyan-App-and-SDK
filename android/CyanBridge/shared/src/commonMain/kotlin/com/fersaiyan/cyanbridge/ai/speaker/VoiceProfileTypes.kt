package com.fersaiyan.cyanbridge.ai.speaker

/** Voice-profile value types, common to Android (VoiceProfile, VoiceEnrollmentStore) and iOS (VoiceProfileEngine). */

sealed interface TemplateResult {
    data class Ready(val template: SpeakerTemplate) : TemplateResult
    /** Enrollment is saved; the template is built once the model is installed. */
    data class ModelMissing(val spec: SpeakerModelSpec) : TemplateResult
    data object NotEnrolled : TemplateResult
    data class Failed(val message: String) : TemplateResult
}

/** Speaker similarity of one utterance against the enrolled template. Numbers only. */
data class SpeakerScore(
    val modelId: String,
    /** Mean window cosine against the template. */
    val score: Float,
    val maxWindow: Float,
    val windows: Int,
    val speechMs: Long,
    val elapsedMs: Long,
)

/**
 * Outcome of the "Answer only my voice" check for one question. [answer] is false only for a
 * confident other speaker; every other case (no model yet, too little speech, uncertain score,
 * an error) fails open. [reason] goes to the diagnostic log; it never holds audio or text.
 */
data class SpeakerCheck(val answer: Boolean, val reason: String, val score: SpeakerScore? = null)

data class EnrollmentInfo(
    val languageTag: String,
    val inputRoute: String,
    val phraseCount: Int,
    val consentAtMs: Long,
    val completedAtMs: Long,
)

data class SpeakerTemplate(
    val modelId: String,
    val vector: FloatArray,
    val windows: Int,
    val minLeaveOneOut: Float,
    val createdAtMs: Long,
)

/** One enrollment take: 16 kHz mono PCM16 and the input it came from ("phone_mic", "bluetooth_hfp", ...). */
data class RecordedPhrase(val pcm: ShortArray, val inputRoute: String)
