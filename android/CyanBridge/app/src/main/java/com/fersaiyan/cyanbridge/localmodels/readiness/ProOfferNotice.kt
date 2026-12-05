package com.fersaiyan.cyanbridge.localmodels.readiness

import android.Manifest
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
import com.fersaiyan.cyanbridge.ui.nav.AppRoute

/**
 * A phone that can't run any on-device model gets no automatic free Gemini Live: a glasses question there says why,
 * and this notification offers the Pro benefits screen. A notification, not a dialog or a started screen: the question
 * usually comes from the glasses with the phone in a pocket, where a dialog waits unseen (and Android does not let a
 * background app open a screen). One notice, replaced on the next question, silent.
 */
object ProOfferNotice {
    private const val TAG = "ProOfferNotice"
    private const val CHANNEL_ID = "pro_offer"
    private const val NOTIFICATION_ID = 7102

    fun show(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.i(TAG, "Notifications are not allowed; the glasses said why the question can't be answered")
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "CyanBridge Pro", NotificationManager.IMPORTANCE_LOW),
        )
        val openPro = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            AppRoute.PRO_SUBSCRIPTION.intent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = "This phone can't run on-device AI. Cloud answers need CyanBridge Pro. You can still start " +
            "Gemini Live from the Glasses screen."
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Answers on this phone need Pro")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openPro)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
            .onFailure { Log.w(TAG, "Pro offer not shown", it) }
    }
}
