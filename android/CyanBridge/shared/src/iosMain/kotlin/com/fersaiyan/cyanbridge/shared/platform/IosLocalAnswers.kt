package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.assistant.ClockReading
import com.fersaiyan.cyanbridge.shared.assistant.DeviceLocalAnswers
import com.fersaiyan.cyanbridge.shared.assistant.DeviceLocation
import com.fersaiyan.cyanbridge.shared.assistant.LocalAnswerTexts
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutBook
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutStorage
import com.fersaiyan.cyanbridge.shared.assistant.WeatherAnswers
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.weather.MetNorwayClient
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreLocation.CLAuthorizationStatus
import platform.CoreLocation.CLLocation
import platform.CoreLocation.CLLocationManager
import platform.CoreLocation.CLLocationManagerDelegateProtocol
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedAlways
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedWhenInUse
import platform.CoreLocation.kCLAuthorizationStatusDenied
import platform.CoreLocation.kCLAuthorizationStatusNotDetermined
import platform.CoreLocation.kCLAuthorizationStatusRestricted
import platform.CoreLocation.kCLLocationAccuracyKilometer
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarIdentifierGregorian
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSCalendarUnitHour
import platform.Foundation.NSCalendarUnitMinute
import platform.Foundation.NSCalendarUnitMonth
import platform.Foundation.NSCalendarUnitWeekday
import platform.Foundation.NSCalendarUnitYear
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSTimeZone
import platform.Foundation.localTimeZone
import platform.Foundation.timeIntervalSinceNow
import platform.darwin.NSObject
import kotlin.math.roundToLong

/**
 * The questions the iPhone answers itself on the glasses (time, date, notifications, weather) and the voice shortcuts,
 * shared by the transcript path (GlassesAssistant) and the Pro audio path (IosSpokenQuestions).
 */
internal object IosLocalAnswers {
    private fun log(line: String) = PlatformLogger.i(ASSISTANT_TAG, line)

    private val weatherClient by lazy { MetNorwayClient(PlatformHttpTransport(), ::platformCurrentTimeMillis, ::log) }

    val answers: DeviceLocalAnswers by lazy {
        DeviceLocalAnswers(
            languageTag = ::platformLanguageTag,
            clock = ::clockReading,
            weather = WeatherAnswers(
                client = weatherClient,
                locate = {
                    IosLocation.locate(onPermissionPrompt = {
                        IosChatPlatform.enqueueSpeech(LocalAnswerTexts(platformLanguageTag()).allowLocationPrompt)
                    })
                },
                clockMillis = ::platformCurrentTimeMillis,
                utcOffsetSeconds = { platformUtcOffsetMinutes(it) * 60 },
                log = ::log,
            ),
        )
    }

    /** The voice shortcuts, kept in AssistantPrefs.VoiceShortcuts. */
    val shortcuts: VoiceShortcutBook by lazy {
        VoiceShortcutBook(
            storage = object : VoiceShortcutStorage {
                override fun load(): String? = AssistantPrefs.VoiceShortcuts.list.get()

                override fun save(json: String?) = AssistantPrefs.VoiceShortcuts.list.set(json)
            },
            log = ::log,
        )
    }

    /** The phone clock (Gregorian, local time zone) [dayOffset] days from now. */
    fun clockReading(dayOffset: Int): ClockReading {
        val calendar = NSCalendar(calendarIdentifier = NSCalendarIdentifierGregorian)
        calendar.timeZone = NSTimeZone.localTimeZone
        val now = NSDate()
        val date = if (dayOffset == 0) now else calendar.dateByAddingUnit(NSCalendarUnitDay, dayOffset.toLong(), now, 0u) ?: now
        val units = NSCalendarUnitYear or NSCalendarUnitMonth or NSCalendarUnitDay or NSCalendarUnitWeekday or
            NSCalendarUnitHour or NSCalendarUnitMinute
        val parts = calendar.components(units, fromDate = date)
        // NSCalendar: 1 = Sunday … 7 = Saturday; ClockReading: 1 = Monday … 7 = Sunday.
        val weekday = ((parts.weekday.toInt() + 5) % 7) + 1
        return ClockReading(
            year = parts.year.toInt(),
            month = parts.month.toInt(),
            day = parts.day.toInt(),
            weekday = weekday,
            hour = parts.hour.toInt(),
            minute = parts.minute.toInt(),
        )
    }
}

