package com.fersaiyan.cyanbridge.plugins.errandbrain

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import com.fersaiyan.cyanbridge.R

/**
 * Alarms and timers in the phone's Clock app (AlarmClock intents, no Tasker): the Clock app rings them on time and
 * owns snooze. Starting it from the background needs "Display over other apps" (which glasses questions ask for);
 * without it, a notification asks the user to tap to set it.
 */
internal object RemindMeClock {
    private const val TAG = "RemindMeClock"
    private const val CHANNEL_ID = "remind_me_clock"

    enum class Result { SET, NEEDS_TAP, NO_CLOCK_APP }

    fun setAlarm(context: Context, hour: Int, minute: Int, label: String): Result =
        launch(
            context,
            Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true),
            context.getString(R.string.plugin_remind_me_tap_alarm, "%02d:%02d".format(hour, minute)),
        )

    fun setTimer(context: Context, seconds: Int, label: String): Result =
        launch(
            context,
            Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true),
            context.getString(R.string.plugin_remind_me_tap_timer),
        )

    private fun launch(context: Context, intent: Intent, tapText: String): Result {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(context.packageManager) == null) return Result.NO_CLOCK_APP
        // Android blocks activity starts from the background unless the app may draw over others.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(context)) {
            val started = runCatching { context.startActivity(intent) }
                .onFailure { Log.w(TAG, "Clock app did not start", it) }.isSuccess
            if (started) return Result.SET
        }
        notifyTap(context, intent, tapText)
        return Result.NEEDS_TAP
    }

    private fun notifyTap(context: Context, intent: Intent, text: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.plugin_remind_me_name), NotificationManager.IMPORTANCE_HIGH),
            )
        }
        val pi = PendingIntent.getActivity(context, text.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.getString(R.string.plugin_remind_me_name))
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(text.hashCode(), notification) }
    }
}
