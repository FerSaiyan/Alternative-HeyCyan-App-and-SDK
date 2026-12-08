package com.fersaiyan.cyanbridge.ai.speaker

import android.content.Context
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

object SpeakerModels {
    // The hosted models and their thresholds are common code (SpeakerModelSpecs), shared with iOS.
    val ECAPA = SpeakerModelSpecs.ECAPA
    val WESPEAKER_INT8 = SpeakerModelSpecs.WESPEAKER_INT8

    val all = SpeakerModelSpecs.all

    /**
     * WeSpeaker int8 (owner, 2026-11-19): blocks more other voices than ECAPA and is 7x smaller.
     * Templates are per model, so an existing enrollment is re-embedded from its stored phrases.
     * Phones with an NPU build use [preferred] instead.
     */
    val DEFAULT = SpeakerModelSpecs.DEFAULT

    /**
     * NPU embedding variants in cyanbridge-npu-models: Snapdragon builds use the KaldiFbankNpu front end, MediaTek and
     * Exynos builds the v3 log-approximation graph. On the 2026-11-19 LibriSpeech protocol (refit 2026-11-23) both give the same embeddings (min cosine 0.99999976) and the
     * same thresholds, so they share one template id. Their embeddings differ from the int8 CPU model's (mean window
     * cosine 0.953), hence a separate id and template.
     */
    const val NPU_ID = SpeakerModelSpecs.NPU_ID
    private val NPU_VARIANTS = setOf("wespeaker-npu-kaldifbanknpu", "wespeaker-npu-v3-logapprox")

    /** WeSpeaker on the GPU (filterbank front end on the CPU, body on the GPU); see [SpeakerModelSpecs.GPU]. */
    val GPU_FRONT_END = SpeakerModelSpecs.GPU_FRONT_END
    val GPU = SpeakerModelSpecs.GPU

    private const val NPU_BLOCK_BELOW = SpeakerModelSpecs.NPU_BLOCK_BELOW
    private const val NPU_WEARER_AT = SpeakerModelSpecs.NPU_WEARER_AT

    /**
     * The NPU build of WeSpeaker for this phone (about 18x faster than the CPU model, so the check can score more of
     * the question without delaying the answer). Its embeddings differ from the int8 model's, hence its own id and
     * thresholds (fitted 2026-11-23 with the 2026-11-19 protocol, docs/AUDIO_SPEAKER_FILTER.md).
     */
    fun npuFor(context: Context): SpeakerModelSpec? {
        val artifact = NpuArtifacts.forDevice(context, NpuArtifacts.Model.WESPEAKER) ?: return null
        if (artifact.variant !in NPU_VARIANTS) return null
        return SpeakerModelSpec(
            id = NPU_ID,
            displayName = "WeSpeaker ResNet34-LM (NPU)",
            fileName = artifact.localName,
            sizeBytes = artifact.bytes,
            sha256 = artifact.sha256,
            dims = 256,
            license = "Wespeaker/wespeaker-voxceleb-resnet34-LM@f0c48c29, CC BY 4.0",
            blockBelow = NPU_BLOCK_BELOW,
            wearerAt = NPU_WEARER_AT,
            sourceUrl = artifact.url,
            npu = true,
        )
    }

    /**
     * The model this phone uses (owner, 2026-11-23; GPU added 2026-11-27): its NPU build when there is one, else the
     * GPU model, else [DEFAULT]. A model that failed to load is skipped for this app build ([markNpuBroken],
     * [markGpuBroken]); switching between NPU and GPU keeps the template (same id), to or from [DEFAULT] re-embeds
     * the stored phrases.
     */
    fun preferred(context: Context): SpeakerModelSpec =
        npuFor(context)?.takeUnless { npuBroken(context) }
            ?: GPU.takeUnless { it.sourceUrl == null || gpuBroken(context) }
            ?: DEFAULT

    /** Remembers (per app build) that the GPU model failed to load here, so [preferred] skips it. */
    fun markGpuBroken(context: Context) {
        QuestionRouting.speakerGpuBrokenBuild[context] = com.fersaiyan.cyanbridge.BuildConfig.VERSION_CODE
    }

    private fun gpuBroken(context: Context): Boolean =
        QuestionRouting.speakerGpuBrokenBuild[context] == com.fersaiyan.cyanbridge.BuildConfig.VERSION_CODE

    /** Remembers (per app build) that the NPU model failed to load here, so [preferred] falls back to the CPU model. */
    fun markNpuBroken(context: Context) {
        QuestionRouting.speakerNpuBrokenBuild[context] = com.fersaiyan.cyanbridge.BuildConfig.VERSION_CODE
    }

    private fun npuBroken(context: Context): Boolean =
        QuestionRouting.speakerNpuBrokenBuild[context] == com.fersaiyan.cyanbridge.BuildConfig.VERSION_CODE

    fun findById(id: String?): SpeakerModelSpec? = all.firstOrNull { it.id == id }
}
