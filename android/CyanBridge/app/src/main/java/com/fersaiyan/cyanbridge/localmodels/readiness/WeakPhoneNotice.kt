package com.fersaiyan.cyanbridge.localmodels.readiness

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
import com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudFallback
import com.fersaiyan.cyanbridge.shared.localmodels.WeakPhone
import com.fersaiyan.cyanbridge.shared.localmodels.WeakPhoneChoice
import com.fersaiyan.cyanbridge.shared.localmodels.WeakPhoneChoiceSource
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs

/**
 * The weak-phone setup screen (owner-approved text 2026-12-08): when the preparation's speed probe ([PhoneSpeed]) rates
 * the phone too slow for the model, the user chooses between free cloud questions (weak_phone_choice=cloud: glasses
 * voice and camera questions go through FREE CLOUD, ai/router/FreeCloudRoute, until the day's questions run out) and
 * the on-phone AI anyway (weak_phone_choice=local, unchanged). weak_phone_choice_source records "popup" here and
 * "settings" for the Settings switch: free cloud chosen in either place defers the local model's load until the day's
 * free questions are used up (shared FreeCloudLoadDeferral, owner 2026-12-08). Shown at once when the glasses screen is in front,
 * otherwise a silent notification and the screen waits for the glasses screen (ui/main/LiveVoiceTipController).
 * Changed later in Settings > Local models. slow_photos is only logged: its text is not approved.
 */
object WeakPhoneNotice {
    private const val TAG = "WeakPhoneNotice"
    private const val CHANNEL_ID = "weak_phone"
    private const val NOTIFICATION_ID = 7104

    /** The user's answer; null = not asked yet. */
    fun choice(context: Context): WeakPhoneChoice? = WeakPhoneChoice.fromKey(QuestionRouting.weakPhoneChoice[context])

    /** Where the answer was given; cloud from either source defers the model's load (FreeCloudLoadDeferral); unset does not. */
    fun choiceSource(context: Context): WeakPhoneChoiceSource? = WeakPhoneChoiceSource.fromKey(QuestionRouting.weakPhoneChoiceSource[context])

    fun setChoice(context: Context, choice: WeakPhoneChoice, source: WeakPhoneChoiceSource) {
        QuestionRouting.weakPhoneChoice[context] = choice.key
        QuestionRouting.weakPhoneChoiceSource[context] = source.key
        QuestionRouting.weakPhonePending[context] = ""
        DiagnosticEvents.info(DiagnosticSubsystem.MODEL, "weak phone choice", mapOf("choice" to choice.key, "source" to source.key))
        Log.i(TAG, "Weak-phone choice ${choice.key} (${source.key})")
        // Free cloud chosen on the screen or with the Settings switch: the model the preparation left loaded is not kept
        // for questions (ModelResidency, owner 2026-12-08).
        if (com.fersaiyan.cyanbridge.ai.router.FreeCloudRoute.loadDeferred(context)) {
            com.fersaiyan.cyanbridge.localmodels.residency.ModelResidency.post(
                com.fersaiyan.cyanbridge.localmodels.residency.ResidencyEvent.LoadDeferred,
            )
        }
    }

    /**
     * The preparation's speed probe finished for [modelId] ([PhoneSpeed.probeAndStore]): logs the class (slow_photos is
     * tracked here only) and brings the screen for a too_slow phone that has not answered it yet.
     */
    fun afterSpeedProbe(context: Context, modelId: String, activity: () -> Activity?) {
        val verdict = PhoneSpeed.verdict(context, modelId) ?: return
        DiagnosticEvents.info(
            DiagnosticSubsystem.MODEL,
            "phone speed class",
            mapOf(
                "class" to verdict.speedClass.key,
                "model" to modelId,
                "voice_ms" to verdict.voiceMs.toString(),
                "photo_ms" to (verdict.photoMs?.toString() ?: "-"),
            ),
        )
        if (!WeakPhone.shouldPrompt(verdict.speedClass.key, verdict.photoMs != null, choice(context))) return
        QuestionRouting.weakPhonePending[context] = modelId
        val front = activity()?.takeIf(::inFront)
        // Not on top of the "What brought you" question: it stays pending and shows when that closes (the glasses
        // screen's onClosed runs LiveVoiceTipController.maybeShow, which shows pending screens first).
        if (front != null && com.fersaiyan.cyanbridge.analytics.ProductAnalyticsLifecycle.acquisitionPromptShowing(front)) return
        val shown = front?.let { a -> a.runOnUiThread { showDialog(a, modelId) }; true } ?: false
        if (!shown) notify(context.applicationContext)
    }

    /** A waiting screen (the app was not in front): show it now. True when a dialog was shown. */
    fun showPending(activity: Activity): Boolean {
        val modelId = QuestionRouting.weakPhonePending[activity]
        if (modelId.isEmpty()) return false
        if (choice(activity) != null) {
            QuestionRouting.weakPhonePending[activity] = ""
            return false
        }
        return showDialog(activity, modelId)
    }

    /** The screen's text for [modelId], or null without a too_slow verdict that has both times. */
    fun body(context: Context, modelId: String): String? {
        val verdict = PhoneSpeed.verdict(context, modelId) ?: return null
        val photoMs = verdict.photoMs ?: return null
        return context.getString(
            R.string.weak_phone_body,
            WeakPhone.ramGb(DeviceCapabilityService.ramTierGb(context)).toString(),
            WeakPhone.voiceSeconds(verdict.voiceMs),
            WeakPhone.photoSeconds(photoMs),
            FreeCloudFallback.DAILY_FREE_QUESTIONS,
        )
    }

    private fun showDialog(activity: Activity, modelId: String): Boolean {
        val message = body(activity, modelId) ?: run {
            QuestionRouting.weakPhonePending[activity] = ""
            return false
        }
        DiagnosticEvents.info(DiagnosticSubsystem.MODEL, "weak phone screen", mapOf("model" to modelId))
        return ExpressiveDialogs.alert(
            activity = activity,
            title = activity.getString(R.string.weak_phone_title),
            message = message,
            confirm = ExpressiveDialogs.Action(activity.getString(R.string.weak_phone_use_cloud)) {
                setChoice(activity, WeakPhoneChoice.CLOUD, WeakPhoneChoiceSource.POPUP)
            },
            dismiss = ExpressiveDialogs.Action(activity.getString(R.string.weak_phone_use_local)) {
                setChoice(activity, WeakPhoneChoice.LOCAL, WeakPhoneChoiceSource.POPUP)
            },
            // One of the two answers is needed; Settings > Local models changes it later.
            cancelable = false,
        ) != null
    }

    private fun inFront(activity: Activity): Boolean =
        !activity.isFinishing &&
            (activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true

    private fun notify(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.i(TAG, "Notifications are not allowed; the weak-phone screen shows when the glasses screen opens")
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val title = context.getString(R.string.weak_phone_title)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, title, NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = context.getString(R.string.weak_phone_notification_text)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }.onFailure { Log.w(TAG, "Weak-phone notification not shown", it) }
    }
}
