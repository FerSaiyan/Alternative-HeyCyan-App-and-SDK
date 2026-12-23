package com.fersaiyan.cyanbridge.shared.glasses.guide

import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

/** The buttons and touch area of TuneBuds, named by what they do: where they sit differs between frames. */
enum class TuneBudsPart(internal val label: StringResource) {
    CAMERA(Res.string.controls_part_camera),
    AI(Res.string.controls_part_ai),
    VOLUME(Res.string.controls_part_volume),
    CALL(Res.string.controls_part_call),
    POWER(Res.string.controls_part_power),
    TOUCH(Res.string.controls_part_touch),
}

enum class TuneBudsGesture(internal val label: StringResource, internal val seconds: Int? = null) {
    PRESS(Res.string.controls_gesture_press1),
    PRESS_TWICE(Res.string.controls_gesture_press2),
    PRESS_3_TIMES(Res.string.controls_gesture_press3),
    HOLD_2S(Res.string.controls_gesture_hold, 2),
    HOLD_3S(Res.string.controls_gesture_hold, 3),
    HOLD_2S_RELEASE(Res.string.controls_gesture_hold_release, 2),
    HOLD_3S_RELEASE(Res.string.controls_gesture_hold_release, 3),
    TAP(Res.string.controls_gesture_tap1),
    TAP_TWICE(Res.string.controls_gesture_tap2),
    TAP_3_TIMES(Res.string.controls_gesture_tap3),
    TOUCH_HOLD(Res.string.controls_gesture_touch_hold),
    SWIPE(Res.string.controls_gesture_swipe),
}

/** [wire]: the action names the guide server uses, which [GuideEssentials] reads. */
enum class TuneBudsAction(internal val label: StringResource, val wire: String) {
    PHOTO(Res.string.controls_action_photo, "photo"),
    VIDEO(Res.string.controls_action_video, "video"),
    AUDIO(Res.string.controls_action_audio, "audio"),
    AI(Res.string.controls_action_ai, "ai"),
    STOP_VIDEO(Res.string.controls_action_stop_video, "stop_video"),
    STOP_AUDIO(Res.string.controls_action_stop_audio, "stop_audio"),
    STOP_RECORDING(Res.string.controls_action_stop_recording, "stop_recording"),
    STOP_AI(Res.string.controls_action_stop_ai, "stop"),
    PLAY_PAUSE(Res.string.controls_action_play_pause, "play_pause"),
    NEXT(Res.string.controls_action_next, "next"),
    PREVIOUS(Res.string.controls_action_previous, "previous"),
    VOLUME(Res.string.controls_action_volume, "volume"),
    VOLUME_UP(Res.string.controls_action_volume_up, "volume_up"),
    VOLUME_DOWN(Res.string.controls_action_volume_down, "volume_down"),
    ANSWER(Res.string.controls_action_answer, "answer"),
    REJECT(Res.string.controls_action_reject, "reject"),
    HANG_UP(Res.string.controls_action_hang_up, "hang_up"),
    OFF(Res.string.controls_action_off, "off"),
}

enum class TuneBudsMode(internal val label: StringResource) {
    NORMAL(Res.string.controls_mode_normal),
    MUSIC(Res.string.controls_mode_music),
    BUSY(Res.string.controls_mode_busy),
    INCOMING(Res.string.controls_mode_incoming),
    CALL(Res.string.controls_mode_call),
    ANY(Res.string.controls_mode_any),
}

data class TuneBudsControl(val mode: TuneBudsMode, val part: TuneBudsPart, val gesture: TuneBudsGesture, val action: TuneBudsAction)

/**
 * What the buttons of each TuneBuds model do, by the project id the glasses advertise. These are the defaults the
 * glasses ship with; the vendor app can change some of them.
 */
object TuneBudsControls {
    /** The controls of [projectId], or null for a model without a map. */
    fun of(projectId: String?): List<TuneBudsControl>? = MAPS[projectId?.trim()?.uppercase()]

    /** What every known model shares, for the others. */
    val BASICS: List<TuneBudsControl> = controls {
        normal(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS, TuneBudsAction.PHOTO)
    }

