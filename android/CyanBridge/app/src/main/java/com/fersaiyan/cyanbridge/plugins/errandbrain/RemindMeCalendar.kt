package com.fersaiyan.cyanbridge.plugins.errandbrain

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.TimeZone

/** Remind Me's reminders as events in one of the user's calendars, with an alert at the start (the calendar app rings it). */
internal object RemindMeCalendar {
    private const val TAG = "RemindMeCalendar"
    private const val EVENT_MINUTES = 15L

    data class Calendar(val id: Long, val name: String, val account: String)

    fun hasPermission(context: Context): Boolean =
        listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR).all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

    /** Visible calendars the user can add events to. */
    fun writableCalendars(context: Context): List<Calendar> {
        if (!hasPermission(context)) return emptyList()
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME,
        )
        val selection = "${CalendarContract.Calendars.VISIBLE} = 1 AND ${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?"
        val args = arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString())
        return runCatching {
            context.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, projection, selection, args, null)?.use { c ->
                buildList { while (c.moveToNext()) add(Calendar(c.getLong(0), c.getString(1).orEmpty(), c.getString(2).orEmpty())) }
            }.orEmpty()
        }.onFailure { Log.w(TAG, "Calendars not readable", it) }.getOrDefault(emptyList())
    }

    /** Adds the event with an alert at its start; false when it could not be added. */
    fun addReminder(context: Context, calendarId: Long, title: String, atMs: Long): Boolean = runCatching {
        if (!hasPermission(context)) return false
        val event = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, atMs)
            put(CalendarContract.Events.DTEND, atMs + EVENT_MINUTES * 60_000L)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            put(CalendarContract.Events.HAS_ALARM, 1)
        }
        val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, event) ?: return false
        val eventId = uri.lastPathSegment?.toLongOrNull() ?: return false
        context.contentResolver.insert(
            CalendarContract.Reminders.CONTENT_URI,
            ContentValues().apply {
                put(CalendarContract.Reminders.EVENT_ID, eventId)
                put(CalendarContract.Reminders.MINUTES, 0)
                put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
            },
        )
        true
    }.onFailure { Log.w(TAG, "Event not added", it) }.getOrDefault(false)
}
