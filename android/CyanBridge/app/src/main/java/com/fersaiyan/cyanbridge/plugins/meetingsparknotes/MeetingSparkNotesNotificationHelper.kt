package com.fersaiyan.cyanbridge.plugins.meetingsparknotes

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

/** The notification channel of Spark Meetings' transcription and notes progress ([MeetingNotesWorker]). */
object MeetingSparkNotesNotificationHelper {
    const val CHANNEL_ID = "meeting_spark_notes_service"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Meeting Spark Notes",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Shows meeting recording, transcription, and summary progress"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        nm.createNotificationChannel(ch)
    }
}
