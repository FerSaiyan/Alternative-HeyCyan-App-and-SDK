package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.localmodels.download.ModelDownloadForegroundService
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The object detector Walking Aid needs (the default detector), downloaded on its own when the wearer turns Walking Aid
 * on for the first time (Plugins switch, settings switch, or a start by voice), with no extra tap (owner, 2026-12-11).
 * One download at a time, outliving the screen that started it; progress is shown in a notification (the model
 * download channel) and on the Walking Aid settings screen ([state]).
 *
 * Installs that already have a detector (YOLO11n from 2.5.1 and older) are left alone: their YOLOX offer is the
 * one-time popup ([WalkingAidDetectorUpgrade]), and a declined popup stays declined.
 */
internal object WalkingAidDetectorDownload {
    sealed interface State {
        data object Idle : State
        data class Downloading(val percent: Int) : State
        data object Ready : State
        data class Failed(val reason: Reason) : State
    }

    enum class Reason { NETWORK, STORAGE, OTHER }

    private const val TAG = "WalkingAidDetectorDl"
    private const val NOTIFICATION_ID = 77422

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)

    /** Downloads the default detector when Walking Aid has none yet; true when a download runs or was started. */
    fun startIfMissing(context: Context): Boolean {
        if (WalkingAidModelInstaller.activeDetector(context) != null) return false
        return start(context)
    }

    /** Downloads the default detector (the settings' download and retry buttons); true when a download runs or was started. */
    fun start(context: Context): Boolean {
        val app = context.applicationContext
        val entry = WalkingAidModelCatalog.defaultDetector
        if (WalkingAidModelInstaller.isInstalled(app, entry)) return false
        if (!running.compareAndSet(false, true)) return true
        _state.value = State.Downloading(0)
        notifyProgress(app, 0)
        scope.launch {
            var shown = 0
            var notifiedAtMs = 0L
            try {
                WalkingAidModelInstaller.install(app, entry) { progress ->
                    // The detector file is most of it (0-90 %); its NPU build and the sign reader follow (90-99 %),
                    // each reporting 0-100 of its own: the bar never goes back.
                    val percent = if (progress.totalBytes == 100L) 90 + progress.percent * 9 / 100 else progress.percent * 90 / 100
                    if (percent > shown) {
                        shown = percent
                        _state.value = State.Downloading(percent)
                        // Android drops notification updates sent faster than a few per second.
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - notifiedAtMs >= 1_000L) {
                            notifiedAtMs = now
                            notifyProgress(app, percent)
                        }
                    }
                }
                Log.i(TAG, "${entry.displayName} installed")
                _state.value = State.Ready
                notifyFinal(app, app.getString(R.string.walking_aid_detector_ready_notification))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.w(TAG, "Download of ${entry.displayName} failed: ${error.message}")
                val reason = when {
                    error is IOException -> Reason.NETWORK
                    error.message?.contains("storage", ignoreCase = true) == true -> Reason.STORAGE
                    else -> Reason.OTHER
                }
                _state.value = State.Failed(reason)
                notifyFinal(app, app.getString(R.string.walking_aid_detector_failed_notification))
            } finally {
                running.set(false)
            }
        }
        return true
    }

    private fun notifyProgress(context: Context, percent: Int) =
        post(context, context.getString(R.string.walking_aid_detector_downloading, percent), percent, ongoing = true)

    private fun notifyFinal(context: Context, text: String) = post(context, text, 0, ongoing = false)

    /** On the model download channel; nothing is shown without the notification permission. */
    private fun post(context: Context, text: String, percent: Int, ongoing: Boolean) {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                manager.getNotificationChannel(ModelDownloadForegroundService.CHANNEL_ID) == null
            ) {
                manager.createNotificationChannel(
                    NotificationChannel(ModelDownloadForegroundService.CHANNEL_ID, "Model Downloads", NotificationManager.IMPORTANCE_LOW)
                        .apply {
                            description = "Shows model download progress"
                            setShowBadge(false)
                        },
                )
            }
            val open = PendingIntent.getActivity(
                context, NOTIFICATION_ID,
                AppRoute.WALKING_AID_SETTINGS.intent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val notification = NotificationCompat.Builder(context, ModelDownloadForegroundService.CHANNEL_ID)
                .setSmallIcon(if (ongoing) android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_download_done)
                .setContentTitle(context.getString(R.string.walking_aid_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .setOnlyAlertOnce(true)
                .setProgress(if (ongoing) 100 else 0, percent, false)
                .setContentIntent(open)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        }.onFailure { Log.w(TAG, "Download notification not shown: ${it.message}") }
    }
}