/**
 * The iPhone's location for the weather, one shot, with when-in-use permission asked only the first time the user asks
 * about the weather (never at launch):
 * - not asked yet, app in front: iOS's permission prompt (the glasses say "allow location on the iPhone"); up to 30 s;
 * - not asked yet, app in the background: iOS cannot ask, so the answer says to open the app ([DeviceLocation.NeedsApp]);
 * - denied or restricted (also Location Services off): [DeviceLocation.Denied], the answer says where to turn it on;
 * - allowed: a location under 10 min old as is; in front a fresh `requestLocation()` (6 s at most); otherwise
 *   (background, timeout) the last known location of the manager, then the last one saved here (2 decimals).
 * Kilometre accuracy is enough for a forecast and comes fast.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosLocation {
    private const val FRESH_MS = 10 * 60_000L
    private const val REQUEST_TIMEOUT_MS = 6_000L
    private const val PERMISSION_TIMEOUT_MS = 30_000L
    private const val POLL_MS = 250L

    private val waiters = mutableListOf<CompletableDeferred<CLLocation?>>()

    private val delegate = object : NSObject(), CLLocationManagerDelegateProtocol {
        override fun locationManager(manager: CLLocationManager, didUpdateLocations: List<*>) {
            val location = didUpdateLocations.lastOrNull() as? CLLocation
            waiters.toList().forEach { it.complete(location) }
        }

        override fun locationManager(manager: CLLocationManager, didFailWithError: NSError) {
            PlatformLogger.w(ASSISTANT_TAG, "Location: requestLocation failed (code ${didFailWithError.code})")
            waiters.toList().forEach { it.complete(null) }
        }
    }

    /** Created on first use (main thread, like the assistant). */
    private val manager: CLLocationManager by lazy {
        CLLocationManager().apply {
            desiredAccuracy = kCLLocationAccuracyKilometer
            delegate = this@IosLocation.delegate
        }
    }

    suspend fun locate(onPermissionPrompt: () -> Unit): DeviceLocation {
        var status = manager.authorizationStatus
        val background = IosBackgroundExecution.isInBackground
        PlatformLogger.i(ASSISTANT_TAG, "Location: permission ${statusName(status)} (${IosBackgroundExecution.describe()})")
        if (status == kCLAuthorizationStatusNotDetermined) {
            if (background) return DeviceLocation.NeedsApp
            onPermissionPrompt()
            manager.requestWhenInUseAuthorization()
            status = withTimeoutOrNull(PERMISSION_TIMEOUT_MS) {
                while (manager.authorizationStatus == kCLAuthorizationStatusNotDetermined) delay(POLL_MS)
                manager.authorizationStatus
            } ?: manager.authorizationStatus
            PlatformLogger.i(ASSISTANT_TAG, "Location: permission is now ${statusName(status)}")
        }
        when (status) {
            kCLAuthorizationStatusAuthorizedWhenInUse, kCLAuthorizationStatusAuthorizedAlways -> Unit
            kCLAuthorizationStatusNotDetermined -> return DeviceLocation.NeedsApp
            else -> return DeviceLocation.Denied
        }
        manager.location?.let { last ->
            val age = ageMs(last)
            if (age < FRESH_MS) return fix(last, "last known").also { save(it) }
        }
        if (!IosBackgroundExecution.isInBackground) {
            val fresh = withTimeoutOrNull(REQUEST_TIMEOUT_MS) { requestOnce() }
            if (fresh != null) return fix(fresh, "fresh").also { save(it) }
            PlatformLogger.w(ASSISTANT_TAG, "Location: no fresh fix within ${REQUEST_TIMEOUT_MS / 1000} s")
        }
        manager.location?.let { return fix(it, "last known") }
        return saved() ?: DeviceLocation.Unavailable
    }

    private suspend fun requestOnce(): CLLocation? {
        val waiter = CompletableDeferred<CLLocation?>()
        waiters += waiter
        return try {
            manager.requestLocation()
            waiter.await()
        } finally {
            waiters.remove(waiter)
        }
    }

    private fun ageMs(location: CLLocation): Long = (-location.timestamp.timeIntervalSinceNow * 1000).toLong().coerceAtLeast(0L)

    private fun fix(location: CLLocation, source: String): DeviceLocation.Fix {
        val (latitude, longitude) = location.coordinate.useContents { latitude to longitude }
        return DeviceLocation.Fix(latitude, longitude, ageMs(location), source)
    }

    /** Only 2 decimals (about 1 km) are kept, for a question asked with the phone locked. */
    private fun save(fix: DeviceLocation.Fix) {
        val lat = (fix.latitude * 100).roundToLong() / 100.0
        val lon = (fix.longitude * 100).roundToLong() / 100.0
        AssistantPrefs.Weather.lastLocation.set("$lat,$lon,${platformCurrentTimeMillis() - fix.ageMs}")
    }

    private fun saved(): DeviceLocation.Fix? {
        val parts = AssistantPrefs.Weather.lastLocation.get()?.split(',') ?: return null
        val lat = parts.getOrNull(0)?.toDoubleOrNull() ?: return null
        val lon = parts.getOrNull(1)?.toDoubleOrNull() ?: return null
        val at = parts.getOrNull(2)?.toLongOrNull() ?: return null
        return DeviceLocation.Fix(lat, lon, (platformCurrentTimeMillis() - at).coerceAtLeast(0L), "saved")
    }

    private fun statusName(status: CLAuthorizationStatus): String = when (status) {
        kCLAuthorizationStatusNotDetermined -> "not asked"
        kCLAuthorizationStatusRestricted -> "restricted"
        kCLAuthorizationStatusDenied -> "denied (or Location Services off)"
        kCLAuthorizationStatusAuthorizedAlways -> "always"
        kCLAuthorizationStatusAuthorizedWhenInUse -> "when in use"
        else -> "unknown ($status)"
    }
}
