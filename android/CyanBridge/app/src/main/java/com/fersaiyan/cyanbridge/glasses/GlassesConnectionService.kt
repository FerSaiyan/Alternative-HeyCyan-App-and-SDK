package com.fersaiyan.cyanbridge.glasses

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
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyEvent

/**
 * Foreground service of type `connectedDevice` while glasses are connected (owner 2026-12-07; Settings > "Keep AI
 * ready while glasses are connected", default on). Without it, a glasses session in the background leaves the
 * process cached: Android trims it (ModelResidency then unloads the model) and may kill it, which also drops the
 * glasses link. It does no work itself; it only keeps the process important while the link is up.
 *
 * - Started by [sync] when a family without its own connection service connects (GlassesLinkState), stopped when
 *   the last one disconnects or the setting is turned off. MYVU and the Mentra SDK families keep their own service.
 * - Android 12+: started only where Android allows it ([GlassesServiceStartPolicy]); otherwise logged and retried
 *   when the app comes to the front. Android 14+: the `connectedDevice` type needs FOREGROUND_SERVICE_CONNECTED_DEVICE
 *   plus one of CHANGE_NETWORK_STATE / CHANGE_WIFI_STATE / BLUETOOTH_CONNECT (all declared); a refused start is
 *   caught. Android 15+: `connectedDevice` has no time limit, [onTimeout] still stops cleanly.
 * - One notification: questions and Live post under this service's id while it runs (SharedForegroundNotification).
 */
class GlassesConnectionService : Service() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.glasses_service_channel), NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) },
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopNow("stop requested")
            return START_NOT_STICKY
        }
        val started = startForegroundSafely()
        if (startHandled() || !started) {
            // A stop arrived before onStartCommand, or Android refused the foreground start.
            stopNow(if (started) "disconnected while starting" else "foreground start refused")
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground-service time limit reached (type=$fgsType); stopping")
        stopNow("time limit")
    }

    override fun onDestroy() {
        foreground = false
        val others = SharedForegroundNotification.onStopped(SERVICE)
        if (others.isNotEmpty()) Log.i(TAG, "Notification stays with $others")
        // The process may no longer be protected: let the residency policy look at it now.
        ModelResidency.post(ResidencyEvent.Tick)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundSafely(): Boolean {
        val id = SharedForegroundNotification.idFor(SERVICE, NOTIFICATION_ID)
        // Taking over a question's or Live's notification: keep what it shows until it ends.
        val notification = if (id != NOTIFICATION_ID) activeNotification(id) ?: buildNotification(this) else buildNotification(this)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        return runCatching { ServiceCompat.startForeground(this, id, notification, type) }
            .onSuccess {
                foreground = true
                notificationId = id
                lastRefusal = null
                SharedForegroundNotification.onForeground(SERVICE, id)
                Log.i(TAG, "Glasses foreground service running (notification $id)")
            }
            .onFailure {
                lastRefusal = it.javaClass.simpleName + ": " + it.message
                Log.w(TAG, "Glasses foreground service refused; the app keeps its usual background behaviour", it)
            }
            .isSuccess
    }

    private fun activeNotification(id: Int) = runCatching {
        getSystemService(NotificationManager::class.java).activeNotifications.firstOrNull { it.id == id }?.notification
    }.getOrNull()

    private fun stopNow(reason: String) {
        Log.i(TAG, "Stopping the glasses foreground service ($reason)")
        foreground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val TAG = "GlassesConnectionSvc"
        const val SERVICE = "glasses"
        private const val CHANNEL_ID = "glasses_connection"
        private const val NOTIFICATION_ID = 7045
        private const val ACTION_START = "com.fersaiyan.cyanbridge.action.GLASSES_SERVICE_START"
        private const val ACTION_STOP = "com.fersaiyan.cyanbridge.action.GLASSES_SERVICE_STOP"

        /** In the foreground now. */
        @Volatile var foreground = false
            private set
        @Volatile private var notificationId = NOTIFICATION_ID

        /** Why the last start was not attempted or was refused (diagnostics, Device Run), null after a start. */
        @Volatile var lastRefusal: String? = null
            private set

        // Android kills the app when a service started with startForegroundService() is stopped before it called
        // startForeground(), so a stop that arrives first waits for onStartCommand (as AiQuestionForegroundService).
        private val startLock = Any()
        private var startPending = false
        private var stopPending = false

        private fun startHandled(): Boolean = synchronized(startLock) {
            val stop = stopPending
            startPending = false
            stopPending = false
            stop
        }

        /** Starts or stops the service for the current glasses links and setting. */
        fun sync(context: Context, links: GlassesLinks.Snapshot = GlassesLinkState.snapshot()) {
            val app = context.applicationContext
            if (GlassesServiceStartPolicy.wanted(ModelResidency.enabled(app), links)) start(app) else stop(app)
        }

        private fun start(context: Context) {
            if (foreground || synchronized(startLock) { startPending }) return
            val allowed = GlassesServiceStartPolicy.allowed(
                sdkInt = Build.VERSION.SDK_INT,
                appVisible = ModelResidency.appVisible,
                batteryOptimizationIgnored = runCatching {
                    context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
                }.getOrDefault(false),
            )
            if (allowed == null) {
                lastRefusal = "not allowed from the background (app not visible, battery optimization on)"
                Log.i(TAG, "Glasses connected in the background; foreground service not started ($lastRefusal). Retrying when the app opens.")
                return
            }
            synchronized(startLock) {
                startPending = true
                stopPending = false
            }
            val intent = Intent(context, GlassesConnectionService::class.java).setAction(ACTION_START)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onSuccess { Log.i(TAG, "Starting the glasses foreground service ($allowed)") }
                .onFailure {
                    synchronized(startLock) { startPending = false }
                    lastRefusal = it.javaClass.simpleName + ": " + it.message
                    Log.w(TAG, "Glasses foreground service could not be requested ($allowed)", it)
                }
        }

        private fun stop(context: Context) {
            synchronized(startLock) {
                if (startPending) {
                    stopPending = true
                    return
                }
            }
            if (!foreground) return
            context.stopService(Intent(context, GlassesConnectionService::class.java))
        }

        /** Posts the glasses text again after a question or Live session that shared the notification ended. */
        fun refreshNotification(context: Context) {
            if (!foreground) return
            runCatching {
                val app = context.applicationContext
                app.getSystemService(NotificationManager::class.java).notify(notificationId, buildNotification(app))
            }.onFailure { Log.w(TAG, "Could not refresh the glasses notification", it) }
        }

        private fun buildNotification(context: Context) = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.getString(R.string.glasses_service_title))
            .setContentText(context.getString(R.string.glasses_service_text))
            .setContentIntent(
                PendingIntent.getActivity(
                    context, 0, Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }
}
