package com.fersaiyan.cyanbridge.ui.main

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry
import com.fersaiyan.cyanbridge.localmodels.download.StarterModelDownload
import com.fersaiyan.cyanbridge.localmodels.readiness.LocalModelReadinessMonitor
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.localmodels.NoLocalModelNotice
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.store
import com.fersaiyan.cyanbridge.shared.ui.live.LiveVoiceTip
import com.fersaiyan.cyanbridge.shared.ui.live.LiveVoiceTipDialog
import com.fersaiyan.cyanbridge.shared.ui.live.NoLocalModelDialog
import com.fersaiyan.cyanbridge.ui.BatteryOptimizationGuideDestination
import java.util.Locale

/**
 * The glasses screen's one-time dialogs, after onboarding, with the custom AI provider, and not while the battery guide
 * is due (they then show when the user comes back from it):
 * - Local Models selected with no model downloaded: [NoLocalModelDialog] (download the recommended model, start Gemini
 *   Live, or later; once per occurrence, NoLocalModelNotice);
 * - otherwise the 2.6.0 tip on starting Gemini Live by voice ([LiveVoiceTip]), which waits until a model is installed.
 */
internal class LiveVoiceTipController(
    private val context: Context,
    private val assistantMode: () -> GlassesAssistantMode,
    private val startGeminiLive: () -> Unit,
) {
    private var visible by mutableStateOf(false)
    private var modelOffer by mutableStateOf<LocalModelCatalogEntry?>(null)

    /** The glasses screen became visible. */
    fun maybeShow() {
        if (visible || modelOffer != null) return
        // Never on top of the "What brought you to CyanBridge?" question; it calls back here when closed.
        if ((context as? android.app.Activity)?.let { com.fersaiyan.cyanbridge.analytics.ProductAnalyticsLifecycle.acquisitionPromptShowing(it) } == true) return
        // A free cloud offer that could only be a notification (FreeCloudOffer) comes first.
        if ((context as? android.app.Activity)?.let { com.fersaiyan.cyanbridge.ai.router.FreeCloudOffer.showPending(it) } == true) return
        // So does a weak-phone screen that waited for the app (localmodels/readiness/WeakPhoneNotice).
        if ((context as? android.app.Activity)?.let { com.fersaiyan.cyanbridge.localmodels.readiness.WeakPhoneNotice.showPending(it) } == true) return
        val store = AppPrefs.Main.store(context)
        val mode = assistantMode()
        val batteryGuidePending = BatteryOptimizationGuideDestination.isPending(context)
        val noModel = mode == GlassesAssistantMode.CUSTOM_AI_PROVIDER &&
            NoLocalModelNotice.applies(LocalAgentPrefs.getProviderType(context), LocalModelReadinessMonitor.current(context))
        if (NoLocalModelNotice.shouldShowDialog(store, noModel, mode, batteryGuidePending)) {
            // The starter onboarding recommends; none on a phone with an unknown RAM reading (Later is implied).
            modelOffer = StarterModelDownload.recommended(context)
                ?: return NoLocalModelNotice.markDialogShown(store)
            return
        }
        visible = LiveVoiceTip.shouldShow(store, mode, batteryGuidePending, noLocalModel = noModel)
    }

    /** Shown from the glasses screen's root, never over another dialog ([otherDialogShown]). */
    @Composable
    fun Dialog(otherDialogShown: Boolean) {
        if (otherDialogShown) return
        val offer = modelOffer
        if (offer != null) {
            val close = {
                modelOffer = null
                NoLocalModelNotice.markDialogShown(AppPrefs.Main.store(context))
            }
            NoLocalModelDialog(
                sizeGb = String.format(Locale.getDefault(), "%.1f", offer.sizeBytes / 1_000_000_000.0),
                onDownload = {
                    close()
                    Log.i(TAG, "No-local-model dialog: downloading ${offer.id}")
                    StarterModelDownload.start(context, offer)
                },
                onStartLive = {
                    close()
                    Log.i(TAG, "No-local-model dialog: starting Gemini Live")
                    startGeminiLive()
                },
                onLater = {
                    close()
                    Log.i(TAG, "No-local-model dialog: later")
                },
            )
            return
        }
        if (!visible) return
        LiveVoiceTipDialog(
            onDismiss = {
                visible = false
                LiveVoiceTip.markShown(AppPrefs.Main.store(context))
            },
            downloadNote = LiveVoiceTip.showsDownloadNote(
                LocalModelReadinessMonitor.current(context),
                freeCloudActive = com.fersaiyan.cyanbridge.ai.router.FreeCloudRoute.active(context),
            ),
        )
    }

    private companion object {
        const val TAG = "LiveVoiceTip"
    }
}
