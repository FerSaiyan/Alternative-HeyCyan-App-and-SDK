package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.bridge.core.GlassesDeviceAdapter
import com.fersaiyan.cyanbridge.bridge.core.LivePreviewTransport
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfile
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDevice
import com.fersaiyan.cyanbridge.shared.live.video.IosGlassesLiveVideo

internal val VIDEO_DURATION_OPTIONS_SECONDS = listOf(15, 30, 60, 180, 540, 720)

/** Dashboard controls the iOS host does not implement. */
internal const val IOS_CONTROL_NOT_IMPLEMENTED = "This control is not implemented in the iOS host yet"

/** Image questions on iOS without a glasses photo source (the message predates the other families). */
internal const val IMAGE_QUESTION_NEEDS_GLASSES =
    "Image question needs HeyCyan glasses connected through the vendor SDK"

/** iOS side of a glasses family: the shared [GlassesDevice] plus what the iOS host reads. */
internal interface IosGlassesDevice : GlassesDevice {
    /** True while the glasses are linked: the BLE link is up, or the vendor SDK reports a connection. */
    val isLinked: Boolean

    /** Shown for an image question when [canTakeAiPhoto] is false. */
    val aiPhotoUnavailableMessage: String get() = IMAGE_QUESTION_NEEDS_GLASSES

    /** The display that shows assistant answers, for profiles with [GlassesFamilyProfile.showsAssistantAnswers]. */
    val answerDisplay: GlassesDeviceAdapter? get() = null

    /** The glasses' firmware as they reported it on this connection, for support reports and the usage census. */
    val reportedFirmware: String? get() = null

    /** The camera chip's firmware, for families that report it apart from [reportedFirmware] (MoYoung). */
    val reportedCameraFirmware: String? get() = null

    /** The dashboard's live preview, for every family that provides [liveVideo]. */
    override val livePreview: LivePreviewTransport? get() = liveVideo?.let(IosGlassesLiveVideo::previewTransport)

    /** Gemini Live ended: release what [captureLiveStill] kept open for it (Meta: the camera video). */
    fun endLiveStills() = Unit
}

/**
 * [base] under another family's profile. Like Android, iOS drives unclassified and audio-only
 * glasses through the HeyCyan path.
 */
internal class IosProfiledGlasses(
    override val profile: GlassesFamilyProfile,
    base: IosGlassesDevice,
) : IosGlassesDevice by base

/**
 * Fills the `%1$s` / `%1$d` placeholders of a string resource loaded earlier with `getString(resource)`, for
 * callbacks that cannot suspend (a progress callback, a synchronous render) and so cannot call `getString(resource, args)`.
 */
internal fun String.fillResourceArgs(vararg args: Any?): String =
    Regex("""%(\d+)\$[ds]""").replace(this) { match ->
        val index = match.groupValues[1].toInt() - 1
        if (index in args.indices) args[index].toString() else match.value
    }
