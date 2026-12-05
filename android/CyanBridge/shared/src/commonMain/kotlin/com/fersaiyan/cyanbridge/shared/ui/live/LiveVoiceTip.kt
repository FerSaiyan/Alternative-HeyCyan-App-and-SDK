package com.fersaiyan.cyanbridge.shared.ui.live

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.live_tip_body
import com.fersaiyan.cyanbridge.shared.generated.resources.live_tip_ok
import com.fersaiyan.cyanbridge.shared.generated.resources.live_tip_title
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs.Main
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import org.jetbrains.compose.resources.stringResource

/**
 * The 2.6.0 tip: questions answer on the phone, and Gemini Live starts when asked for (say "Start live", or the
 * dashboard button). Shown once, after onboarding for new installs and on the first glasses screen after the update
 * for existing users, only with the custom AI provider, and never on top of the battery guide.
 */
object LiveVoiceTip {
    /** [noLocalModel]: NoLocalModelNotice applies; its dialog comes first and this tip waits until a model is installed. */
    fun shouldShow(
        store: PlatformPreferences,
        assistantMode: GlassesAssistantMode,
        batteryGuidePending: Boolean,
        noLocalModel: Boolean = false,
    ): Boolean =
        !noLocalModel &&
            store[Main.onboardingCompleted] &&
            !store[Main.liveVoiceTipShown] &&
            assistantMode == GlassesAssistantMode.CUSTOM_AI_PROVIDER &&
            !batteryGuidePending

    fun markShown(store: PlatformPreferences) {
        store[Main.liveVoiceTipShown] = true
    }
}

@Composable
fun LiveVoiceTipDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("live_voice_tip"),
        title = { Text(stringResource(Res.string.live_tip_title)) },
        text = { Text(stringResource(Res.string.live_tip_body)) },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("live_voice_tip_ok")) {
                Text(stringResource(Res.string.live_tip_ok))
            }
        },
    )
}
