package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettings
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs.WalkingAid
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.prefs.store

object WalkingAidPreferences {
    const val MODEL_TYPE_YOLO11 = WalkingAidSettings.MODEL_TYPE_YOLO11
    const val MODEL_TYPE_YOLO_WORLD = WalkingAidSettings.MODEL_TYPE_YOLO_WORLD

    fun isEnabled(context: Context): Boolean = WalkingAid.enabled[context]

    fun getVideoMode(context: Context): WalkingAidVideoMode = WalkingAidSettings.videoMode(WalkingAid.store(context))

    fun setVideoMode(context: Context, mode: WalkingAidVideoMode) {
        WalkingAid.videoMode[context] = mode.name
    }

    fun getMode(context: Context): WalkingAidMode = WalkingAidSettings.mode(WalkingAid.store(context))

    fun setMode(context: Context, mode: WalkingAidMode) {
        WalkingAid.mode[context] = mode.name
    }

    fun getSpeechRate(context: Context): Float = WalkingAid.speechRate[context]

    fun setSpeechRate(context: Context, rate: Float) {
        WalkingAid.speechRate[context] = rate
    }

    /** The processor the wearer chose for the object detector, or null for automatic (the fastest that works). */
    fun getDetectorProcessor(context: Context): com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend? =
        WalkingAid.detectorProcessor[context]?.let { name ->
            com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend.entries.firstOrNull { it.name == name }
        }

    fun setDetectorProcessor(context: Context, backend: com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend?) {
        if (backend == null) WalkingAid.detectorProcessor.remove(WalkingAid.store(context))
        else WalkingAid.detectorProcessor[context] = backend.name
    }

    fun getAnnouncementPauseMs(context: Context): Long = WalkingAid.announcementPauseMs[context]

    fun setAnnouncementPauseMs(context: Context, pauseMs: Long) {
        WalkingAid.announcementPauseMs[context] = pauseMs
    }

    fun isFastNarration(context: Context): Boolean = WalkingAid.fastNarration[context]

    fun setFastNarration(context: Context, enabled: Boolean) {
        WalkingAid.fastNarration[context] = enabled
    }

    fun isClockDirections(context: Context): Boolean = WalkingAid.clockDirections[context]

    fun setClockDirections(context: Context, enabled: Boolean) {
        WalkingAid.clockDirections[context] = enabled
    }

    fun isPhoneVibrationEnabled(context: Context): Boolean = WalkingAid.phoneVibration[context]

    fun setEnabled(context: Context, enabled: Boolean) {
        WalkingAid.enabled[context] = enabled
    }

    fun getCaptureIntervalSeconds(context: Context): Int = WalkingAid.captureIntervalSeconds[context]

    fun setCaptureIntervalSeconds(context: Context, seconds: Int) {
        WalkingAid.captureIntervalSeconds[context] = seconds
    }

    /**
     * Always "local" (owner, 2026-12-03): Walking Aid's detection and depth stay on the phone; only questions the
     * wearer asks may go to the cloud. A "cloud" choice saved by an older version is ignored (the pref is left alone).
     */
    @Suppress("UNUSED_PARAMETER")
    fun getImageDescriptionSource(context: Context): String = "local"

    fun setImageDescriptionSource(context: Context, source: String) {
        WalkingAid.imageDescriptionSource[context] = source
    }

    fun setImageDescriptionCloudModelId(context: Context, modelId: String) {
        WalkingAid.imageDescriptionCloudModelId[context] = modelId
    }

    fun isDepthEnabled(context: Context): Boolean = WalkingAid.depthEnabled[context]

    fun setDepthEnabled(context: Context, enabled: Boolean) {
        WalkingAid.depthEnabled[context] = enabled
    }

    /** Always "local", like [getImageDescriptionSource]: no cloud depth. */
    @Suppress("UNUSED_PARAMETER")
    fun getDepthSource(context: Context): String = "local"

    fun setDepthSource(context: Context, source: String) {
        WalkingAid.depthSource[context] = source
    }

    fun setDepthCloudModelId(context: Context, modelId: String) {
        WalkingAid.depthCloudModelId[context] = modelId
    }

    fun setStateModelSource(context: Context, source: String) {
        WalkingAid.stateModelSource[context] = source
    }

    fun isTtsEnabled(context: Context): Boolean = WalkingAid.ttsEnabled[context]

    fun isSafetyDisclaimerEnabled(context: Context): Boolean = WalkingAid.safetyDisclaimerEnabled[context]

    fun isGoalQuestionEnabled(context: Context): Boolean = WalkingAid.goalQuestionEnabled[context]

    fun getImageHistoryMaxCount(context: Context): Int = WalkingAid.imageHistoryMaxCount[context]

    fun setImageHistoryMaxCount(context: Context, count: Int) {
        WalkingAid.imageHistoryMaxCount[context] = count
    }

