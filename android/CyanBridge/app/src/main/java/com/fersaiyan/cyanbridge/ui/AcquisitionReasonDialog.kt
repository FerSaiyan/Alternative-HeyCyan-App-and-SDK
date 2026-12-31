package com.fersaiyan.cyanbridge.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import com.fersaiyan.cyanbridge.analytics.AnalyticsClient
import com.fersaiyan.cyanbridge.analytics.AnalyticsPreferences
import com.fersaiyan.cyanbridge.shared.ui.onboarding.AcquisitionReasonScreen
import com.fersaiyan.cyanbridge.ui.appearance.AppearancePreferences
import com.fersaiyan.cyanbridge.ui.appearance.rememberAppearanceSettings
import com.fersaiyan.cyanbridge.ui.theme.CyanBridgeTheme

object AcquisitionReasonDialog {
    fun show(activity: Activity, onClosed: () -> Unit = {}) {
        if (activity.isFinishing || activity.isDestroyed || AnalyticsPreferences.isAcquisitionComplete(activity)) return

        val dialog = ComponentDialog(activity)
        val appearancePreferences = AppearancePreferences(activity)
        dialog.setContentView(
            ComposeView(activity).apply {
                setContent {
                    val appearance by rememberAppearanceSettings(appearancePreferences)
                    CyanBridgeTheme(appearance) {
                        AcquisitionReasonScreen(
                            onSubmit = { primary, secondary, other, shareAnalytics ->
                                AnalyticsPreferences.setSharingEnabled(activity, shareAnalytics)
                                AnalyticsClient.queueAcquisitionResponse(activity, primary, secondary, other)
                                if (shareAnalytics) AnalyticsClient.recordDailyHeartbeat(activity)
                                dialog.dismiss()
                            },
                            onSkip = { shareAnalytics ->
                                AnalyticsPreferences.setSharingEnabled(activity, shareAnalytics)
                                AnalyticsClient.skipAcquisition(activity)
                                if (shareAnalytics) AnalyticsClient.recordDailyHeartbeat(activity)
                                dialog.dismiss()
                            },
                        )
                    }
                }
            },
        )
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener { onClosed() }
        dialog.show()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
}
