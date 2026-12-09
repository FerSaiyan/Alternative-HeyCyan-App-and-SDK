package com.fersaiyan.cyanbridge.shared.accessibility

import androidx.compose.runtime.mutableStateOf
import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

/**
 * The answer to the first setup question, "How will you use CyanBridge?". Blind and low-vision
 * users get accessible mode; low vision also turns on high contrast. Like [VisionAssistanceChoice]
 * it reveals a disability, so it stays on the device.
 */
enum class UsagePurpose {
    /** Blind, or uses a screen reader (TalkBack / VoiceOver). */
    BLIND,

    /** Sees with difficulty: large text, high contrast, zoom. */
    LOW_VISION,

    /** The standard app. */
    STANDARD,

    /** "Prefer not to say" (asked before 2.6.1; still read): the standard app, nothing more stored about the person. */
    NOT_SAID;

    val needsVisionAssistance: Boolean get() = this == BLIND || this == LOW_VISION

    companion object {
        fun fromRaw(raw: String?): UsagePurpose? = entries.firstOrNull { it.name == raw?.trim()?.uppercase() }
    }
}

/** Reads and writes [UsagePurpose] next to the vision-assistance choice it implies. */
object UsagePurposePreferences {
    fun purpose(preferences: PlatformPreferences): UsagePurpose? =
        UsagePurpose.fromRaw(preferences[AppPrefs.Accessibility.usagePurpose])

    /** Stores [purpose] and turns vision assistance on for BLIND and LOW_VISION, off otherwise. */
    fun choose(preferences: PlatformPreferences, purpose: UsagePurpose) {
        preferences[AppPrefs.Accessibility.usagePurpose] = purpose.name
        VisionAssistancePreferences.setEnabled(preferences, purpose.needsVisionAssistance)
    }

    /**
     * Setup asks everyone once (the choice is still UNSET); after setup the question is only offered
     * again when a screen reader comes on and nothing was answered ([VisionAssistancePreferences.shouldOffer]).
     */
    fun shouldAsk(preferences: PlatformPreferences, setupCompleted: Boolean, screenReaderRunning: Boolean): Boolean =
        if (setupCompleted) {
            VisionAssistancePreferences.shouldOffer(preferences, screenReaderRunning)
        } else {
            VisionAssistancePreferences.choice(preferences) == VisionAssistanceChoice.UNSET
        }

    /** The option the purpose screen starts with: what was answered before, else BLIND under a screen reader. */
    fun initialSelection(preferences: PlatformPreferences, screenReaderRunning: Boolean): UsagePurpose? =
        purpose(preferences) ?: UsagePurpose.BLIND.takeIf { screenReaderRunning }
}

/**
 * Whether the app shows its accessible layout (big single-column screens, spoken status, filtered
 * glasses search), as Compose state: every screen that reads [isOn] follows a change at once, on
 * Android and iOS. Hosts change the mode only through here so the state and the stored choice
 * never disagree.
 */
object AccessibleMode {
    private val store: PlatformPreferences by lazy { VisionAssistancePreferences.store() }
    private val enabled by lazy { mutableStateOf(VisionAssistancePreferences.isEnabled(store)) }
    private val chosenPurpose by lazy { mutableStateOf(UsagePurposePreferences.purpose(store)) }

    val isOn: Boolean get() = enabled.value

    val purpose: UsagePurpose? get() = chosenPurpose.value

    fun setEnabled(on: Boolean) {
        VisionAssistancePreferences.setEnabled(store, on)
        enabled.value = on
    }

    /** Stores the setup answer; low vision also turns on the high-contrast theme (the hosts reload it). */
    fun choosePurpose(purpose: UsagePurpose) {
        UsagePurposePreferences.choose(store, purpose)
        applyPurposeAppearance(purpose)
        chosenPurpose.value = purpose
        enabled.value = purpose.needsVisionAssistance
    }

    /** Low vision starts with the high-contrast theme; it stays a normal Appearance setting afterwards. */
    fun applyPurposeAppearance(purpose: UsagePurpose) {
        if (purpose == UsagePurpose.LOW_VISION) AppPrefs.Appearance.store()[AppPrefs.Appearance.highContrast] = true
    }

    /** Re-reads the stored choice (another screen of the Android app may have written it). */
    fun refresh() {
        enabled.value = VisionAssistancePreferences.isEnabled(store)
        chosenPurpose.value = UsagePurposePreferences.purpose(store)
    }
}
