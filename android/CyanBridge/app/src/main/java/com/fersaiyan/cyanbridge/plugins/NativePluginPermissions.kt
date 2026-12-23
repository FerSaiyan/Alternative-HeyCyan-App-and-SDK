package com.fersaiyan.cyanbridge.plugins

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.plugins.errandbrain.ErrandBrainReminderScheduler
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidPreferences
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidRideAccess
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.ui.glasses.TransportPermissionDialog
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.fersaiyan.cyanbridge.ui.findFragmentActivity
import com.hjq.permissions.OnPermissionCallback
import com.hjq.permissions.XXPermissions

/**
 * What each native plugin needs, asked where the user switches it on or starts it from the screen (owner, 2026-12-22).
 * A start by voice cannot show a prompt, so everything must be settled by then.
 * - Needed ([needs]): without it the plugin stays off. Only the Wi-Fi permission of Walking Aid's live video can be
 *   declined: it then uses photos.
 * - Optional ([offerOptional]): the ride app notifications for Walking Aid and exact alarms for Remind Me, each a popup
 *   with "Not now", then a system settings page.
 */
internal object NativePluginPermissions {
    enum class Need { BLUETOOTH, NOTIFICATIONS, MICROPHONE, NEARBY_WIFI }

    /** [glassesVideo]: Walking Aid is set to a live video source that comes over the glasses' own Wi-Fi. */
    fun needs(pluginId: String, glassesVideo: Boolean = false): Set<Need> = when (pluginId) {
        NativePluginIds.WALKING_AID ->
            setOfNotNull(Need.BLUETOOTH, Need.NOTIFICATIONS, Need.NEARBY_WIFI.takeIf { glassesVideo })
        NativePluginIds.AUTO_AUDIO -> setOf(Need.BLUETOOTH, Need.NOTIFICATIONS, Need.MICROPHONE)
        NativePluginIds.LIVE_CAPTION_RELAY, NativePluginIds.HANDS_FREE_TRANSLATOR, NativePluginIds.MEETING_SPARK_NOTES ->
            setOf(Need.NOTIFICATIONS, Need.MICROPHONE)
        // Reminders are notifications: without the permission Android drops them silently.
        NativePluginIds.ERRAND_BRAIN -> setOf(Need.NOTIFICATIONS)
        NativePluginIds.VISUAL_DIARY -> setOf(Need.BLUETOOTH, Need.NOTIFICATIONS)
        else -> emptySet()
    }

