package com.fersaiyan.cyanbridge.glasses

/**
 * Whether the glasses foreground service may be started now (pure; GlassesConnectionService feeds it).
 *
 * Android 12+ refuses `startForegroundService` from the background (ForegroundServiceStartNotAllowedException)
 * except in listed cases. The ones this app can meet when glasses connect:
 * - an activity of the app is visible;
 * - the user exempted the app from battery optimization (the app's battery guide asks for it);
 * - before Android 12 there is no such rule.
 * A CompanionDeviceManager association would be another exemption, but the app has none (it pairs through each
 * vendor's SDK), so it is not checked. Anything else is not attempted: the service would be refused, and the app
 * keeps today's behaviour (the model is unloaded when Android trims the background process). The start is retried
 * when the app comes to the front while glasses are still connected.
 */
object GlassesServiceStartPolicy {
    enum class Allowed { BEFORE_ANDROID_12, APP_VISIBLE, BATTERY_OPTIMIZATION_EXEMPT }

    /** Why a start is allowed now, or null when Android would refuse it. */
    fun allowed(sdkInt: Int, appVisible: Boolean, batteryOptimizationIgnored: Boolean): Allowed? = when {
        sdkInt < ANDROID_12 -> Allowed.BEFORE_ANDROID_12
        appVisible -> Allowed.APP_VISIBLE
        batteryOptimizationIgnored -> Allowed.BATTERY_OPTIMIZATION_EXEMPT
        else -> null
    }

    /** Whether the service should run: the setting is on and a connected family has no connection service of its own. */
    fun wanted(settingOn: Boolean, links: GlassesLinks.Snapshot): Boolean = settingOn && links.needsConnectionService

    private const val ANDROID_12 = 31
}
