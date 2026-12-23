package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_heycyan_moyoung_phone_full
import org.jetbrains.compose.resources.getString

/** What a media sync tells the user, whichever glasses it is for. */
object MediaSyncTexts {
    suspend fun phoneFull(): String = getString(Res.string.ios_heycyan_moyoung_phone_full)
}
