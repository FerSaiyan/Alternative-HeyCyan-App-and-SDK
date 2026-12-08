package com.fersaiyan.cyanbridge.localmodels.readiness

import kotlin.math.roundToLong

/** How well this phone runs the prepared local model, from the preparation speed probe ([PhoneSpeedModel.classify]). */
enum class PhoneSpeedClass(val key: String) {
    /** Voice and photo questions about as fast as a cloud model. */
    FAST("fast"),

    /** Usable: voice answers within a few seconds, photos within about ten. */
    OK("ok"),

    /** Voice questions are fine, photo questions take too long. */
    SLOW_PHOTOS("slow_photos"),

    /** Even voice questions take too long: the phone is too slow (or too short of memory) for this model. */
    TOO_SLOW("too_slow"),
    ;

    companion object {
        fun fromKey(key: String?): PhoneSpeedClass? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Raw timings of the preparation speed probe (LiteRtLocalInferenceEngine.speedProbe), stored with the preparation
 * fingerprint. Predictions and the class are computed from them when read ([PhoneSpeedModel]), so a later app version
 * with better constants re-classifies without probing again.
 */
data class SpeedProbeResult(
    val modelId: String,
    /** Catalog family ("gemma", "qwen", ...): the CPU vision encoder cost differs per family. */
    val family: String,
    /** The text model's backend (CPU, GPU, NPU_EXPERIMENTAL). */
    val textBackend: String,
    /** Where photos are encoded: GPU (GPU engine or hybrid), CPU, or null without a vision encoder. */
    val visionBackend: String?,
    /** The model hears audio (voice questions go to it directly); false: on-device speech-to-text first. */
    val hearsAudio: Boolean,
    /** Qwen3.5/LFM2: no saved or cloned system turn, so every question prefills it. */
    val recurrent: Boolean,
    /** Text step: tokens prefilled (system + prompt + template) and send -> first token. */
    val promptTokens: Int,
    val prefillMs: Long,
    /** Text step: tokens after the first one and the time they took. */
    val decodeTokens: Int,
    val decodeMs: Long,
    /** Audio step (audio models): the silent clip's length and send -> first token (encoder + its prefill). */
    val audioClipMs: Long? = null,
    val audioMs: Long? = null,
    /** Vision step: visual tokens of the probe photo, send -> first token, and a vision encoder load it needed first. */
    val imageTokens: Int? = null,
    val photoMs: Long? = null,
    val visionLoadMs: Long? = null,
    /** The whole probe (ms) and why it stopped early, if it did (a question started, an error). */
    val probeMs: Long = 0,
    val stopped: String? = null,
    /** Fast phones: the short prompt's step when the long one ran too (its per-token rate and fixed cost); 0 otherwise. */
    val baseTokens: Int = 0,
    val basePrefillMs: Long = 0,
    /** PreparationFingerprint.encode() of the preparation that ran it. */
    val fingerprint: String = "",
    val atMs: Long = 0,
) {
    /** Prefill tokens per second: between the short and the long prompt when both ran, else the short prompt's average. */
    val prefillTokPerS: Double get() = when {
        baseTokens > 0 && promptTokens > baseTokens && prefillMs > basePrefillMs ->
            ((promptTokens - baseTokens) * 1000.0 / (prefillMs - basePrefillMs)).coerceAtMost(PhoneSpeedModel.MAX_PREFILL_TOK_PER_S)
        prefillMs > 0 -> promptTokens * 1000.0 / prefillMs
        else -> 0.0
    }

    /** The fixed cost of a turn (send -> first token minus the prefill of its tokens), ms. */
    val turnOverheadMs: Long get() {
        val rate = prefillTokPerS
        if (baseTokens <= 0 || rate <= 0.0) return 0
        return (basePrefillMs - baseTokens * 1000.0 / rate).roundToLong().coerceAtLeast(0)
    }
    val decodeTokPerS: Double get() = if (decodeMs > 0 && decodeTokens > 0) decodeTokens * 1000.0 / decodeMs else 0.0

    fun encode(): String = listOf(
        "v" to "1", "model" to modelId, "family" to family, "text" to textBackend, "vision" to visionBackend,
        "audio" to hearsAudio.toString(), "recurrent" to recurrent.toString(),
        "pt" to promptTokens.toString(), "pms" to prefillMs.toString(), "dt" to decodeTokens.toString(), "dms" to decodeMs.toString(),
        "aclip" to audioClipMs?.toString(), "ams" to audioMs?.toString(),
        "it" to imageTokens?.toString(), "ims" to photoMs?.toString(), "vload" to visionLoadMs?.toString(),
        "probe" to probeMs.toString(), "stopped" to stopped, "fp" to fingerprint, "at" to atMs.toString(),
        "bt" to baseTokens.takeIf { it > 0 }?.toString(), "bms" to basePrefillMs.takeIf { baseTokens > 0 }?.toString(),
    ).filter { it.second != null }.joinToString(";") { (k, v) -> "$k=${escape(v!!)}" }

    companion object {
        private fun escape(v: String) = v.replace("%", "%25").replace(";", "%3B").replace("=", "%3D")
        private fun unescape(v: String) = v.replace("%3D", "=").replace("%3B", ";").replace("%25", "%")

        fun decode(encoded: String?): SpeedProbeResult? {
            if (encoded.isNullOrBlank()) return null
            val m = encoded.split(';').mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) null else part.substring(0, i) to unescape(part.substring(i + 1))
            }.toMap()
            if (m["v"] != "1") return null
            return runCatching {
                SpeedProbeResult(
                    modelId = m.getValue("model"), family = m["family"].orEmpty(), textBackend = m.getValue("text"),
                    visionBackend = m["vision"], hearsAudio = m["audio"] == "true", recurrent = m["recurrent"] == "true",
                    promptTokens = m.getValue("pt").toInt(), prefillMs = m.getValue("pms").toLong(),
                    decodeTokens = m.getValue("dt").toInt(), decodeMs = m.getValue("dms").toLong(),
                    audioClipMs = m["aclip"]?.toLong(), audioMs = m["ams"]?.toLong(),
                    imageTokens = m["it"]?.toInt(), photoMs = m["ims"]?.toLong(), visionLoadMs = m["vload"]?.toLong(),
                    probeMs = m["probe"]?.toLong() ?: 0, stopped = m["stopped"], fingerprint = m["fp"].orEmpty(),
                    atMs = m["at"]?.toLong() ?: 0,
                    baseTokens = m["bt"]?.toInt() ?: 0, basePrefillMs = m["bms"]?.toLong() ?: 0,
                )
            }.getOrNull()
        }
    }
}

