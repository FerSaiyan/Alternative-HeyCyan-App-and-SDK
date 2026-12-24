package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.fw_offer_done_body
import com.fersaiyan.cyanbridge.shared.generated.resources.fw_offer_done_title
import com.fersaiyan.cyanbridge.shared.generated.resources.fw_offer_failed_body
import com.fersaiyan.cyanbridge.shared.generated.resources.fw_offer_failed_title
import com.fersaiyan.cyanbridge.shared.generated.resources.fw_offer_sent_body
import com.fersaiyan.cyanbridge.shared.generated.resources.fw_offer_sent_title
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_fw_update_reopen
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_fw_update_running
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_more_status_stale
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_status_checking
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_status_downloading
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_status_glasses_connected
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_status_glasses_disconnected
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_status_glasses_not_connected
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_status_model_failed_text
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_status_model_failed_title
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_status_model_ready_text
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_status_model_ready_title
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UserNotifications.UNAuthorizationOptionAlert
import platform.UserNotifications.UNAuthorizationOptionSound
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationSound
import platform.UserNotifications.UNUserNotificationCenter

/**
 * What Android shows in its ongoing notifications (GlassesConnectionService, ModelDownloadForegroundService), on iOS:
 * - a Live Activity on the lock screen and in the Dynamic Island while the glasses are connected or a model downloads
 *   ([StatusActivityBridge], ActivityKit in the Swift host);
 * - a local notification when a model download ends, or the glasses connect or disconnect, while CyanBridge is not in
 *   front. Glasses notifications wait until the link is steady, at most one a minute, replace each other, and are not
 *   sent when the link went back to what the user last saw (a short drop).
 *
 * Notifications need the user's permission, asked once when it first helps: a model download starts, or glasses
 * connect with the app in front (not the automatic reconnect at launch). Without it iOS drops them silently.
 */
internal object IosStatusPresence {
    private const val TAG = "IosStatusPresence"
    private const val GLASSES_NOTIFICATION_ID = "cyanbridge.glasses-status"
    private const val MODEL_NOTIFICATION_ID = "cyanbridge.model-download"
    private const val UPDATE_NOTIFICATION_ID = "cyanbridge.glasses-update"
    /** The glasses link must stay the same this long before a notification. */
    private const val GLASSES_SETTLE_MS = 5_000L
    private const val GLASSES_MIN_GAP_MS = 60_000L
    /** Download progress reaches the Live Activity at most this often (state changes go at once). */
    private const val ACTIVITY_MIN_GAP_MS = 2_000L
    /** Well inside the stale time of StatusActivityController.swift (one hour). */
    private const val ACTIVITY_CONFIRM_MS = 10 * 60_000L
    private const val PERMISSION_DELAY_MS = 1_500L
    /** The automatic reconnect right after launch does not ask for notification permission (a pairing later does). */
    private const val LAUNCH_QUIET_MS = 20_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val startedAt = platformElapsedRealtimeMillis()

    private var glassesSeen = false
    private var glassesConnected = false
    private var glassesLabel = ""
    /** The glasses state the user last saw in the app or in a notification. */
    private var knownConnected: Boolean? = null
    private var lastGlassesNotificationAt = 0L
    private var glassesJob: Job? = null

    private var downloadName: String? = null
    private var downloadPercent: Int? = null
    private var verifying = false

    private var activityJob: Job? = null
    private var lastActivityPushAt = 0L
    private var observersInstalled = false
    private var permissionAsked = false

    // ── Glasses ──

    /** The dashboard's connection changed ([label]: the glasses family, "Unknown" when not known). */
    fun glassesChanged(connected: Boolean, label: String) {
        installObservers()
        val first = !glassesSeen
        val changed = first || connected != glassesConnected
        glassesSeen = true
        glassesConnected = connected
        glassesLabel = label.takeUnless { it.isBlank() || it == "Unknown" }.orEmpty()
        pushActivity(force = changed)
        if (!changed) return
        if (first || !IosBackgroundExecution.isInBackground) {
            // The app is in front (or just started): the user sees the state, nothing to notify.
            knownConnected = connected
            glassesJob?.cancel()
            if (connected && !first && platformElapsedRealtimeMillis() - startedAt > LAUNCH_QUIET_MS) requestNotificationPermission()
            return
        }
        scheduleGlassesNotification()
    }

