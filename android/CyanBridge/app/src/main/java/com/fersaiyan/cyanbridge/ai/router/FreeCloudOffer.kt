package com.fersaiyan.cyanbridge.ai.router

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.fersaiyan.cyanbridge.MainActivity
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService
import com.fersaiyan.cyanbridge.localmodels.device.DeviceSnapshot
import com.fersaiyan.cyanbridge.localmodels.download.StarterModelDownload
import com.fersaiyan.cyanbridge.localmodels.readiness.LocalModelReadinessMonitor
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudFallback
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.prefs.store
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import java.time.LocalDate

/**
 * The offer that goes with free cloud questions (owner decision 2026-12-07): download Gemma 4 E2B (Qwen 0.8B only on a
 * phone that can't run Gemma, owner 2026-12-08) to answer on the phone for free, or start the 30-day free trial. Shown with the first free cloud question
 * of each day and when the day's free questions run out. A dialog when the app is in front; otherwise a silent
 * notification that opens it (the question usually comes from the glasses with the phone in a pocket). Models this
 * phone can't run are left out, so a phone that can't run any only sees the trial.
 */
object FreeCloudOffer {
    private const val GEMMA_ID = FreeCloudFallback.GEMMA_E2B_ID
    private const val TAG = "FreeCloudOffer"
    private const val CHANNEL_ID = "free_cloud_offer"
    private const val NOTIFICATION_ID = 7103
    private const val PENDING_DAILY = "daily"
    private const val PENDING_LIMIT = "limit"

    private sealed interface Choice {
        data class Download(val entry: LocalModelCatalogEntry) : Choice
        data object Trial : Choice
    }

    /**
     * Only without a usable local model (FreeCloudFallback.showsOffer): a weak phone whose user chose free cloud
     * questions and has Gemma installed is not offered a download (moto g05 2026-12-08, bug C).
     */
    private fun offerApplies(context: Context): Boolean =
        runCatching { FreeCloudFallback.showsOffer(LocalModelReadinessMonitor.current(context)) }.getOrDefault(false)

    /** A free cloud question started: the offer, once a day. */
    fun onFreeQuestion(context: Context, activity: Activity?) {
        if (!offerApplies(context)) return
        val store = AppPrefs.Main.store(context)
        val today = LocalDate.now().toString()
        if (store[AppPrefs.Main.freeCloudOfferDay] == today) return
        store[AppPrefs.Main.freeCloudOfferDay] = today
        present(context, activity, limitReached = false)
    }

    /** The relay refused a question: today's free questions are used up (the glasses already said so). */
    fun onLimitReached(context: Context, activity: Activity?) {
        if (!offerApplies(context)) return
        AppPrefs.Main.store(context)[AppPrefs.Main.freeCloudOfferDay] = LocalDate.now().toString()
        present(context, activity, limitReached = true)
    }

    private fun present(context: Context, activity: Activity?, limitReached: Boolean) {
        DiagnosticEvents.info(DiagnosticSubsystem.QUESTION, "free cloud offer", mapOf("limit_reached" to limitReached.toString()))
        val visible = activity != null && !activity.isFinishing &&
            (activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
        if (visible) activity!!.runOnUiThread { showDialog(activity, limitReached) } else notify(context.applicationContext, limitReached)
    }

    /**
     * A notified offer is waiting: show it now (the glasses screen opened, ui/main/LiveVoiceTipController). True when
     * a dialog was shown.
     */
    fun showPending(activity: Activity): Boolean {
        val store = AppPrefs.Main.store(activity)
        val pending = store[AppPrefs.Main.freeCloudOfferPending]
        if (pending.isEmpty()) return false
        store[AppPrefs.Main.freeCloudOfferPending] = ""
        // A model may have been installed, or a plan started, since the notification.
        if (!FreeCloudRoute.active(activity) || !offerApplies(activity)) return false
        showDialog(activity, limitReached = pending == PENDING_LIMIT)
        return true
    }

    /** The choice dialog. */
    fun showDialog(activity: Activity, limitReached: Boolean) {
        val choices = choices(activity)
        val labels = choices.map { choice ->
            when (choice) {
                is Choice.Download -> activity.getString(
                    if (choice.entry.id == GEMMA_ID) R.string.free_cloud_offer_gemma else R.string.free_cloud_offer_qwen,
                    gigabytes(choice.entry),
                )
                Choice.Trial -> activity.getString(R.string.free_cloud_offer_trial)
            }
        }
        val message = activity.getString(
            if (limitReached) R.string.free_cloud_offer_body_limit else R.string.free_cloud_offer_body,
            FreeCloudFallback.DAILY_FREE_QUESTIONS,
        )
        ExpressiveDialogs.list(
            activity = activity,
            title = activity.getString(R.string.free_cloud_offer_title),
            message = message,
            items = labels,
            onSelect = { index ->
                when (val choice = choices[index]) {
                    is Choice.Download -> {
                        DiagnosticEvents.info(DiagnosticSubsystem.QUESTION, "free cloud offer: download", mapOf("model" to choice.entry.id))
                        StarterModelDownload.start(activity, choice.entry)
                    }
                    Choice.Trial -> {
                        DiagnosticEvents.info(DiagnosticSubsystem.QUESTION, "free cloud offer: trial")
                        activity.startActivity(AppRoute.PRO_SUBSCRIPTION.intent(activity))
                    }
                }
            },
            dismiss = ExpressiveDialogs.Action(activity.getString(R.string.free_cloud_offer_later)),
        )
    }

    /** Gemma 4 E2B when this phone can run it, else Qwen 0.8B when it can (FreeCloudFallback.offeredModelIds); the trial always. */
    private fun choices(context: Context): List<Choice> {
        val snapshot = DeviceCapabilityService.snapshot(context)
        return offeredModels(snapshot).map { Choice.Download(it) } + Choice.Trial
    }

    /** The models to offer on a phone with [snapshot] (unit-tested for the 4 GB tier). */
    internal fun offeredModels(snapshot: DeviceSnapshot): List<LocalModelCatalogEntry> {
        fun runs(id: String) = LocalModelCatalogRepository.findById(id)?.let { entry ->
            DeviceCapabilityService.assess(snapshot = snapshot, entry = entry, requireDownloadHeadroom = false).supported
        } == true
        return FreeCloudFallback.offeredModelIds(::runs).mapNotNull(LocalModelCatalogRepository::findById)
    }

    private fun gigabytes(entry: LocalModelCatalogEntry): String =
        String.format(java.util.Locale.getDefault(), "%.1f", entry.sizeBytes / 1_000_000_000.0)

    private fun notify(context: Context, limitReached: Boolean) {
        // The glasses screen shows it when it opens, whether or not the notification is tapped.
        AppPrefs.Main.store(context)[AppPrefs.Main.freeCloudOfferPending] = if (limitReached) PENDING_LIMIT else PENDING_DAILY
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.i(TAG, "Notifications are not allowed; the offer shows when the glasses screen opens")
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.free_cloud_offer_title), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = context.getString(
            if (limitReached) R.string.free_cloud_offer_body_limit else R.string.free_cloud_offer_body,
            FreeCloudFallback.DAILY_FREE_QUESTIONS,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(context.getString(R.string.free_cloud_offer_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }.onFailure { Log.w(TAG, "Free cloud offer not shown", it) }
    }
}
