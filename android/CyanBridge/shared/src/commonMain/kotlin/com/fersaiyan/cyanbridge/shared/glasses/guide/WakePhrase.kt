package com.fersaiyan.cyanbridge.shared.glasses.guide

import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import org.jetbrains.compose.resources.getString

/** The words that wake EyeVue glasses by model code; their firmware listens for these, not for "Hey Cyan". */
private val WAKE_PHRASES = mapOf("S3CY02" to "Hey Alice", "S3Q1" to "Hey Alice", "S3S100" to "Hey Alice")

fun wakePhraseFor(model: String?): String? = WAKE_PHRASES[model?.trim()?.uppercase()]

/** The selected glasses' wake phrase for texts that name it; the apps set [selected], null where it is not known. */
object GlassesWakePhrase {
    const val HEY_CYAN = "Hey Cyan"
    var selected: () -> String? = { HEY_CYAN }

    /** The phrase of [glasses]; [eyevueModel] is EyeVue's model code when it was read. */
    fun of(glasses: DeviceClass, eyevueModel: String? = null): String? = when (glasses) {
        DeviceClass.HEY_CYAN, DeviceClass.UNKNOWN -> HEY_CYAN
        // Not read yet: every model known so far listens for the same words.
        DeviceClass.EYEVUE -> if (eyevueModel.isNullOrBlank()) "Hey Alice" else wakePhraseFor(eyevueModel)
        else -> null
    }

    /** [text], written for "Hey Cyan", with these glasses' phrase. */
    fun inText(text: String): String = selected()?.let { text.replace(HEY_CYAN, it) } ?: text
}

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
