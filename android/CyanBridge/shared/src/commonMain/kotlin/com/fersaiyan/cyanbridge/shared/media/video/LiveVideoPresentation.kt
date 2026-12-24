package com.fersaiyan.cyanbridge.shared.media.video

import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.InlineLiveVideo
import com.fersaiyan.cyanbridge.shared.glasses.LivePreviewUiState
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

/** The dashboard's live preview section for a video the app plays itself (iOS). */
internal object LiveVideoPresentation {
    fun label(state: LiveVideoState): StringResource? = when (state) {
        LiveVideoState.Idle -> null
        is LiveVideoState.Starting -> when (state.step) {
            LiveVideoStep.STARTING_GLASSES -> Res.string.i18n_ios_live_video_step_glasses
            LiveVideoStep.JOINING_WIFI -> Res.string.i18n_ios_live_video_step_wifi
            LiveVideoStep.OPENING_STREAM -> Res.string.i18n_ios_live_video_step_stream
        }
        is LiveVideoState.Playing -> Res.string.i18n_ios_live_video_playing
        LiveVideoState.Reconnecting -> Res.string.i18n_ios_live_video_reconnecting
        LiveVideoState.Stopping -> Res.string.i18n_ios_live_video_stopping
        LiveVideoState.Paused -> Res.string.i18n_ios_live_video_paused
        is LiveVideoState.Failed -> Res.string.i18n_ios_live_video_failed
    }

    suspend fun errorText(failed: LiveVideoState.Failed): String = failed.message ?: getString(
        when (failed.problem) {
            LiveVideoProblem.BUSY -> Res.string.i18n_ios_live_video_error_busy
            LiveVideoProblem.START_TIMEOUT -> Res.string.i18n_ios_live_video_error_start
            LiveVideoProblem.INTERRUPTED -> Res.string.i18n_ios_live_video_error_interrupted
            LiveVideoProblem.NO_VIDEO, LiveVideoProblem.GLASSES, LiveVideoProblem.BATTERY_LOW, LiveVideoProblem.CAMERA_STUCK -> Res.string.i18n_ios_live_video_error_no_video
        },
    )

    /** [offline]: the phone is on the glasses' Wi-Fi and has no mobile data. */
    suspend fun uiState(
        state: LiveVideoState,
        users: Set<LiveVideoUser>,
        offline: Boolean,
        inlineVideo: InlineLiveVideo?,
    ): LivePreviewUiState {
        val previewing = LiveVideoUser.PREVIEW in users
        val forLive = !previewing && LiveVideoUser.GEMINI_LIVE in users
        return LivePreviewUiState(
            isAvailable = true,
            // The section hides the status line for exactly this text.
            stateLabel = label(state)?.let { getString(it) } ?: LivePreviewUiState().stateLabel,
            detail = when {
                state is LiveVideoState.Failed -> errorText(state)
                state.holdsGlasses && offline -> getString(Res.string.i18n_ios_live_video_no_mobile_data)
                state.holdsGlasses && forLive -> getString(Res.string.i18n_ios_live_video_used_by_live)
                else -> ""
            },
            detailMaxLines = 6,
            isScanning = previewing && (state is LiveVideoState.Starting || state == LiveVideoState.Reconnecting),
            isPlaying = state is LiveVideoState.Playing,
            canStart = !state.holdsGlasses && state != LiveVideoState.Paused,
            canStop = previewing && state != LiveVideoState.Stopping,
            title = getString(Res.string.i18n_ios_live_video_title),
            description = getString(Res.string.i18n_ios_live_video_description),
            inlineVideo = inlineVideo,
        )
    }

    /** Width over height of the upright picture; 4:3 until the camera said its size. */
    fun aspectRatio(playing: LiveVideoState.Playing): Float {
        if (playing.width <= 0 || playing.height <= 0) return 4f / 3f
        val ratio = playing.width.toFloat() / playing.height
        return if (playing.profile.rotationDegrees % 180 == 0) ratio else 1 / ratio
    }
}
