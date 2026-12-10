package com.fersaiyan.cyanbridge.shared.devices.mentra

import com.fersaiyan.cyanbridge.bridge.core.GestureType

/**
 * Mentra Live's camera button and the assistant (Android: MentraLiveManager.onButtonPress and MentraLiveGlasses.onButton):
 * a press asks about what the glasses see, a long press asks a spoken question, any other press does nothing.
 */
object MentraLiveButton {
    enum class Action { IMAGE_QUESTION, VOICE_QUESTION, NONE }

    /** The action of a `ButtonPressEvent.pressType` ("short", "long", "double", …). */
    fun actionFor(pressType: String): Action = when (MentraDisplayInput.button(BUTTON, pressType).gesture) {
        GestureType.SINGLE_TAP -> Action.IMAGE_QUESTION
        GestureType.LONG_PRESS -> Action.VOICE_QUESTION
        else -> Action.NONE
    }

    private const val BUTTON = "camera"
}
