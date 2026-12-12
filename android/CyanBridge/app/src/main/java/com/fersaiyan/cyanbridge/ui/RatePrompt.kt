package com.fersaiyan.cyanbridge.ui

import android.app.Activity
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FavoriteBorder
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs.VersionCheck
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.google.android.play.core.review.ReviewManagerFactory

/**
 * The rate popup between "Get it on Google Play" and the store (owner 2026-12-11). Google Play policy: no incentive,
 * no star picker or question of our own before Google's card, so "Rate on Google Play" opens the In-App Review card
 * directly. Every way out (rate, "Remind me later", back or outside) ends on the store listing for the update.
 *
 * Shown only to installs from Google Play, never again once Google's card was launched (it does not say whether the
 * person rated), and after "Remind me later" (or a dismiss) only at a later update at least [SNOOZE_MS] later.
 */
object RatePrompt {
    private const val TAG = "RatePrompt"
    private const val PLAY_STORE_PACKAGE = "com.android.vending"
    internal const val SNOOZE_MS = 14L * 24 * 60 * 60 * 1000

    internal fun shouldAsk(
        installedFromPlay: Boolean,
        reviewed: Boolean,
        snoozedAt: Long,
        snoozedVersion: String,
        updateVersion: String,
        now: Long,
    ): Boolean {
        if (!installedFromPlay || reviewed) return false
        if (snoozedAt == 0L) return true
        return updateVersion != snoozedVersion && now - snoozedAt >= SNOOZE_MS
    }

    /** The app came from Google Play (the In-App Review card works only for those installs). */
    fun installedFromPlay(context: Context): Boolean = runCatching {
        val pm = context.packageManager
        val installer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pm.getInstallSourceInfo(context.packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(context.packageName)
        }
        installer == PLAY_STORE_PACKAGE
    }.getOrDefault(false)

    /**
     * The person tapped "Get it on Google Play" for [updateVersion]: asks for a rating first when due, then
     * [openStore] runs (always, whichever way the popup closes).
     */
    fun beforePlayStore(activity: Activity, updateVersion: String, openStore: () -> Unit) {
        val due = shouldAsk(
            installedFromPlay = installedFromPlay(activity),
            reviewed = VersionCheck.ratePromptReviewed[activity],
            snoozedAt = VersionCheck.ratePromptSnoozedAt[activity],
            snoozedVersion = VersionCheck.ratePromptSnoozedVersion[activity],
            updateVersion = updateVersion,
            now = System.currentTimeMillis(),
        )
        if (!due || show(activity, updateVersion, openStore) == null) openStore()
    }

    /** The popup; null when the activity is gone. */
    private fun show(activity: Activity, updateVersion: String, openStore: () -> Unit): ExpressiveDialogs.Handle? {
        var answered = false
        var handle: ExpressiveDialogs.Handle? = null
        fun answer(block: () -> Unit) {
            answered = true
            handle?.dismiss()
            block()
        }
        handle = ExpressiveDialogs.alert(
            activity = activity,
            title = activity.getString(R.string.rate_prompt_title),
            message = activity.getString(R.string.rate_prompt_body),
            icon = Icons.Outlined.FavoriteBorder,
            confirm = ExpressiveDialogs.Action(activity.getString(R.string.rate_prompt_rate), dismissOnClick = false) {
                answer { launchReview(activity, updateVersion, openStore) }
            },
            dismiss = ExpressiveDialogs.Action(activity.getString(R.string.rate_prompt_later), dismissOnClick = false) {
                answer {
                    snooze(activity, updateVersion)
                    openStore()
                }
            },
            // Back or a tap outside: as "Remind me later" (the person still wants the update).
            onDismiss = {
                if (!answered) {
                    answered = true
                    snooze(activity, updateVersion)
                    openStore()
                }
            },
        )
        return handle
    }

    private fun snooze(context: Context, updateVersion: String) {
        VersionCheck.ratePromptSnoozedAt[context] = System.currentTimeMillis()
        VersionCheck.ratePromptSnoozedVersion[context] = updateVersion
    }

    /** Google's card, then the store; a failure (no Play services, quota, not from Play) goes straight to the store. */
    private fun launchReview(activity: Activity, updateVersion: String, openStore: () -> Unit) {
        val manager = runCatching { ReviewManagerFactory.create(activity) }.getOrElse {
            Log.w(TAG, "In-App Review not available", it)
            snooze(activity, updateVersion)
            openStore()
            return
        }
        manager.requestReviewFlow().addOnCompleteListener { request ->
            if (!request.isSuccessful || activity.isFinishing || activity.isDestroyed) {
                Log.w(TAG, "Review flow not available", request.exception)
                snooze(activity, updateVersion)
                openStore()
                return@addOnCompleteListener
            }
            manager.launchReviewFlow(activity, request.result).addOnCompleteListener {
                // Finished (rated, closed, or Google chose not to show the card): never asked again.
                VersionCheck.ratePromptReviewed[activity] = true
                openStore()
            }
        }
    }
}
