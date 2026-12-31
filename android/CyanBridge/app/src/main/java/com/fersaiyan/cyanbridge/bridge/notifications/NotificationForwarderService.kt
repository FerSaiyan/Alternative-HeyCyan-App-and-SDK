package com.fersaiyan.cyanbridge.bridge.notifications

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridge
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs as AutomationPrefs
import com.fersaiyan.cyanbridge.localagent.LocalAgentNotificationSpeaker
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs
import com.fersaiyan.cyanbridge.shared.display.GlassesNotifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Listens for phone notifications and forwards them to the connected glasses
 * via [GlassesBridge.showNotification].
 *
 * MemoMind shows them as native notification cards (service 0x05, command 0x01),
 * the route the official MemoMind app uses for phone notifications.
 *
 * Enable/disable via [setEnabled]. The service itself is always bound when
 * the user grants Notification Listener access in system settings; the
 * flag controls whether incoming notifications are actually forwarded.
 */
class NotificationForwarderService : NotificationListenerService() {

    private var lastReadAloudFingerprint: String? = null
    private var lastReadAloudAtMs: Long = 0L

    companion object {
        private const val TAG = "NotificationForwarder"
        private const val CYANBRIDGE_PACKAGE = "com.fersaiyan.cyanbridge"

        /** Packages to never forward (avoid loops). */
        private val BLOCKED_PACKAGES = setOf(
            CYANBRIDGE_PACKAGE,
            "android",
            "com.android.systemui",
        )
        private val WHATSAPP_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
        )
        private const val DUPLICATE_WINDOW_MS = 10_000L

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        @Volatile private var connected: NotificationForwarderService? = null

        /**
         * Reads the ride app notifications showing now (Walking Aid checks them at its start, as the ride was often booked
         * before, and every few seconds while it runs). No-op without notification access.
         */
        fun scanActiveRideNotifications() {
            val service = connected ?: return
            runCatching { service.activeNotifications }.getOrNull()?.forEach(::offerRideNotification)
        }

        /** Every text field a ride notification may carry its car in (title, text, big text, lines, sub/summary text). */
        private fun offerRideNotification(notification: StatusBarNotification) {
            val packageName = notification.packageName ?: return
            val rides = com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.RideNotificationPlate
            if (!rides.isRideApp(packageName)) return
            val extras = notification.notification?.extras ?: return
            val texts = buildList {
                listOf("android.title", "android.title.big", "android.text", "android.bigText", "android.subText",
                    "android.summaryText", "android.infoText", "android.shortCriticalText").forEach { add(extras.getCharSequence(it)?.toString()) }
                extras.getCharSequenceArray("android.textLines")?.forEach { add(it?.toString()) }
                add(notification.notification?.tickerText?.toString())
            }
            rides.onNotification(packageName, *texts.toTypedArray())
        }

        /** Check if the listener is currently bound by the system. */
        fun isListenerBound(context: Context): Boolean {
            val flat = ComponentName(context, NotificationForwarderService::class.java).flattenToString()
            val enabledListeners = android.provider.Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            )
            return enabledListeners?.contains(flat) == true
        }
    }

    /** The phone's notification access, which its owner gives in the system settings. */
    class Access(private val context: Context) : GlassesNotifications.Access {
        override fun granted(): Boolean = isListenerBound(context)

        override fun ask() {
            val settings = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(settings) }.onFailure { Log.w(TAG, "Notification access settings did not open", it) }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn ?: return

        val packageName = notification.packageName ?: return
        if (packageName in BLOCKED_PACKAGES) return
        // Before the title check: a ride app's notification may carry its car only in other fields.
        offerRideNotification(notification)

        val extras = notification.notification?.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString() ?: return
        val text = extras.getCharSequence("android.text")?.toString() ?: ""

        maybeReadWhatsAppNotificationAloud(notification, title, text)

        if (!GlassesNotifications.forwarding.value || GlassesBridge.display.profile == null) return

        // Resolve a human-readable app name
        val appName = resolveAppName(packageName)

        Log.i(TAG, "Forwarding a notification: title_chars=${title.length} text_chars=${text.length}")

        scope.launch {
            try {
                // Native notification cards where the glasses have them (MemoMind service 0x05),
                // otherwise the same "app: title" text as before.
                val result = GlassesBridge.showNotification(appName, title, text, packageName)
                if (result.isFailure) {
                    Log.w(TAG, "Failed to forward notification: ${result.exceptionOrNull()?.message}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error forwarding notification", e)
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = this
        scanActiveRideNotifications()
    }

    override fun onListenerDisconnected() {
        if (connected === this) connected = null
        super.onListenerDisconnected()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // No-op — we don't track removal
    }

    private fun maybeReadWhatsAppNotificationAloud(
        notification: StatusBarNotification,
        title: String,
        text: String,
    ) {
        if (!AutomationPrefs.isLocalAgentAutomationEnabled(applicationContext)) return
        if (!LocalAgentPrefs.isWhatsAppNotificationReadAloudEnabled(applicationContext)) return
        if (notification.packageName !in WHATSAPP_PACKAGES) return
        if (notification.isOngoing || text.isBlank()) return
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked == true) return

        val now = System.currentTimeMillis()
        val fingerprint = "${notification.key}|$title|$text"
        if (fingerprint == lastReadAloudFingerprint && now - lastReadAloudAtMs < DUPLICATE_WINDOW_MS) return
        lastReadAloudFingerprint = fingerprint
        lastReadAloudAtMs = now

        LocalAgentNotificationSpeaker.speak(
            applicationContext,
            "WhatsApp message from $title. $text",
        )
    }

    private fun resolveAppName(packageName: String): String {
        return try {
            val pm = applicationContext.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            packageName.substringAfterLast('.')
        }
    }
}