/** What the probe predicts for a glasses question on this phone, and its class. */
data class PhoneSpeedVerdict(
    val speedClass: PhoneSpeedClass,
    /** End of speech -> first spoken phrase of a voice question (model ready), ms. */
    val voiceMs: Long,
    /** End of speech -> first spoken phrase of a question that needs a photo ([camera], model ready), ms; null without vision. */
    val photoMs: Long?,
    /** The photo time came from the measured photo step (true) or from the text speed (false). */
    val photoMeasured: Boolean,
)

/**
 * Predicted question times from the probe's timings, and the phone class. Constants come from the Device Run benches of
 * 2026-12-07 (~/nvme_tmp/compare-251-261, docs/local-models.md "Speed check in the preparation step").
 */
object PhoneSpeedModel {
    /** End of speech until the decision can start: early start at ~0.5 s, the endpoint and voice check at ~1.0 s. */
    const val VOICE_START_MS = 700L

    /** A spoken question's audio (the bench's 2-3 s questions). */
    const val QUESTION_AUDIO_MS = 2_500L

    /** Tokens written before the first spoken phrase is complete ("[answer] Canberra is the capital."). */
    const val FIRST_PHRASE_TOKENS = 10

    /** The route tag ("[camera]") before a photo is asked for. */
    const val TAG_TOKENS = 3

    /** Text tokens of a transcribed question in the user turn (with the time line). */
    const val TRANSCRIPT_TOKENS = 40

    /** The spoken decision system turn (prefilled by every question of a recurrent model; primed otherwise). */
    const val SYSTEM_TURN_TOKENS = 600

    /** On-device speech-to-text after the end of speech for a model that cannot hear audio. */
    const val STT_MS = 1_200L

    /** The glasses photo arrives this long after it is asked for (HeyCyan photo-first average). */
    const val PHOTO_TRANSFER_MS = 1_500L

    /**
     * The CPU vision encoder's cost in the text model's prefill-token equivalents (CPU photo time ~= (this + visual
     * tokens) / CPU prefill rate). Gemma 4 E2B: moto g05 encoder 25-27 s at ~57 tokens/s (PhotoProfileTest).
     */
    val CPU_VISION_TOKEN_EQUIVALENT = mapOf("gemma" to 1_450, "qwen" to 600)
    const val CPU_VISION_TOKEN_EQUIVALENT_DEFAULT = 1_450

    /**
     * Class thresholds on the predicted end of speech -> first spoken phrase (model ready), from the 2026-12-07 Device
     * Run benches (Gemma 4 E2B, 280 visual tokens; voice = S2 2 s, photo = S4 [camera] 2 s, medians):
     * Fold6 1.3 / 3.9 s, S24 Ultra 1.3 / 3.9, S24 Exynos 1.7 / 5.5 -> fast; Galaxy A35 (6 GB, hybrid) 3.1 / 12.6 -> ok;
     * Galaxy A14 5G (4 GB, CPU) 3.7 / 24.0 -> slow_photos; moto g05 (4 GB, CPU) 5.8 / 40.5 -> too_slow.
     * Fast: voice within [FAST_VOICE_MS] and photos within [FAST_PHOTO_MS].
     */
    const val FAST_VOICE_MS = 2_500L
    const val FAST_PHOTO_MS = 8_000L

    /** Photo questions slower than this: [PhoneSpeedClass.SLOW_PHOTOS] (a blind user waits over 20 s for a photo answer). */
    const val SLOW_PHOTO_MS = 20_000L

