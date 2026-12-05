package com.fersaiyan.cyanbridge.glasses.offlineauth

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.glasses.HeyCyanClassicBond
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.oudmon.ble.base.bluetooth.DeviceManager
import kotlinx.coroutines.delay

/**
 * Material 3 Expressive popups (via [ExpressiveDialogs], per android/AGENTS.md — no View dialogs) for
 * the HeyCyan offline gate unlock: a front-button prompt with a live countdown for the ~20 s bind
 * window, Cancel, and a success/failure result popup.
 *
 * It never tells the user the official HeyCyan app is required — the whole point is that CyanBridge
 * activates the glasses on its own.
 */
object HeyCyanGatePrompt {

    /** Shows "press the front button now" with a countdown. Returns a handle to dismiss on completion. */
    fun showFrontButtonPrompt(
        activity: Activity,
        windowMs: Long,
        onCancel: () -> Unit,
    ): ExpressiveDialogs.Handle? = ExpressiveDialogs.alert(
        activity = activity,
        title = "Activate your glasses",
        confirm = null,
        dismiss = ExpressiveDialogs.Action("Cancel") { onCancel() },
        cancelable = false,
        body = { FrontButtonCountdown(windowMs) },
    )

    @Composable
    private fun FrontButtonCountdown(windowMs: Long) {
        var remaining by remember { mutableIntStateOf((windowMs / 1000L).toInt().coerceAtLeast(1)) }
        LaunchedEffect(Unit) {
            while (remaining > 0) {
                delay(1_000)
                remaining -= 1
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Press the front button on your glasses once now to finish connecting.",
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                "Waiting for your press — ${remaining}s remaining",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }

    /** Brief success/failure feedback after an unlock attempt. */
    fun showResult(activity: Activity, result: OfflineUnlockResult): ExpressiveDialogs.Handle? {
        if (result == OfflineUnlockResult.BOUND_TO_OTHER) return showBoundToOtherRecovery(activity)
        val (title, message) = textFor(result) ?: return null
        return ExpressiveDialogs.alert(
            activity = activity,
            title = title,
            message = message,
            confirm = ExpressiveDialogs.Action("OK"),
        )
    }

    /** Title and message for [result], or null when there is nothing to tell the user. */
    fun textFor(result: OfflineUnlockResult): Pair<String, String>? {
        return when (result) {
            OfflineUnlockResult.SUCCESS,
            OfflineUnlockResult.ALREADY_UNLOCKED,
            -> "Glasses activated" to "Your glasses are ready to sync."

            OfflineUnlockResult.NOT_REQUIRED -> null // nothing to tell the user

            OfflineUnlockResult.BIND_REJECTED ->
                "Button not pressed" to
                    "No front-button press was detected in time. Reconnect and try again, pressing the " +
                    "front button once when prompted."

            // On screen, showResult opens the guided recovery instead (showBoundToOtherRecovery).
            OfflineUnlockResult.BOUND_TO_OTHER ->
                "Glasses bound to another account" to
                    "These glasses are still linked to another app. Unbind them in the HeyCyan app, or reset " +
                    "the glasses, then reconnect to activate them here."

            OfflineUnlockResult.AUTH_FAILED ->
                "Could not activate" to
                    "The glasses did not accept the activation. Check that your phone's date and time are " +
                    "set automatically, then reconnect and try again."

            OfflineUnlockResult.ACTIVATION_UNAVAILABLE ->
                "Glasses need online activation" to
                    "This glasses firmware blocks photos, video and Wi-Fi media sync until the glasses are " +
                    "activated online through HeyCyan's service. CyanBridge can't do that activation yet, so " +
                    "these features won't work from CyanBridge on this firmware for now. Bluetooth audio " +
                    "still works."

            OfflineUnlockResult.NOT_CONNECTED,
            OfflineUnlockResult.TRANSPORT_ERROR,
            -> "Connection problem" to
                "Lost communication with the glasses during activation. Reconnect and try again."

            OfflineUnlockResult.DISABLED,
            OfflineUnlockResult.IN_PROGRESS,
            -> null
        }
    }

    /**
     * Recovery dialog for a unit still bound to another account. Primary, non-destructive path: unbind in the
     * HeyCyan app (keeps the BLE bond, nothing erased). Fallback: a hardware factory reset — which leaves a stale
     * phone-side bond, so "I reset them" clears it ([HeyCyanClassicBond.forgetBond]) for a clean re-pair, falling
     * back to Bluetooth settings when the platform blocks removeBond.
     */
    private fun showBoundToOtherRecovery(activity: Activity): ExpressiveDialogs.Handle? {
        val address = runCatching { DeviceManager.getInstance().deviceAddress }.getOrNull()
            ?: AppPrefs.DeviceProfile.lastMac.get()
        return ExpressiveDialogs.alert(
            activity = activity,
            title = "Glasses linked to another account",
            message = "These glasses are still linked to another account. If it's yours, open the HeyCyan app and " +
                "unbind them (Your Glasses → Unbind) — nothing is erased. Otherwise factory-reset the " +
                "glasses with their button, then tap “I reset them”.",
            confirm = ExpressiveDialogs.Action("I reset them") { onFactoryResetConfirmed(activity, address) },
            dismiss = ExpressiveDialogs.Action("Got it"),
        )
    }

    /** After a hardware reset: clear the phone's stale bond so the glasses re-pair cleanly, else guide to settings. */
    private fun onFactoryResetConfirmed(activity: Activity, address: String?) {
        when (HeyCyanClassicBond.forgetBond(activity, address)) {
            HeyCyanClassicBond.ForgetResult.REMOVED,
            HeyCyanClassicBond.ForgetResult.NOT_BONDED,
            -> ExpressiveDialogs.alert(
                activity = activity,
                title = "Old pairing cleared",
                message = "Turn the glasses on and reconnect — CyanBridge will set them up.",
                confirm = ExpressiveDialogs.Action("OK"),
            )

            HeyCyanClassicBond.ForgetResult.BLOCKED,
            HeyCyanClassicBond.ForgetResult.NO_PERMISSION,
            HeyCyanClassicBond.ForgetResult.UNAVAILABLE,
            -> ExpressiveDialogs.alert(
                activity = activity,
                title = "Finish in Bluetooth settings",
                message = "Open Bluetooth settings, forget the glasses, then reconnect here.",
                confirm = ExpressiveDialogs.Action("Open settings") {
                    runCatching { activity.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                },
                dismiss = ExpressiveDialogs.Action("Later"),
            )
        }
    }
}
