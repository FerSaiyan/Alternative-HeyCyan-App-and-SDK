package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import android.os.Build
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.ui.hasWifiP2pPermission
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettings
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs.WalkingAid
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.prefs.store

object WalkingAidPreferences {
    const val MODEL_TYPE_YOLO11 = WalkingAidSettings.MODEL_TYPE_YOLO11
    const val MODEL_TYPE_YOLO_WORLD = WalkingAidSettings.MODEL_TYPE_YOLO_WORLD

    fun isEnabled(context: Context): Boolean = WalkingAid.enabled[context]

    /** The source for a session: [wantedVideoMode], or photos while video lacks its Wi-Fi permission. */
    fun getVideoMode(context: Context): WalkingAidVideoMode =
        wantedVideoMode(context).takeUnless { it.overGlassesWifi && !hasWifiP2pPermission(context) } ?: WalkingAidVideoMode.PERIODIC_PHOTOS

    /** The source the user chose, else the selected glasses' live video where they have one. */
    fun wantedVideoMode(context: Context): WalkingAidVideoMode =
        WalkingAidSettings.videoMode(WalkingAid.store(context), DeviceProfileStore.selectedClass(context), Build.VERSION.SDK_INT)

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

    fun isSignReaderEnabled(context: Context): Boolean = WalkingAid.signReaderEnabled[context]

    /** Whether the ride notification popup was shown before (a start does not ask again; switching on does). */
    fun wasRideAccessAsked(context: Context): Boolean = WalkingAid.rideAccessAsked[context]

    fun setRideAccessAsked(context: Context) {
        WalkingAid.rideAccessAsked[context] = true
    }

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

/** One-time offers of a new model ("download the faster depth model?"): declined ones never come back for that model. */
object WalkingAidModelOffers {
    fun declined(context: Context, modelId: String): Boolean =
        modelId in WalkingAid.declinedModelOffers[context].split(',')

    fun decline(context: Context, modelId: String) {
        val ids = WalkingAid.declinedModelOffers[context].split(',').filter { it.isNotBlank() }.toSet() + modelId
        WalkingAid.declinedModelOffers[context] = ids.joinToString(",")
    }
}
