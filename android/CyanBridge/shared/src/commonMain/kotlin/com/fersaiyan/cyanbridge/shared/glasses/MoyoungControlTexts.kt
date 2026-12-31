package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_eyevue_command_failed
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_eyevue_not_connected
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_eyevue_photo_no_answer
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_pairing_moyoung_unsupported_message
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_pairing_moyoung_unsupported_title
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_other_photo_on_glasses
import org.jetbrains.compose.resources.getString

/** What the MoYoung camera and device buttons tell the user. */
object MoyoungControlTexts {
    suspend fun notConnected(): String = getString(Res.string.i18n_ios_eyevue_not_connected)

    suspend fun commandFailed(): String = getString(Res.string.i18n_ios_eyevue_command_failed)

    /** Title and message for glasses that only speak MoYoung's JSON protocol. */
    suspend fun unsupportedProtocol(): Pair<String, String> =
        getString(Res.string.i18n_pairing_moyoung_unsupported_title) to getString(Res.string.i18n_pairing_moyoung_unsupported_message)

    suspend fun photo(taken: Boolean): String =
        getString(if (taken) Res.string.ios_other_photo_on_glasses else Res.string.i18n_ios_eyevue_photo_no_answer)
}

/** The MoYoung SDKs do not answer "take a photo"; a photo that was taken raises the count of files. */
object MoyoungPhotoCheck {
    private const val CHECKS = 5
    const val CHECK_EVERY_MS = 2_000L

    /** [count]: the files the glasses report now, null without an answer. [pause] waits [CHECK_EVERY_MS]. */
    suspend fun wasTaken(before: Int?, count: suspend () -> Int?, pause: suspend () -> Unit): Boolean {
        repeat(CHECKS) {
            pause()
            val now = count()
            if (now != null && now > (before ?: 0)) return true
        }
        return false
    }
}