    private class Builder {
        val list = mutableListOf<TuneBudsControl>()
        fun add(mode: TuneBudsMode, part: TuneBudsPart, gesture: TuneBudsGesture, action: TuneBudsAction) {
            list += TuneBudsControl(mode, part, gesture, action)
        }
        fun normal(part: TuneBudsPart, gesture: TuneBudsGesture, action: TuneBudsAction) = add(TuneBudsMode.NORMAL, part, gesture, action)
        fun music(gesture: TuneBudsGesture, action: TuneBudsAction) = add(TuneBudsMode.MUSIC, TuneBudsPart.TOUCH, gesture, action)
        fun busy(part: TuneBudsPart, gesture: TuneBudsGesture, action: TuneBudsAction) = add(TuneBudsMode.BUSY, part, gesture, action)
        fun incoming(part: TuneBudsPart, gesture: TuneBudsGesture, action: TuneBudsAction) = add(TuneBudsMode.INCOMING, part, gesture, action)
        fun call(part: TuneBudsPart, gesture: TuneBudsGesture) = add(TuneBudsMode.CALL, part, gesture, TuneBudsAction.HANG_UP)
        fun any(part: TuneBudsPart, gesture: TuneBudsGesture, action: TuneBudsAction) = add(TuneBudsMode.ANY, part, gesture, action)

        /** Tap: play or pause; twice: next; 3 times: previous. */
        fun tapMusic() {
            music(TuneBudsGesture.TAP, TuneBudsAction.PLAY_PAUSE)
            music(TuneBudsGesture.TAP_TWICE, TuneBudsAction.NEXT)
            music(TuneBudsGesture.TAP_3_TIMES, TuneBudsAction.PREVIOUS)
        }

        /** Tap twice: play or pause; 3 times: next. */
        fun doubleTapMusic(holdIsPrevious: Boolean) {
            music(TuneBudsGesture.TAP_TWICE, TuneBudsAction.PLAY_PAUSE)
            music(TuneBudsGesture.TAP_3_TIMES, TuneBudsAction.NEXT)
            if (holdIsPrevious) music(TuneBudsGesture.TOUCH_HOLD, TuneBudsAction.PREVIOUS)
        }

        /** The camera button takes photos, videos and audio, and stops both recordings. */
        fun cameraRecordsAll(videoHold: TuneBudsGesture) {
            normal(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS, TuneBudsAction.PHOTO)
            normal(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS_TWICE, TuneBudsAction.AUDIO)
            normal(TuneBudsPart.CAMERA, videoHold, TuneBudsAction.VIDEO)
            busy(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS, TuneBudsAction.STOP_RECORDING)
        }

        fun cameraAnswers(reject: TuneBudsGesture) {
            incoming(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS, TuneBudsAction.ANSWER)
            incoming(TuneBudsPart.CAMERA, reject, TuneBudsAction.REJECT)
        }

        fun touchTalksToAi(tapStops: TuneBudsGesture?) {
            normal(TuneBudsPart.TOUCH, TuneBudsGesture.TOUCH_HOLD, TuneBudsAction.AI)
            tapStops?.let { busy(TuneBudsPart.TOUCH, it, TuneBudsAction.STOP_AI) }
        }

        fun aiButton() {
            normal(TuneBudsPart.AI, TuneBudsGesture.PRESS, TuneBudsAction.AI)
            busy(TuneBudsPart.AI, TuneBudsGesture.PRESS, TuneBudsAction.STOP_AI)
        }

        fun swipeVolume() = any(TuneBudsPart.TOUCH, TuneBudsGesture.SWIPE, TuneBudsAction.VOLUME)
    }

    private fun controls(build: Builder.() -> Unit): List<TuneBudsControl> =
        Builder().apply(build).list.sortedBy { it.mode.ordinal }

