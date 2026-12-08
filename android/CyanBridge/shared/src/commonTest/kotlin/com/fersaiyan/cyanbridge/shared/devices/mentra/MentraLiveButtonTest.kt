package com.fersaiyan.cyanbridge.shared.devices.mentra

import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraLiveButton.Action
import kotlin.test.Test
import kotlin.test.assertEquals

class MentraLiveButtonTest {
    @Test
    fun pressAsksAboutThePhotoAndLongPressAsksByVoice() {
        assertEquals(Action.IMAGE_QUESTION, MentraLiveButton.actionFor("short"))
        assertEquals(Action.IMAGE_QUESTION, MentraLiveButton.actionFor("press"))
        assertEquals(Action.VOICE_QUESTION, MentraLiveButton.actionFor("long"))
        assertEquals(Action.VOICE_QUESTION, MentraLiveButton.actionFor("LONG_PRESS"))
        assertEquals(Action.VOICE_QUESTION, MentraLiveButton.actionFor("hold"))
    }

    @Test
    fun doublePressDoesNothing() {
        assertEquals(Action.NONE, MentraLiveButton.actionFor("double"))
        assertEquals(Action.NONE, MentraLiveButton.actionFor("double_press"))
    }
}
