package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.GlassesCondition
import com.fersaiyan.cyanbridge.shared.glasses.GlassesWifiStartHint
import org.jetbrains.compose.resources.getString

/**
 * Before a HeyCyan media sync (Android media/sync/GlassesLowBatteryWarning): if the glasses last reported a battery too
 * low to start Wi-Fi (at or below 15 % and not charging), say so instead of letting the sync run into "the glasses'
 * Wi-Fi did not start". The user can still sync anyway (the reading may be a few minutes old).
 */
internal object IosLowBatteryWarning {
    /** Battery readings older than this are not trusted (the same age the sync's failure hint uses). */
    private const val MAX_AGE_MS = 10 * 60_000L

    /** True to go on with the sync. */
    suspend fun confirmOrCancel(percent: Int?, charging: Boolean?, readAtMs: Long, nowMs: Long = platformCurrentTimeMillis()): Boolean {
        val condition = GlassesCondition(batteryPercent = percent, charging = charging, batteryAtMs = readAtMs)
            .freshAt(nowMs, MAX_AGE_MS)
        val level = GlassesWifiStartHint.batteryTooLowToStart(condition) ?: return true
        DiagnosticEvents.warn(
            DiagnosticSubsystem.SYNC,
            "low glasses battery before sync",
            mapOf("battery_pct" to condition.batteryPercent.toString(), "charging" to condition.charging.toString()),
        )
        return AppDialogs.confirm(
            title = getString(Res.string.i18n_glasses_low_battery_title),
            message = getString(Res.string.i18n_glasses_low_battery_message, level, GlassesWifiStartHint.WIFI_START_MIN_PERCENT),
            confirmLabel = getString(Res.string.i18n_glasses_low_battery_sync_anyway),
            cancelLabel = getString(Res.string.action_cancel),
        )
    }
}