    private fun scheduleGlassesNotification() {
        glassesJob?.cancel()
        glassesJob = scope.launch {
            delay(GLASSES_SETTLE_MS)
            if (lastGlassesNotificationAt > 0L) {
                val since = platformElapsedRealtimeMillis() - lastGlassesNotificationAt
                if (since < GLASSES_MIN_GAP_MS) delay(GLASSES_MIN_GAP_MS - since)
            }
            val connected = glassesConnected
            if (!IosBackgroundExecution.isInBackground || connected == knownConnected) return@launch
            knownConnected = connected
            lastGlassesNotificationAt = platformElapsedRealtimeMillis()
            post(
                id = GLASSES_NOTIFICATION_ID,
                title = getString(if (connected) Res.string.ios_status_glasses_connected else Res.string.ios_status_glasses_disconnected),
                body = glassesLabel,
                // A lost link matters (the assistant stops answering); a new one is quiet.
                sound = !connected,
            )
        }
    }

    // ── Model downloads (IosLocalModels) ──

    fun downloadStarted(name: String) {
        installObservers()
        downloadName = name
        downloadPercent = null
        verifying = false
        pushActivity(force = true)
    }

    fun downloadProgress(name: String, percent: Int?) {
        val changed = name != downloadName || verifying
        if (!changed && percent == downloadPercent) return
        downloadName = name
        downloadPercent = percent
        verifying = false
        pushActivity(force = changed)
    }

    fun downloadVerifying(name: String) {
        downloadName = name
        verifying = true
        pushActivity(force = true)
    }

    /** The download stopped without a result to tell (cancelled by the user, or interrupted and restarting later). */
    fun downloadStopped() {
        downloadName = null
        downloadPercent = null
        verifying = false
        pushActivity(force = true)
    }

    /** The download ended: installed, or failed. The user hears about it when the app is not in front. */
    fun downloadFinished(name: String, installed: Boolean) {
        downloadStopped()
        if (!IosBackgroundExecution.isInBackground) return
        scope.launch {
            post(
                id = MODEL_NOTIFICATION_ID,
                title = getString(if (installed) Res.string.ios_status_model_ready_title else Res.string.ios_status_model_failed_title),
                body = getString(if (installed) Res.string.ios_status_model_ready_text else Res.string.ios_status_model_failed_text, name),
                sound = true,
            )
        }
    }

    // ── Glasses updates (IosFamilyOta) ──

    enum class UpdateEnd { INSTALLED, SENT, FAILED }

    private var updating = false
    private var updatePercent: Int? = null

    /** An update is being sent to the glasses, or they restart with it. */
    fun updateProgress(percent: Int?) {
        installObservers()
        val first = !updating
        if (!first && percent == updatePercent) return
        updating = true
        updatePercent = percent
        if (first) requestNotificationPermission()
        pushActivity(force = first)
    }

    /** The update is over; null when there is nothing to tell (stopped by the user). Does nothing when none ran. */
    fun updateEnded(end: UpdateEnd?) {
        if (!updating) return
        updating = false
        updatePercent = null
        pushActivity(force = true)
        UNUserNotificationCenter.currentNotificationCenter().removeDeliveredNotificationsWithIdentifiers(listOf(UPDATE_NOTIFICATION_ID))
        if (end == null || !IosBackgroundExecution.isInBackground) return
        val (title, body) = when (end) {
            UpdateEnd.INSTALLED -> Res.string.fw_offer_done_title to Res.string.fw_offer_done_body
            UpdateEnd.SENT -> Res.string.fw_offer_sent_title to Res.string.fw_offer_sent_body
            UpdateEnd.FAILED -> Res.string.fw_offer_failed_title to Res.string.fw_offer_failed_body
        }
        scope.launch { post(UPDATE_NOTIFICATION_ID, getString(title), getString(body), sound = true) }
    }

    /** iOS may pause the app soon after it leaves the screen, and the transfer with it: ask the user to come back. */
    private fun onLeftTheScreen() {
        if (!updating) return
        scope.launch {
            val title = getString(Res.string.ios_fw_update_running)
            val body = getString(Res.string.ios_fw_update_reopen)
            if (updating && IosBackgroundExecution.isInBackground) post(UPDATE_NOTIFICATION_ID, title, body, sound = true)
        }
    }

