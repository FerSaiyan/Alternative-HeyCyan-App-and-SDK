package com.fersaiyan.cyanbridge.hil

import android.app.AlarmManager
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.plugins.errandbrain.ErrandBrainPreferences
import com.fersaiyan.cyanbridge.plugins.errandbrain.RemindMeCalendar
import com.fersaiyan.cyanbridge.plugins.errandbrain.RemindMeSpoken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Remind Me's hand-offs on a device or emulator, with CyanBridge in the background: an alarm and a timer to the
 * Clock app (needs "Display over other apps"), a timed reminder to a calendar. The spoken alarms are parsed at a fixed
 * "now" (01:37 today, the case that once became a reminder), so the outcome does not depend on the time of day.
 *   adb shell am instrument -w -e class com.fersaiyan.cyanbridge.hil.RemindMeHandOffTest <pkg>.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class RemindMeHandOffTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext

    private fun shell(cmd: String): String =
        instrumentation.uiAutomation.executeShellCommand(cmd).use { pfd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().readText()
        }

    @Test fun alarmReachesTheClockAppFromTheBackground() {
        shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        shell("input keyevent KEYCODE_HOME")
        Thread.sleep(1_500)
        val outcome = RemindMeSpoken.run(context, "Alarm tomorrow 6 AM.", smallHours())
        Log.i(TAG, "alarm outcome=$outcome")
        assertEquals(RemindMeSpoken.Outcome.AlarmSet("06:00", needsTap = false), outcome)
        // The Clock app schedules it as the system's next alarm clock.
        var next: AlarmManager.AlarmClockInfo? = null
        repeat(20) {
            next = (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).nextAlarmClock
            if (next != null) return@repeat
            Thread.sleep(500)
        }
        val at = Instant.ofEpochMilli(next!!.triggerTime).atZone(ZoneId.systemDefault())
        val owner = next!!.showIntent?.creatorPackage
        Log.i(TAG, "next alarm clock $at from $owner")
        // Another app's earlier alarm clock (Tasker in some images) hides the Clock app's: nothing to compare then.
        org.junit.Assume.assumeTrue("next alarm clock belongs to $owner", owner == null || "clock" in owner)
        assertEquals(6, at.hour)
        assertEquals(0, at.minute)
    }

    @Test fun timerReachesTheClockApp() {
        shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        shell("input keyevent KEYCODE_HOME")
        Thread.sleep(1_500)
        val outcome = RemindMeSpoken.run(context, "15-minute timer.")
        Log.i(TAG, "timer outcome=$outcome")
        assertEquals(RemindMeSpoken.Outcome.TimerSet(15, needsTap = false), outcome)
    }

    @Test fun withoutOverlayPermissionTheUserIsAskedToTap() {
        shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW deny")
        try {
            shell("input keyevent KEYCODE_HOME")
            Thread.sleep(1_500)
            val outcome = RemindMeSpoken.run(context, "Alarm tomorrow 7 AM.", smallHours())
            Log.i(TAG, "no-overlay outcome=$outcome")
            assertEquals(RemindMeSpoken.Outcome.AlarmSet("07:00", needsTap = true), outcome)
        } finally {
            shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        }
    }

    @Test fun reminderBecomesACalendarEvent() {
        shell("pm grant ${context.packageName} android.permission.READ_CALENDAR")
        shell("pm grant ${context.packageName} android.permission.WRITE_CALENDAR")
        val calendarId = RemindMeCalendar.writableCalendars(context).firstOrNull()?.id ?: localCalendar()
        ErrandBrainPreferences.setReminderCalendar(context, calendarId)
        try {
            val outcome = RemindMeSpoken.run(context, "Dentist on Tuesday at 3 pm")
            Log.i(TAG, "calendar outcome=$outcome")
            assertTrue(outcome is RemindMeSpoken.Outcome.ReminderSet && outcome.inCalendar)
            val found = context.contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART),
                "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events.TITLE} = ?",
                arrayOf(calendarId.toString(), "Dentist"),
                null,
            )!!.use { c -> generateSequence { if (c.moveToNext()) c.getLong(1) else null }.toList() }
            assertTrue("no Dentist event", found.isNotEmpty())
            val at = Instant.ofEpochMilli(found.last()).atZone(ZoneId.systemDefault())
            assertEquals(java.time.DayOfWeek.TUESDAY, at.dayOfWeek)
            assertEquals(15, at.hour)
        } finally {
            ErrandBrainPreferences.setReminderCalendar(context, null)
        }
    }

    /** 01:37 today: "tomorrow 6 AM" then means this coming morning, a Clock alarm under 24 h away. */
    private fun smallHours(): ZonedDateTime = ZonedDateTime.now().withHour(1).withMinute(37).withSecond(0).withNano(0)

    /** A local calendar for a phone with no account (emulators). */
    private fun localCalendar(): Long {
        val uri = CalendarContract.Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, "remind-me-test")
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            .build()
        val values = ContentValues().apply {
            put(CalendarContract.Calendars.ACCOUNT_NAME, "remind-me-test")
            put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(CalendarContract.Calendars.NAME, "Remind Me test")
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, "Remind Me test")
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER)
            put(CalendarContract.Calendars.OWNER_ACCOUNT, "remind-me-test")
            put(CalendarContract.Calendars.VISIBLE, 1)
            put(CalendarContract.Calendars.SYNC_EVENTS, 1)
        }
        return context.contentResolver.insert(uri, values)!!.lastPathSegment!!.toLong()
    }

    private companion object { const val TAG = "RemindMeHandOffTest" }
}
