package com.fersaiyan.cyanbridge.shared.assistant

import com.fersaiyan.cyanbridge.shared.glasses.AiWakeWordRoute
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs

/**
 * "Photo with every question": every "Hey Cyan" is a photo question, the photo taken as soon as the glasses wake
 * (Android's "Image question" wake action, [AiWakeWordRoute.IMAGE_QUESTION]; the same setting on both apps). Voice
 * commands, the phone's own answers (time, weather) and the rest of SMART still apply; the photo is ready when the
 * question ends instead of being taken after it.
 */
object WakePhoto {
    fun enabled(): Boolean = AssistantPrefs.WakeWord.route.get() == AiWakeWordRoute.IMAGE_QUESTION

    fun setEnabled(on: Boolean) {
        AssistantPrefs.WakeWord.route.set(if (on) AiWakeWordRoute.IMAGE_QUESTION else AiWakeWordRoute.VOICE_QUESTION)
    }
}