    // ── Notifications ──

    /** Asks for notification permission once, with the app in front (iOS shows its prompt only the first time). */
    fun requestNotificationPermission() {
        if (permissionAsked) return
        permissionAsked = true
        scope.launch {
            // Lets the tap that started this (Download, Connect) finish before the system prompt.
            delay(PERMISSION_DELAY_MS)
            if (IosBackgroundExecution.isInBackground) {
                permissionAsked = false
                return@launch
            }
            UNUserNotificationCenter.currentNotificationCenter()
                .requestAuthorizationWithOptions(UNAuthorizationOptionAlert or UNAuthorizationOptionSound) { granted, _ ->
                    PlatformLogger.i(TAG, "Notification permission: ${if (granted) "allowed" else "not allowed"}")
                }
        }
    }

    private fun post(id: String, title: String, body: String, sound: Boolean) {
        val content = UNMutableNotificationContent()
        content.setTitle(title)
        if (body.isNotBlank()) content.setBody(body)
        if (sound) content.setSound(UNNotificationSound.defaultSound)
        // No trigger: delivered now. The same identifier replaces the earlier notification of that kind.
        val request = UNNotificationRequest.requestWithIdentifier(id, content, null)
        UNUserNotificationCenter.currentNotificationCenter().addNotificationRequest(request, withCompletionHandler = null)
        PlatformLogger.i(TAG, "Notification ($id): $title${if (body.isNotBlank()) " - $body" else ""}")
    }

    /** Back in front: the user sees the state, so an old glasses notification goes and the Live Activity can start. */
    private fun installObservers() {
        if (observersInstalled) return
        observersInstalled = true
        scope.launch {
            // Tells iOS that the status still holds; without it the lock screen says that it is old.
            while (true) {
                delay(ACTIVITY_CONFIRM_MS)
                if (glassesConnected || downloadName != null || updating) pushActivity()
            }
        }
        NSNotificationCenter.defaultCenter.addObserverForName(
            UIApplicationDidEnterBackgroundNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _ -> onLeftTheScreen() }
        NSNotificationCenter.defaultCenter.addObserverForName(
            UIApplicationDidBecomeActiveNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            glassesJob?.cancel()
            if (glassesSeen) knownConnected = glassesConnected
            UNUserNotificationCenter.currentNotificationCenter()
                .removeDeliveredNotificationsWithIdentifiers(listOf(GLASSES_NOTIFICATION_ID, UPDATE_NOTIFICATION_ID))
            // iOS only starts a Live Activity from the foreground: one that could not start in the background starts now.
            pushActivity(force = true)
        }
    }

    // ── Live Activity ──

    private fun pushActivity(force: Boolean = false) {
        val bridge = StatusActivityRegistry.bridge ?: return
        activityJob?.cancel()
        val wait = if (force) 0L else (ACTIVITY_MIN_GAP_MS - (platformElapsedRealtimeMillis() - lastActivityPushAt)).coerceAtLeast(0L)
        activityJob = scope.launch {
            if (wait > 0L) delay(wait)
            val connected = glassesConnected
            val name = downloadName
            val glassesTitle = getString(if (connected) Res.string.ios_status_glasses_connected else Res.string.ios_status_glasses_not_connected)
            val update = updating
            val downloadText = when {
                update -> getString(Res.string.ios_fw_update_running)
                name == null -> ""
                verifying -> getString(Res.string.ios_status_checking, name)
                else -> getString(Res.string.ios_status_downloading, name)
            }
            lastActivityPushAt = platformElapsedRealtimeMillis()
            bridge.update(
                glassesConnected = connected,
                glassesTitle = glassesTitle,
                glassesDetail = if (connected) glassesLabel else "",
                downloading = update || name != null,
                downloadText = downloadText,
                downloadPercent = when {
                    update -> updatePercent ?: -1
                    name == null || verifying -> -1
                    else -> downloadPercent ?: -1
                },
                staleTitle = getString(Res.string.ios_more_status_stale),
            )
        }
    }
}
