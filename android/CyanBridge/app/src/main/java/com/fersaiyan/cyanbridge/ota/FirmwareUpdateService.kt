package com.fersaiyan.cyanbridge.ota

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.MainActivity
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.localmodels.residency.ModelResidency
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateStep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/** How a glasses update ended, for its last notification. */
enum class FirmwareUpdateResult { INSTALLED, SENT_UNCONFIRMED, FAILED, CANCELLED }

/**
 * Keeps the app running while a glasses update runs (Bluetooth or camera chip, any family): an ongoing notification
 * with the progress, and the processor and Wi-Fi awake. Whoever runs the update calls [begin], [progress] and [end];
 * the work itself stays with them. When the app is not visible at the end, a second notification says how it went.
 */
class FirmwareUpdateService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel(this)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        val started = runCatching { ServiceCompat.startForeground(this, NOTIFICATION_ID, ongoing(this), type) }
            .onFailure { Log.w(TAG, "Update service refused; the update goes on without it", it) }
            .isSuccess
        // The update may have ended before Android started the service.
        val stop = synchronized(lock) {
            startPending = false
            foreground = started && active != null
            !foreground
        }
        if (stop) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        holdAwake()
        // A percentage may have come in while the service was starting.
        notifyOngoing(this)
        return START_NOT_STICKY
    }

    private fun holdAwake() {
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:firmware-update")
                .apply { setReferenceCounted(false) }
        }
        runCatching { wakeLock?.acquire(MAX_DURATION_MS) }
        if (wifiLock == null) {
            @Suppress("DEPRECATION")
            wifiLock = com.fersaiyan.cyanbridge.network.DeviceWifi.wifiManager(this)
                ?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "$packageName:firmware-update")
                ?.apply { setReferenceCounted(false) }
        }
        runCatching { wifiLock?.acquire() }
    }

    override fun onDestroy() {
        synchronized(lock) { foreground = false }
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "FirmwareUpdateSvc"
        private const val CHANNEL_ID = "firmware_update"
        private const val NOTIFICATION_ID = 7061
        private const val RESULT_NOTIFICATION_ID = 7062
        private const val MAX_DURATION_MS = 45L * 60L * 1000L

        private val lock = Any()
        private var active: Any? = null
        private var percent: Int? = null
        private var step: GlassesUpdateStep? = null
        private var foreground = false
        private var startPending = false

        /** Runs installs that must not end with the screen that started them. */
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** An update by [owner] starts. */
        fun begin(context: Context, owner: Any) {
            val app = context.applicationContext
            val start = synchronized(lock) {
                active = owner
                percent = null
                step = null
                val needed = !foreground && !startPending
                if (needed) startPending = true
                needed
            }
            runCatching { app.getSystemService(NotificationManager::class.java).cancel(RESULT_NOTIFICATION_ID) }
            if (!start) return notifyOngoing(app)
            runCatching { ContextCompat.startForegroundService(app, Intent(app, FirmwareUpdateService::class.java)) }
                .onFailure {
                    synchronized(lock) { startPending = false }
                    Log.w(TAG, "Update service could not be started; the update goes on without it", it)
                }
        }

        /** [percent] of the running [step], as on the glasses screen's card; null while there is none to tell. */
        fun progress(context: Context, owner: Any, percent: Int?, step: GlassesUpdateStep? = null) {
            val changed = synchronized(lock) {
                val new = percent?.coerceIn(0, 100)
                (active === owner && (new != this.percent || step != this.step)).also {
                    if (it) {
                        this.percent = new
                        this.step = step
                    }
                }
            }
            if (changed) notifyOngoing(context.applicationContext)
        }

        fun end(context: Context, owner: Any, result: FirmwareUpdateResult) {
            val app = context.applicationContext
            val stop = synchronized(lock) {
                if (active !== owner) return
                active = null
                percent = null
                // A service that is still starting stops itself in onStartCommand.
                foreground
            }
            if (stop) app.stopService(Intent(app, FirmwareUpdateService::class.java))
            if (!ModelResidency.appVisible) showResult(app, result)
        }

        /** Runs [install] to its end with the notification up, also when the caller is cancelled (its screen closed). */
        suspend fun <T> run(context: Context, install: suspend (progress: (Int?) -> Unit) -> T): T {
            val app = context.applicationContext
            val owner = Any()
            return scope.async {
                begin(app, owner)
                var result = FirmwareUpdateResult.FAILED
                try {
                    install { progress(app, owner, it) }.also { result = FirmwareUpdateResult.INSTALLED }
                } finally {
                    end(app, owner, result)
                }
            }.await()
        }

        private fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.fw_update_channel), NotificationManager.IMPORTANCE_DEFAULT)
                    .apply { setShowBadge(false) },
            )
        }

        private fun builder(context: Context, title: Int, text: String): NotificationCompat.Builder {
            val open = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(context.getString(title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
        }

        private fun ongoing(context: Context): Notification {
            val (now, doing) = synchronized(lock) { percent to step }
            val text = listOfNotNull(now?.let { "$it%" }, doing?.let(::label)?.let(context::getString), context.getString(R.string.fw_update_running_text))
            return builder(context, R.string.fw_update_running_title, text.joinToString(" · "))
                .setProgress(100, now ?: 0, now == null)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build()
        }

        private fun label(step: GlassesUpdateStep): Int? = when (step) {
            GlassesUpdateStep.PREPARING -> R.string.fw_update_step_preparing
            GlassesUpdateStep.DOWNLOADING -> R.string.fw_update_step_downloading
            GlassesUpdateStep.SENDING -> R.string.fw_update_step_sending
            GlassesUpdateStep.INSTALLING -> R.string.fw_update_step_installing
            GlassesUpdateStep.CHECKING -> R.string.fw_update_step_checking
            GlassesUpdateStep.STOPPING -> R.string.fw_update_step_stopping
            GlassesUpdateStep.DONE, GlassesUpdateStep.UNCONFIRMED, GlassesUpdateStep.FAILED -> null
        }

        private fun notifyOngoing(context: Context) {
            if (!synchronized(lock) { foreground && active != null }) return
            runCatching { context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, ongoing(context)) }
        }

        private fun showResult(context: Context, result: FirmwareUpdateResult) {
            val (title, text) = when (result) {
                FirmwareUpdateResult.INSTALLED -> R.string.fw_offer_done_title to R.string.fw_offer_done_body
                FirmwareUpdateResult.SENT_UNCONFIRMED -> R.string.fw_offer_sent_title to R.string.fw_offer_sent_body
                FirmwareUpdateResult.FAILED -> R.string.fw_offer_failed_title to R.string.fw_offer_failed_body
                FirmwareUpdateResult.CANCELLED -> return
            }
            createChannel(context)
            runCatching {
                context.getSystemService(NotificationManager::class.java)
                    .notify(RESULT_NOTIFICATION_ID, builder(context, title, context.getString(text)).setAutoCancel(true).build())
            }
        }
    }
}
