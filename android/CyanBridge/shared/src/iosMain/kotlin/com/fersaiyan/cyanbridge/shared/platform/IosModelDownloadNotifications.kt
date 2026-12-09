package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.generated.resources.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import platform.UserNotifications.UNAuthorizationOptionAlert
import platform.UserNotifications.UNAuthorizationOptionSound
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationSound
import platform.UserNotifications.UNUserNotificationCenter

/**
 * Model download notifications (Android ModelDownloadForegroundService's "Model Download" notification). iOS has no
 * persistent progress notification: the permission is asked where the download starts, and one notification says
 * when the model is ready or the download failed.
 */
internal object IosModelDownloadNotifications {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var requestInFlight = false

    /**
     * Android OnboardingFeatureDestination.requestDownloadNotificationsThen: asks for notifications (iOS asks only
     * once; later calls answer at once), then runs [next] on the main thread whatever the answer.
     */
    fun requestThen(next: () -> Unit) {
        if (requestInFlight) return
        requestInFlight = true
        UNUserNotificationCenter.currentNotificationCenter()
            .requestAuthorizationWithOptions(UNAuthorizationOptionAlert or UNAuthorizationOptionSound) { _, _ ->
                scope.launch {
                    requestInFlight = false
                    next()
                }
            }
    }

    /** A download started outside setup (Android RequestDownloadNotifications): ask, without waiting. */
    fun request() = requestThen {}

    /** "<model> is ready", or "Download failed: <reason>" when [failure] is set. */
    fun notifyFinished(modelName: String, failure: String?) {
        scope.launch {
            val content = UNMutableNotificationContent()
            content.setTitle(getString(Res.string.i18n_ios_model_notification_title))
            content.setBody(
                if (failure == null) getString(Res.string.i18n_ios_model_notification_ready, modelName)
                else getString(Res.string.i18n_ios_model_notification_failed, failure),
            )
            content.setSound(UNNotificationSound.defaultSound)
            // No trigger: delivered now (shown when the app is in the background or the host allows it in front).
            val request = UNNotificationRequest.requestWithIdentifier("model-download", content, null)
            UNUserNotificationCenter.currentNotificationCenter().addNotificationRequest(request, withCompletionHandler = null)
        }
    }
}
