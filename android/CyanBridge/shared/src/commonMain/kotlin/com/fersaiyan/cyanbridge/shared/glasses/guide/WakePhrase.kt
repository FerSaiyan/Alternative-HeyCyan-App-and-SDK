package com.fersaiyan.cyanbridge.shared.glasses.guide

import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.getString

/** The words that wake EyeVue glasses by model code; their firmware listens for these, not for "Hey Cyan". */
private val WAKE_PHRASES = mapOf("S3CY02" to "Hey Alice", "S3Q1" to "Hey Alice", "S3S100" to "Hey Alice")

fun wakePhraseFor(model: String?): String? = WAKE_PHRASES[model?.trim()?.uppercase()]

/** This guide with the glasses' wake phrase among the everyday controls, for models where it is known. */
suspend fun GlassesControlsGuide.withWakePhrase(): GlassesControlsGuide {
    val phrase = wakePhraseFor(resolved.model) ?: return this
    val first = modes.firstOrNull() ?: return this
    if (WAKE_ID in gestures) return this
    val gesture = GuideGesture(
        id = WAKE_ID,
        control = "voice",
        gesture = "say",
        action = TuneBudsAction.AI.wire,
        caption = getString(Res.string.controls_action_ai),
        gestureLabel = getString(Res.string.controls_wake_say, phrase),
        spoken = "",
        practiceEvent = null,
        assets = GuideAssets(),
    )
    return copy(
        gestures = gestures + (WAKE_ID to gesture),
        modes = listOf(first.copy(gestureIds = first.gestureIds + WAKE_ID)) + modes.drop(1),
    )
}

private const val WAKE_ID = "voice-wake-ai"
