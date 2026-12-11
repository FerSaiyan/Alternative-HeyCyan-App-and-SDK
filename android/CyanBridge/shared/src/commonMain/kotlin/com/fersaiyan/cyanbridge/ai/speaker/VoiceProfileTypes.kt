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
data class RecordedPhrase(val pcm: ShortArray, val inputRoute: String) {
    /** The microphone [inputRoute] names, as the enrollment screen tells it. */
    val microphone: EnrollmentMicrophone? get() = EnrollmentMicrophone.of(inputRoute)
}

/**
 * The microphone an enrollment take records with. Enrollment records where questions do (the channel is what the
 * score depends on: host 2026-12-11, questions over 8 kHz HFP scored 0.56-0.64 against a phone-mic template and
 * 0.72-0.79 against an HFP one): only the glasses' microphone. Profiles recorded earlier with the phone's are kept.
 */
enum class EnrollmentMicrophone {
    /** The glasses' Bluetooth headset (HFP/SCO) microphone or their own audio stream. */
    GLASSES,

    /** Only the phone's microphone is available: takes are refused ([GlassesMicrophoneRequiredException]). */
    PHONE,
    ;

    companion object {
        /** Android "bluetooth_sco", "ble_headset", "glasses_sdk"; iOS "bluetooth_hfp"; both "phone_mic". */
        fun of(inputRoute: String): EnrollmentMicrophone? = when (inputRoute) {
            "phone_mic" -> PHONE
            "bluetooth_sco", "bluetooth_hfp", "ble_headset", "glasses_sdk" -> GLASSES
            else -> null
        }
    }
}

/**
 * Thrown by an enrollment recorder when no glasses microphone can record the take (none connected, or their Bluetooth
 * microphone did not come up): enrollment never records with the phone's microphone, and the screen asks to connect
 * and wear the glasses.
 */
class GlassesMicrophoneRequiredException : IllegalStateException("No glasses microphone is connected")