    private val MAPS: Map<String, List<TuneBudsControl>> = buildMap {
        fun map(vararg projects: String, build: Builder.() -> Unit) {
            val list = controls(build)
            projects.forEach { put(it, list) }
        }
        map("5606") {
            cameraRecordsAll(TuneBudsGesture.HOLD_2S_RELEASE)
            touchTalksToAi(tapStops = TuneBudsGesture.TAP)
            tapMusic()
            incoming(TuneBudsPart.CALL, TuneBudsGesture.PRESS, TuneBudsAction.ANSWER)
            incoming(TuneBudsPart.CALL, TuneBudsGesture.PRESS_TWICE, TuneBudsAction.REJECT)
            call(TuneBudsPart.CALL, TuneBudsGesture.PRESS)
            swipeVolume()
            any(TuneBudsPart.CAMERA, TuneBudsGesture.HOLD_3S, TuneBudsAction.OFF)
        }
        map("5621") {
            cameraRecordsAll(TuneBudsGesture.HOLD_2S_RELEASE)
            aiButton()
            tapMusic()
            cameraAnswers(reject = TuneBudsGesture.PRESS_TWICE)
            call(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS)
            any(TuneBudsPart.CAMERA, TuneBudsGesture.HOLD_3S, TuneBudsAction.OFF)
        }
        map("5625") {
            cameraRecordsAll(TuneBudsGesture.HOLD_3S_RELEASE)
            touchTalksToAi(tapStops = TuneBudsGesture.TAP)
            doubleTapMusic(holdIsPrevious = false)
            cameraAnswers(reject = TuneBudsGesture.PRESS_TWICE)
            call(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS)
            swipeVolume()
        }
        map("562E", "563A", "563B", "564B", "5659", "566A", "5671", "5689") {
            cameraRecordsAll(TuneBudsGesture.HOLD_3S_RELEASE)
            touchTalksToAi(tapStops = TuneBudsGesture.TOUCH_HOLD)
            doubleTapMusic(holdIsPrevious = false)
            incoming(TuneBudsPart.TOUCH, TuneBudsGesture.TAP_TWICE, TuneBudsAction.ANSWER)
            incoming(TuneBudsPart.TOUCH, TuneBudsGesture.TOUCH_HOLD, TuneBudsAction.REJECT)
            call(TuneBudsPart.TOUCH, TuneBudsGesture.TAP_TWICE)
            swipeVolume()
        }
        map("563E") {
            cameraRecordsAll(TuneBudsGesture.HOLD_2S_RELEASE)
            touchTalksToAi(tapStops = TuneBudsGesture.TAP)
            tapMusic()
            cameraAnswers(reject = TuneBudsGesture.PRESS_TWICE)
            call(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS)
            any(TuneBudsPart.VOLUME, TuneBudsGesture.PRESS_TWICE, TuneBudsAction.VOLUME_UP)
            any(TuneBudsPart.VOLUME, TuneBudsGesture.PRESS_3_TIMES, TuneBudsAction.VOLUME_DOWN)
            any(TuneBudsPart.CAMERA, TuneBudsGesture.HOLD_3S, TuneBudsAction.OFF)
        }
        map("5651", "5652", "5657") {
            normal(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS, TuneBudsAction.PHOTO)
            normal(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS_TWICE, TuneBudsAction.VIDEO)
            aiButton()
            normal(TuneBudsPart.AI, TuneBudsGesture.PRESS_TWICE, TuneBudsAction.AUDIO)
            busy(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS, TuneBudsAction.STOP_VIDEO)
            busy(TuneBudsPart.AI, TuneBudsGesture.PRESS, TuneBudsAction.STOP_AUDIO)
            doubleTapMusic(holdIsPrevious = true)
            incoming(TuneBudsPart.AI, TuneBudsGesture.PRESS, TuneBudsAction.ANSWER)
            incoming(TuneBudsPart.AI, TuneBudsGesture.HOLD_2S, TuneBudsAction.REJECT)
            call(TuneBudsPart.AI, TuneBudsGesture.PRESS_TWICE)
            swipeVolume()
            any(TuneBudsPart.CAMERA, TuneBudsGesture.HOLD_2S, TuneBudsAction.OFF)
        }
        map("5656", "5658", "565C", "5661", "5665") {
            cameraRecordsAll(TuneBudsGesture.HOLD_2S_RELEASE)
            aiButton()
            tapMusic()
            cameraAnswers(reject = TuneBudsGesture.PRESS_TWICE)
            call(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS)
            any(TuneBudsPart.AI, TuneBudsGesture.PRESS_TWICE, TuneBudsAction.VOLUME_UP)
            any(TuneBudsPart.AI, TuneBudsGesture.PRESS_3_TIMES, TuneBudsAction.VOLUME_DOWN)
            any(TuneBudsPart.CAMERA, TuneBudsGesture.HOLD_3S, TuneBudsAction.OFF)
        }
        map("565E") {
            normal(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS, TuneBudsAction.PHOTO)
            normal(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS_TWICE, TuneBudsAction.VIDEO)
            aiButton()
            normal(TuneBudsPart.AI, TuneBudsGesture.HOLD_2S, TuneBudsAction.AUDIO)
            busy(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS, TuneBudsAction.STOP_RECORDING)
            doubleTapMusic(holdIsPrevious = true)
            cameraAnswers(reject = TuneBudsGesture.HOLD_2S)
            call(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS)
            swipeVolume()
            any(TuneBudsPart.CAMERA, TuneBudsGesture.HOLD_3S, TuneBudsAction.OFF)
        }
        map("565F") {
            cameraRecordsAll(TuneBudsGesture.HOLD_3S_RELEASE)
            touchTalksToAi(tapStops = TuneBudsGesture.TAP)
            doubleTapMusic(holdIsPrevious = false)
            cameraAnswers(reject = TuneBudsGesture.PRESS_TWICE)
            call(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS)
            swipeVolume()
            any(TuneBudsPart.POWER, TuneBudsGesture.HOLD_2S, TuneBudsAction.OFF)
        }
        map("5666", "5667", "568A") {
            normal(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS, TuneBudsAction.PHOTO)
            normal(TuneBudsPart.CAMERA, TuneBudsGesture.HOLD_2S, TuneBudsAction.VIDEO)
            aiButton()
            normal(TuneBudsPart.AI, TuneBudsGesture.PRESS_TWICE, TuneBudsAction.AUDIO)
            busy(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS, TuneBudsAction.STOP_VIDEO)
            busy(TuneBudsPart.AI, TuneBudsGesture.PRESS, TuneBudsAction.STOP_AUDIO)
            doubleTapMusic(holdIsPrevious = true)
            cameraAnswers(reject = TuneBudsGesture.HOLD_2S)
            call(TuneBudsPart.CAMERA, TuneBudsGesture.PRESS_TWICE)
            swipeVolume()
        }
    }
}

