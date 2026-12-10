package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import platform.UserNotifications.UNAuthorizationOptionAlert
import platform.UserNotifications.UNAuthorizationOptionSound
import platform.UserNotifications.UNUserNotificationCenter

/**
 * Setup's download step asks for notifications before the starter model downloads (Android
 * OnboardingFeatureDestination.requestDownloadNotificationsThen), so setup can say when the model is ready.
 * The "ready" / "failed" notifications themselves come from [IosStatusPresence].
 */
internal object IosModelDownloadNotifications {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var requestInFlight = false

    /** Asks for notifications (iOS asks only once; later calls answer at once), then runs [next] on the main thread whatever the answer. */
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
}
