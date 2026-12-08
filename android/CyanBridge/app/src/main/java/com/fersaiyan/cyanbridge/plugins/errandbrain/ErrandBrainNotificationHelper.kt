package com.fersaiyan.cyanbridge.plugins.errandbrain

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.fersaiyan.cyanbridge.MainActivity
import com.fersaiyan.cyanbridge.R

/** Remind Me's due-reminder notification. */
object ErrandBrainNotificationHelper {
    // A new channel: the old "errand_brain_service" one was default importance and named after the listening service.
    private const val REMINDER_CHANNEL_ID = "remind_me_reminders"
    private const val REMINDER_NOTIFICATION_OFFSET = 100_000

    private fun ensureReminderChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            REMINDER_CHANNEL_ID,
            context.getString(R.string.plugin_remind_me_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.plugin_remind_me_channel_description)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        nm.createNotificationChannel(ch)
    }

    fun showReminder(context: Context, reminderId: String, title: String, description: String) {
        ensureReminderChannel(context)
        val openPi = PendingIntent.getActivity(
            context,
            reminderId.hashCode(),
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val content = description.ifBlank { title }
        val notification = NotificationCompat.Builder(context, REMINDER_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.getString(R.string.plugin_remind_me_name))
            .setContentText(title)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .build()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(REMINDER_NOTIFICATION_OFFSET + reminderId.hashCode(), notification) }
    }
}
