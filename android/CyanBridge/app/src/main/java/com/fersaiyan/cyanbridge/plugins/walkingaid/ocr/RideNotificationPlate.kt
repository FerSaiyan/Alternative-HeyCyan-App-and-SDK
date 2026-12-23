package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import android.os.SystemClock
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidTestHooks

/**
 * The ride the wearer is waiting for, taken from the ride app's own notification ("Ricardo is arriving in a silver
 * Renault Duster • AYO9034"), so Walking Aid can check cars without being told: the plate is matched by
 * the reader, the car and colour are spoken and the colour ranks cars when several are in view. Read on the phone,
 * kept in memory only (never logged, stored or sent), and forgotten [MAX_AGE_MS] after its notification was last
 * seen (a session checks the showing ones every 15 s). Needs notification access
 * (Walking Aid settings asks for it; NotificationForwarderService delivers the notifications).
 */
object RideNotificationPlate {
    /** Ride-hailing apps whose notifications carry the driver's car (package -> name). */
    val RIDE_APPS = mapOf(
        "com.ubercab" to "Uber",
        "com.ubercab.uberlite" to "Uber",
        "com.taxis99" to "99",
        "br.com.easytaxi" to "99",
        "com.cabify.rider" to "Cabify",
        "sinet.startup.inDriver" to "inDrive",
        "com.indriver" to "inDrive",
        "me.lyft.android" to "Lyft",
        "ee.mtakso.client" to "Bolt",
        "com.didiglobal.passenger" to "DiDi",
    )
    /** Long enough for a dismissed "arriving soon" push; then the ride is over and bus signs are read again. */
    const val MAX_AGE_MS = RideStore.MAX_AGE_MS

    private val store = RideStore(SystemClock::elapsedRealtime)

    /** Called with each newly seen ride (a new plate); a running Walking Aid session announces it. */
    var listener: ((RideDetails) -> Unit)? by store::listener

    fun isRideApp(packageName: String): Boolean = packageName in RIDE_APPS || packageName in WalkingAidTestHooks.extraRidePackages

    fun onNotification(packageName: String, vararg texts: String?) {
        if (!isRideApp(packageName)) return
        val found = RideNotificationParser.parse(RIDE_APPS[packageName] ?: packageName, texts.filterNotNull()) ?: return
        WalkingAidTestHooks.emit("ride", "plate=${found.plate} car=${found.car} color=${found.color} description=${found.description}")
        store.offer(found)
    }

    fun current(): RideDetails? = store.current()

    fun clear() = store.clear()
}