/**
 * The controls guide of TuneBuds [projectId] in the app's language ([locale]: its tag, for reading aloud). It is part of
 * the app, so it needs no server.
 */
suspend fun tuneBudsControlsGuide(projectId: String?, locale: String): GlassesControlsGuide {
    val known = TuneBudsControls.of(projectId)
    val gestures = LinkedHashMap<String, GuideGesture>()
    val modes = (known ?: TuneBudsControls.BASICS).groupBy { it.mode }.map { (mode, controls) ->
        val ids = controls.map { control ->
            val id = listOf(control.part, control.gesture, control.action).joinToString("-") { it.name.lowercase() }
            val gesture = control.gesture.seconds?.let { getString(control.gesture.label, it) } ?: getString(control.gesture.label)
            gestures[id] = GuideGesture(
                id = id,
                control = control.part.name.lowercase(),
                gesture = control.gesture.name.lowercase(),
                action = control.action.wire,
                caption = getString(control.action.label),
                gestureLabel = getString(Res.string.controls_part_gesture, getString(control.part.label), gesture),
                spoken = "",
                practiceEvent = null,
                assets = GuideAssets(),
            )
            id
        }
        GuideMode(mode.name.lowercase(), getString(mode.label), ids)
    }
    return GlassesControlsGuide(
        manifestVersion = "app",
        resolved = GuideResolved(
            layout = null,
            model = projectId,
            match = if (known != null) GuideMatch.EXACT else GuideMatch.NONE,
            confidence = GuideConfidence.INFERRED,
        ),
        locale = GuideLocale.of(locale),
        assetVariant = GuideAssetVariant.TEXT_FREE,
        controls = emptyList(),
        modes = modes,
        gestures = gestures,
        warnings = emptyList(),
    )
}
