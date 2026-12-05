package com.fersaiyan.cyanbridge.shared.localmodels

import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs.Main
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType

/**
 * Local Models answers questions, but no model is downloaded on a phone that can run one (since 2.6.0 also users moved
 * off free Gemini Live by LocalFirstMigration). The glasses screen shows a dialog once per occurrence (download the
 * recommended model, start Gemini Live, or later; [Main.noLocalModelDialogShown] resets when a model is installed), and
 * questions get [LocalModelReadinessCues] "none is downloaded yet" cue.
 */
object NoLocalModelNotice {
    /** [LocalModelReadiness.NotSelected] already means: no model installed, nothing downloading, and the phone can run one. */
    fun applies(provider: AgentProviderType, readiness: LocalModelReadiness): Boolean =
        provider == AgentProviderType.LOCAL_AGENT && readiness == LocalModelReadiness.NotSelected

    /** Same rules as the Live tip (LiveVoiceTip), which waits while no model is downloaded. */
    fun shouldShowDialog(
        store: PlatformPreferences,
        applies: Boolean,
        assistantMode: GlassesAssistantMode,
        batteryGuidePending: Boolean,
    ): Boolean =
        applies &&
            store[Main.onboardingCompleted] &&
            !store[Main.noLocalModelDialogShown] &&
            assistantMode == GlassesAssistantMode.CUSTOM_AI_PROVIDER &&
            !batteryGuidePending

    fun markDialogShown(store: PlatformPreferences) {
        store[Main.noLocalModelDialogShown] = true
    }
}
