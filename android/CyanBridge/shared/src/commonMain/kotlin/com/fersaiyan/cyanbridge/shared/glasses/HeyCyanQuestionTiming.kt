package com.fersaiyan.cyanbridge.shared.glasses

/** When HeyCyan glasses let the phone's sounds through during a question; measured on an AM01G1 (2026-12-23). */
object HeyCyanQuestionTiming {
    /** Their button or wake word opens their microphone with a sound of about 0.9 s: beep and "Ask." wait for its end. */
    const val OWN_SOUND_MS = 1_000L

    /**
     * The end of "Ask." still plays on the glasses for about 0.3 s after the phone is done with it, and their open
     * microphone hears it. Kept, it counts as the question and closes the window before the user speaks.
     */
    const val CUE_TAIL_MS = 500L

    /**
     * They cut off the phone's sound while they switch to the camera and take the photo: "I'll check what you see." waits
     * this long after the photo was asked for, and plays while the photo is on its way.
     */
    const val LOOK_CUE_DELAY_MS = 1_500L
}