    /** Voice questions slower than this: [PhoneSpeedClass.TOO_SLOW] (moto g05 5.8 s; A14 3.7 s stays usable for voice). */
    const val TOO_SLOW_VOICE_MS = 5_000L

    /** A rate measured between two GPU prefills a few ms apart means nothing beyond this. */
    const val MAX_PREFILL_TOK_PER_S = 5_000.0

    /** A GPU vision encoder next to a CPU text model (hybrid, 6 GB tier): Galaxy A35 Mali-G68, 280 tokens, 4.9 s. */
    const val HYBRID_GPU_ENCODER_MS = 5_000L

    /** Skip the probe's photo step on the CPU when it would take longer than this (predicted from the text speed). */
    const val MAX_CPU_PHOTO_STEP_MS = 5_000L

    fun cpuVisionTokenEquivalent(family: String): Int = CPU_VISION_TOKEN_EQUIVALENT[family] ?: CPU_VISION_TOKEN_EQUIVALENT_DEFAULT

    /** The photo step predicted from the CPU prefill rate (CPU vision encoder), ms; null without a measurable rate. */
    fun predictedCpuPhotoStepMs(family: String, imageTokens: Int, prefillTokPerS: Double): Long? =
        if (prefillTokPerS <= 0.0) null else ((cpuVisionTokenEquivalent(family) + imageTokens) * 1000.0 / prefillTokPerS).roundToLong()

    /**
     * The photo step with the text model on the CPU: the encoder (CPU: from the CPU prefill rate; GPU, hybrid vision:
     * [HYBRID_GPU_ENCODER_MS]) plus the visual tokens' CPU prefill, ms; null without a measurable rate.
     */
    fun predictedPhotoStepMs(family: String, gpuEncoder: Boolean, imageTokens: Int, prefillTokPerS: Double): Long? = when {
        prefillTokPerS <= 0.0 -> null
        gpuEncoder -> HYBRID_GPU_ENCODER_MS + (imageTokens * 1000.0 / prefillTokPerS).roundToLong()
        else -> predictedCpuPhotoStepMs(family, imageTokens, prefillTokPerS)
    }

    private fun tokensMs(tokens: Int, perS: Double): Long = if (perS <= 0.0) Long.MAX_VALUE / 4 else (tokens * 1000.0 / perS).roundToLong()

    /** End of speech -> the decision's first token (route tag) of a voice question, ms. */
    private fun decisionStartMs(r: SpeedProbeResult): Long {
        val understand = if (r.hearsAudio && r.audioMs != null && (r.audioClipMs ?: 0) > 0) {
            // The clip's encoder + prefill, scaled to the question's length (both grow with the audio).
            (r.audioMs * QUESTION_AUDIO_MS.toDouble() / r.audioClipMs!!).roundToLong()
        } else {
            STT_MS + r.turnOverheadMs + tokensMs(TRANSCRIPT_TOKENS + if (r.recurrent) SYSTEM_TURN_TOKENS else 0, r.prefillTokPerS)
        }
        return VOICE_START_MS + understand
    }

    fun predictedVoiceMs(r: SpeedProbeResult): Long = decisionStartMs(r) + tokensMs(FIRST_PHRASE_TOKENS, r.decodeTokPerS)

    /** The photo step: measured, else predicted for a CPU vision encoder; null when the model has no vision. */
    fun photoStepMs(r: SpeedProbeResult): Pair<Long, Boolean>? {
        if (r.visionBackend == null) return null
        r.photoMs?.let { return it to true }
        val tokens = r.imageTokens ?: 280
        return predictedPhotoStepMs(r.family, r.visionBackend == "GPU", tokens, r.prefillTokPerS)?.let { it to false }
    }

    fun predictedPhotoMs(r: SpeedProbeResult): Long? {
        val (step, _) = photoStepMs(r) ?: return null
        return decisionStartMs(r) + tokensMs(TAG_TOKENS, r.decodeTokPerS) + PHOTO_TRANSFER_MS + step +
            tokensMs(FIRST_PHRASE_TOKENS, r.decodeTokPerS)
    }

    fun verdict(r: SpeedProbeResult): PhoneSpeedVerdict {
        val voice = predictedVoiceMs(r)
        val step = photoStepMs(r)
        val photo = predictedPhotoMs(r)
        val speedClass = when {
            voice > TOO_SLOW_VOICE_MS -> PhoneSpeedClass.TOO_SLOW
            photo != null && photo > SLOW_PHOTO_MS -> PhoneSpeedClass.SLOW_PHOTOS
            voice <= FAST_VOICE_MS && (photo == null || photo <= FAST_PHOTO_MS) -> PhoneSpeedClass.FAST
            else -> PhoneSpeedClass.OK
        }
        return PhoneSpeedVerdict(speedClass, voice, photo, step?.second == true)
    }

    fun classify(r: SpeedProbeResult): PhoneSpeedClass = verdict(r).speedClass
}