    /** The Android permissions behind [need] on Android [sdk]. */
    fun androidPermissions(need: Need, sdk: Int = Build.VERSION.SDK_INT): List<String> = when (need) {
        Need.BLUETOOTH -> if (sdk >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        Need.NOTIFICATIONS ->
            if (sdk >= Build.VERSION_CODES.TIRAMISU) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        Need.MICROPHONE -> listOf(Manifest.permission.RECORD_AUDIO)
        Need.NEARBY_WIFI -> listOf(
            if (sdk >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION,
        )
    }

    private fun missing(context: Context, need: Need): List<String> = androidPermissions(need).filter {
        ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
    }

    /**
     * Asks for what [pluginId] still needs, then runs [onReady]; at once when nothing is missing. Declined: a short
     * message (and the app's permission page when Android no longer asks), and [onReady] does not run.
     */
    fun ensure(activity: FragmentActivity, pluginId: String, onReady: () -> Unit) {
        val missing = needs(pluginId, usesGlassesVideo(activity)).filter { missing(activity, it).isNotEmpty() }
        if (missing.isEmpty()) {
            onReady()
            return
        }
        val request = { request(activity, pluginId, missing.flatMap { missing(activity, it) }.distinct(), onReady) }
        if (Need.NEARBY_WIFI !in missing) {
            request()
            return
        }
        // "Nearby devices" (Location on older Android) says nothing about glasses video: explain it first.
        ExpressiveDialogs.show(activity) { close ->
            TransportPermissionDialog(
                feature = activity.getString(nameRes(pluginId)),
                onGrant = { close(); request() },
                // Photos work without it: Walking Aid goes on with those.
                onDismiss = {
                    close()
                    request(activity, pluginId, (missing - Need.NEARBY_WIFI).flatMap { missing(activity, it) }.distinct(), onReady)
                },
            )
        }
    }

    private fun request(activity: FragmentActivity, pluginId: String, permissions: List<String>, onReady: () -> Unit) {
        if (permissions.isEmpty()) {
            onReady()
            return
        }
        XXPermissions.with(activity).permission(permissions).request(object : OnPermissionCallback {
            override fun onGranted(permissions: MutableList<String>, all: Boolean) {
                if (all) onReady()
            }

            override fun onDenied(permissions: MutableList<String>, never: Boolean) {
                val needed = needs(pluginId).any { missing(activity, it).isNotEmpty() }
                if (!needed) {
                    onReady()
                    return
                }
                val name = activity.getString(nameRes(pluginId))
                Toast.makeText(activity, activity.getString(R.string.plugin_permission_declined, name), Toast.LENGTH_LONG).show()
                if (never) XXPermissions.startPermissionActivity(activity, permissions)
            }
        })
    }

    /**
     * A plugin's switch in Plugins or on its settings screen: on asks for its permissions, [apply]s, then offers the
     * optional access; off applies at once.
     */
    fun onSwitch(context: Context, pluginId: String, enabled: Boolean, apply: (Boolean) -> Unit) {
        val activity = context.findFragmentActivity()
        if (!enabled || activity == null) {
            apply(enabled)
            return
        }
        ensure(activity, pluginId) {
            apply(true)
            offerOptional(activity, pluginId)
        }
    }

    /** The popup for access [pluginId] works without, when it is not allowed yet. [then] runs once it was answered. */
    fun offerOptional(activity: FragmentActivity, pluginId: String, then: () -> Unit = {}) {
        when {
            pluginId == NativePluginIds.WALKING_AID && WalkingAidRideAccess.canOffer(activity) -> {
                WalkingAidPreferences.setRideAccessAsked(activity)
                offer(
                    activity, R.string.walking_aid_ride_access_title, R.string.walking_aid_ride_access_message,
                    open = { WalkingAidRideAccess.open(activity) }, then = then,
                )
            }
            pluginId == NativePluginIds.ERRAND_BRAIN && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                !ErrandBrainReminderScheduler.canRingExactly(activity) -> offer(
                activity, R.string.plugin_remind_me_exact_label, R.string.plugin_remind_me_exact_off,
                open = {
                    runCatching {
                        activity.startActivity(
                            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${activity.packageName}")),
                        )
                    }.isSuccess
                },
                then = then,
            )
            else -> then()
        }
    }

    /** [open] shows a system page and returns whether it could; [then] waits until the user is back. */
    private fun offer(activity: FragmentActivity, @StringRes title: Int, @StringRes message: Int, open: () -> Boolean, then: () -> Unit) {
        var allowed = false
        ExpressiveDialogs.alert(
            activity = activity,
            title = activity.getString(title),
            message = activity.getString(message),
            confirm = ExpressiveDialogs.Action(activity.getString(R.string.walking_aid_ride_access_allow)) {
                allowed = true
                runOnReturn(activity, then)
                if (!open()) then()
            },
            dismiss = ExpressiveDialogs.Action(activity.getString(R.string.walking_aid_ride_access_later)) {
                allowed = true
                then()
            },
            // Closed with Back or a tap outside: the same as "Not now".
            onDismiss = { activity.window.decorView.post { if (!allowed) then() } },
        ) ?: then()
    }

    private fun runOnReturn(activity: FragmentActivity, action: () -> Unit) {
        activity.lifecycle.addObserver(object : LifecycleEventObserver {
            private var left = false

            override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
                if (event == Lifecycle.Event.ON_PAUSE) left = true
                if (event != Lifecycle.Event.ON_RESUME || !left) return
                source.lifecycle.removeObserver(this)
                action()
            }
        })
    }

    private fun usesGlassesVideo(context: Context): Boolean = WalkingAidPreferences.wantedVideoMode(context).overGlassesWifi

    @StringRes
    private fun nameRes(pluginId: String): Int = when (pluginId) {
        NativePluginIds.WALKING_AID -> R.string.plugin_voice_name_walk
        NativePluginIds.LIVE_CAPTION_RELAY -> R.string.plugin_voice_name_captions
        NativePluginIds.HANDS_FREE_TRANSLATOR -> R.string.plugin_voice_name_translate
        NativePluginIds.MEETING_SPARK_NOTES -> R.string.plugin_voice_name_notes
        NativePluginIds.ERRAND_BRAIN -> R.string.plugin_voice_name_errand
        NativePluginIds.AUTO_AUDIO -> R.string.compose_plugin_name_auto_audio
        NativePluginIds.VISUAL_DIARY -> R.string.compose_plugin_name_visual_diary
        else -> R.string.app_name
    }
}
