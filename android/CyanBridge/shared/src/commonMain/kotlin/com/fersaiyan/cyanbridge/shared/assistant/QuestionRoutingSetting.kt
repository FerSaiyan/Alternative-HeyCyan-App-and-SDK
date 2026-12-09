package com.fersaiyan.cyanbridge.shared.assistant

import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.settings.QuestionRoutingMode

/**
 * Settings ▸ Question routing (SMART or Classic), stored in AssistantPrefs.QuestionRouting.mode: Android's
 * QuestionRoutingPrefs reads the same key; iOS reads it here. SMART (the default) lets a model that hears the recording
 * decide the route of spoken and photo questions; Classic keeps the transcript path.
 */
object QuestionRoutingSetting {
    fun mode(): QuestionRoutingMode = QuestionRoutingMode.fromRaw(AssistantPrefs.QuestionRouting.mode.get())

    fun setMode(mode: QuestionRoutingMode) = AssistantPrefs.QuestionRouting.mode.set(mode.name)

    fun isClassic(): Boolean = mode() == QuestionRoutingMode.CLASSIC
}
