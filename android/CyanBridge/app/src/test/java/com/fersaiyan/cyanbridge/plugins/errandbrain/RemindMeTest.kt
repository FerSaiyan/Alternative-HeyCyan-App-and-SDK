package com.fersaiyan.cyanbridge.plugins.errandbrain

import android.app.AlarmManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class RemindMeTest {
    private lateinit var context: Context
    private val alarms get() = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        RemindMe.clear(context)
        ErrandBrainPreferences.setReminderEnabled(context, true)
    }

    @Test fun `a task without a time goes to the list`() {
        assertEquals(RemindMe.Added.Task("Pay the electricity bill"), RemindMe.addSpokenTask(context, "pay the electricity bill."))
        assertEquals(listOf("Pay the electricity bill"), RemindMe.tasks(context).map { it.title })
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun `a relative time schedules a reminder, and deleting it cancels the alarm`() {
        val added = RemindMe.addSpokenTask(context, "Call Ana in 1 hour", nowMs = 1_000_000L)
        assertEquals(RemindMe.Added.Reminder("Call Ana", 1_000_000L + 3_600_000L), added)
        val reminder = RemindMe.reminders(context).single()
        assertEquals(1, alarms.scheduledAlarms.size)
        assertEquals(reminder.reminderTime, alarms.scheduledAlarms.single().triggerAtMs)

        RemindMe.deleteReminder(context, reminder.id)
        assertTrue(RemindMe.reminders(context).isEmpty())
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun `with reminders off a timed task is a plain task`() {
        ErrandBrainPreferences.setReminderEnabled(context, false)
        assertEquals(RemindMe.Added.Task("Call Ana in 1 hour"), RemindMe.addSpokenTask(context, "Call Ana in 1 hour"))
    }

    @Test fun `after a reboot pending reminders are scheduled again, overdue ones a moment from now`() {
        RemindMe.addSpokenTask(context, "Call Ana in 1 hour", nowMs = 1_000_000L)
        val due = RemindMe.reminders(context).single().reminderTime
        ErrandBrainReminderScheduler.cancel(context, RemindMe.reminders(context).single())
        assertTrue(alarms.scheduledAlarms.isEmpty())

        RemindMe.rescheduleAll(context, nowMs = due + 60_000L)

        assertEquals(1, alarms.scheduledAlarms.size)
        assertEquals(due + 60_000L + 5_000L, alarms.scheduledAlarms.single().triggerAtMs)
    }

    @Test fun `checking off and deleting tasks persist`() {
        RemindMe.addSpokenTask(context, "Buy milk")
        val task = RemindMe.tasks(context).single()
        RemindMe.setTaskCompleted(context, task.id, true)
        assertTrue(RemindMe.tasks(context).single().isCompleted)
        RemindMe.deleteTask(context, task.id)
        assertTrue(RemindMe.tasks(context).isEmpty())
    }
}
