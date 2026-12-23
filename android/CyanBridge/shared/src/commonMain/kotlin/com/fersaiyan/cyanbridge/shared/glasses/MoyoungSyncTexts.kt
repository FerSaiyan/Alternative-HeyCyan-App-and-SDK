package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_glasses_sync_left_out
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_heycyan_moyoung_busy
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_heycyan_moyoung_low_battery
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_heycyan_moyoung_no_server
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_heycyan_moyoung_not_stored
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_heycyan_moyoung_nothing_new
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_heycyan_moyoung_phone_full
import org.jetbrains.compose.resources.getString

/** What the MoYoung sync tells the user, the same on Android and iPhone. */
object MoyoungSyncTexts {
    suspend fun refusal(refusal: MoyoungWifiRefusal): String = getString(
        when (refusal) {
            MoyoungWifiRefusal.LOW_BATTERY -> Res.string.ios_heycyan_moyoung_low_battery
            MoyoungWifiRefusal.BUSY -> Res.string.ios_heycyan_moyoung_busy
            MoyoungWifiRefusal.NOT_STARTED -> Res.string.ios_heycyan_moyoung_no_server
        },
    )

    suspend fun nothingNew(): String = getString(Res.string.ios_heycyan_moyoung_nothing_new)

    /** What did not go well, or null. */
    suspend fun problems(result: MoyoungTransferResult): String? = listOfNotNull(
        if (result.phoneFull) getString(Res.string.ios_heycyan_moyoung_phone_full) else null,
        result.notStored.takeIf { it.isNotEmpty() }?.let { getString(Res.string.ios_heycyan_moyoung_not_stored, it.joinToString()) },
        result.skipped.takeIf { it.isNotEmpty() }?.let { getString(Res.string.i18n_ios_glasses_sync_left_out, it.joinToString()) },
    ).takeIf { it.isNotEmpty() }?.joinToString("\n")
}