    fun getCustomPrompt(context: Context): String = WalkingAid.customPrompt[context]

    fun setCustomPrompt(context: Context, prompt: String) {
        WalkingAid.customPrompt[context] = prompt
    }

    /** Returns the cloud model ID for image description, or null if using local source. */
    fun getImageDescriptionModelOverride(context: Context): String? {
        val source = getImageDescriptionSource(context)
        if (source != "cloud") return null
        return WalkingAid.imageDescriptionCloudModelId[context].ifBlank { null }
    }

    /** Returns the cloud model ID for depth estimation, or null if using local source. */
    fun getDepthModelOverride(context: Context): String? {
        val source = getDepthSource(context)
        if (source != "cloud") return null
        return WalkingAid.depthCloudModelId[context].ifBlank { null }
    }

    /**
     * Always YOLO11n: YOLO-World is no longer offered in settings (2026-12), so a "yolo_world" choice saved by an
     * older version is ignored (the pref itself is left alone).
     */
    @Suppress("UNUSED_PARAMETER")
    fun getYoloModelType(context: Context): String = MODEL_TYPE_YOLO11

    fun setYoloModelType(context: Context, type: String) {
        WalkingAid.yoloModelType[context] = type
    }

    fun getCachedFocusTranslation(context: Context, original: String, source: String): String? =
        WalkingAidSettings.cachedFocusTranslation(WalkingAid.store(context), original, source)

    fun setCachedFocusTranslation(context: Context, original: String, source: String, english: String) =
        WalkingAidSettings.setCachedFocusTranslation(WalkingAid.store(context), original, source, english)

    fun getModelFocusDescription(context: Context): String =
        WalkingAidSettings.modelFocusDescription(WalkingAid.store(context))

    fun getThumbnailQualityLevel(context: Context): Int = WalkingAid.thumbnailQualityLevel[context]

    fun getPhotoSettleDelayMs(context: Context): Long = WalkingAid.photoSettleDelayMs[context].toLong()
}

/**
 * Narration pace. Fast narration (RuthVision's "continuous modes speed boost" idea: less silence after each
 * sentence) caps the Explore pause at [FAST_PAUSE_MS], retries sooner after an interrupted sentence and says two
 * groups in one sentence. Two groups are also said together at 1.5x speech or faster, where the pause between short
 * sentences takes longer than the words. The speech-rate maximum (2x) is unchanged: raising it needs a listening test.
 */
/** One-time offers of a new model ("download the faster depth model?"): declined ones never come back for that model. */
object WalkingAidModelOffers {
    fun declined(context: Context, modelId: String): Boolean =
        modelId in WalkingAid.declinedModelOffers[context].split(',')

    fun decline(context: Context, modelId: String) {
        val ids = WalkingAid.declinedModelOffers[context].split(',').filter { it.isNotBlank() }.toSet() + modelId
        WalkingAid.declinedModelOffers[context] = ids.joinToString(",")
    }
}

object WalkingAidPacing {
    const val FAST_PAUSE_MS = 300L
    const val TWO_GROUP_SPEECH_RATE = 1.5f

    fun pauseAfterSpeechMs(userPauseMs: Long, fast: Boolean): Long = if (fast) minOf(userPauseMs, FAST_PAUSE_MS) else userPauseMs

    /** Wait after a sentence that was cut off or failed, before looking for the next one. */
    fun retryDelayMs(fast: Boolean): Long = if (fast) 150L else 500L

    fun groupsPerUtterance(fast: Boolean, speechRate: Float): Int = if (fast || speechRate >= TWO_GROUP_SPEECH_RATE) 2 else 1

    /** Typical TTS pace at 1.0x (about 150 words a minute, plus the sentence's own pause). */
    private const val MS_PER_WORD_AT_1X = 400L
    private const val SENTENCE_PAUSE_MS = 250L

    /**
     * How many of [sentences] were already heard when the utterance was cut off after [elapsedMs]: each sentence counts
     * once its estimated end (words at [speechRate], plus a sentence pause) has passed. Without this, a cut-off pair
     * ("3 cars ahead. Car on your left.") counted as unheard and came back moments later with fresh counts
     * ("2 cars ahead. Car on your right."), which the listener hears as a repeat.
     */
    fun sentencesHeard(sentences: List<String>, elapsedMs: Long, speechRate: Float): Int {
        val rate = speechRate.coerceIn(0.5f, 4f)
        var endMs = 0L
        sentences.forEachIndexed { index, sentence ->
            val words = sentence.trim().split(Regex("\\s+")).count { it.isNotBlank() }.coerceAtLeast(1)
            endMs += (words * MS_PER_WORD_AT_1X / rate).toLong() + SENTENCE_PAUSE_MS
            if (elapsedMs < endMs) return index
        }
        return sentences.size
    }
}
