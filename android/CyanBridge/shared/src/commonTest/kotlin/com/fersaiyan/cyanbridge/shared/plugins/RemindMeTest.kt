package com.fersaiyan.cyanbridge.shared.plugins

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A UTC clock: day 0 of the epoch was a Thursday. */
private class UtcClock(override var nowMs: Long) : RemindMeClock {
    override fun dayOfWeek(ms: Long): Int = (((ms / DAY) + 3) % 7 + 1).toInt()

    override fun atLocal(ms: Long, plusDays: Int, hour: Int, minute: Int): Long =
        (ms / DAY + plusDays) * DAY + hour * HOUR + minute * MINUTE

    companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
    }
}

class RemindMeTest {
    // A Monday, 10:30 UTC.
    private val monday = 20_430L * UtcClock.DAY + 10 * UtcClock.HOUR + 30 * UtcClock.MINUTE
    private val clock = UtcClock(monday)

    @Test
    fun theClockIsMonday() = assertEquals(1, clock.dayOfWeek(monday))

    @Test
    fun relativeTimesBecomeReminders() {
        val parsed = RemindMeSpoken.parse("Call Ana in 1 hour.", clock)
        assertEquals(RemindMeSpoken.Kind.REMINDER, parsed.kind)
        assertEquals(RemindMeWhen.When.After(UtcClock.HOUR), parsed.`when`)
        assertEquals("Call Ana", parsed.title)
    }

    @Test
    fun clockTimesAndDays() {
        val alarm = RemindMeSpoken.parse("Alarm tomorrow 6 AM.", clock)
        assertEquals(RemindMeSpoken.Kind.ALARM, alarm.kind)
        assertEquals(RemindMeWhen.When.At(clock.atLocal(monday, 1, 6, 0), dayGiven = true), alarm.`when`)

        // A bare clock time already past today is tomorrow's.
        val bare = RemindMeSpoken.parse("Take the pills at 9 AM", clock)
        assertEquals(RemindMeWhen.When.At(clock.atLocal(monday, 1, 9, 0), dayGiven = false), bare.`when`)
        assertEquals("Take the pills", bare.title)

        val later = RemindMeSpoken.parse("Dentist at 6:15 pm", clock)
        assertEquals(RemindMeWhen.When.At(clock.atLocal(monday, 0, 18, 15), dayGiven = false), later.`when`)

        // Monday itself, already past: next week.
        val weekday = RemindMeSpoken.parse("Reminder monday 9 am: Gym", clock)
        assertEquals(RemindMeWhen.When.At(clock.atLocal(monday, 7, 9, 0), dayGiven = true), weekday.`when`)
        val wednesday = RemindMeSpoken.parse("Pay the rent wednesday 3 PM", clock)
        assertEquals(RemindMeWhen.When.At(clock.atLocal(monday, 2, 15, 0), dayGiven = true), wednesday.`when`)
    }

    @Test
    fun tomorrowInTheSmallHoursIsTheComingMorning() {
        val night = 20_430L * UtcClock.DAY + 1 * UtcClock.HOUR + 37 * UtcClock.MINUTE
        val small = UtcClock(night)
        assertEquals(RemindMeWhen.When.At(small.atLocal(night, 0, 6, 0), dayGiven = true), RemindMeWhen.find("tomorrow 6 AM", small).`when`)
        // Already past tonight: the next day.
        assertEquals(RemindMeWhen.When.At(small.atLocal(night, 1, 1, 0), dayGiven = true), RemindMeWhen.find("tomorrow 1 AM", small).`when`)
        // From 05:00 on, the next calendar day.
        val five = 20_430L * UtcClock.DAY + 5 * UtcClock.HOUR
        assertEquals(
            RemindMeWhen.When.At(small.atLocal(five, 1, 6, 0), dayGiven = true),
            RemindMeWhen.find("tomorrow 6 AM", UtcClock(five)).`when`,
        )
    }

    @Test
    fun todosAndOtherLanguages() {
        val todo = RemindMeSpoken.parse("Remind me to buy bread", clock)
        assertEquals(RemindMeSpoken.Kind.TODO, todo.kind)
        assertNull(todo.`when`)
        assertEquals("Buy bread", todo.title)

        val portuguese = RemindMeSpoken.parse("Ligar para a Ana em 20 minutos", clock)
        assertEquals(RemindMeSpoken.Kind.REMINDER, portuguese.kind)
        assertEquals(RemindMeWhen.When.At(monday + 20 * UtcClock.MINUTE, dayGiven = true), portuguese.`when`)
        assertEquals("Ligar para a Ana", portuguese.title)

        val timer = RemindMeSpoken.parse("Timer 10 minutes", clock)
        assertEquals(RemindMeSpoken.Kind.TIMER, timer.kind)
        assertEquals(RemindMeWhen.When.After(10 * UtcClock.MINUTE), timer.`when`)
    }

    private class Alarms : RemindMeAlarms {
        val scheduled = mutableListOf<RemindMeReminder>()
        val cancelled = mutableListOf<String>()
        override fun schedule(reminder: RemindMeReminder) { scheduled += reminder }
        override fun cancel(reminder: RemindMeReminder) { cancelled += reminder.id }
    }

    /** In memory, with Android's defaults (reminders on, 200 entries, medium priority, personal). */
    private class MemoryStorage(override val remindersEnabled: Boolean = true) : RemindMeStorage {
        override var tasksJson = "[]"
        override var remindersJson = "[]"
        override val maxHistory = 200
        override val defaultPriority = "medium"
        override val defaultCategory = "personal"
    }

    private fun list(alarms: RemindMeAlarms, storage: RemindMeStorage = MemoryStorage()): RemindMeList {
        var next = 0
        return RemindMeList(storage, clock, alarms) { "id${next++}" }
    }

    @Test
    fun spokenPayloadsFillTheListAndAlarmsBecomeSpokenReminders() {
        val alarms = Alarms()
        val list = list(alarms)
        assertEquals(RemindMeOutcome.TaskAdded("Buy bread"), list.addSpoken("Remind me to buy bread"))
        val alarm = list.addSpoken("Alarm tomorrow 6 AM.")
        assertIs<RemindMeOutcome.ReminderSet>(alarm)
        assertEquals("Alarm", alarm.title)
        assertEquals(clock.atLocal(monday, 1, 6, 0), alarm.atMs)
        val timer = list.addSpoken("Timer 10 minutes")
        assertEquals(RemindMeOutcome.ReminderSet("Timer", monday + 10 * UtcClock.MINUTE), timer)
        assertEquals(RemindMeOutcome.NothingToDo, list.addSpoken("Timer at 6 PM"))
        // Already past: on the list, instead of ringing at once.
        assertEquals(RemindMeOutcome.TaskAdded("Buy milk"), list.addSpoken("Buy milk today 12:01 AM"))

        assertEquals(listOf("Buy bread", "Buy milk"), list.tasks().map { it.title })
        assertEquals(listOf("Alarm", "Timer"), list.reminders().map { it.title })
        assertEquals(2, alarms.scheduled.size)
    }

    @Test
    fun dueRemindersAreTakenOnce() {
        val alarms = Alarms()
        val list = list(alarms)
        list.addReminder("Soon", monday + UtcClock.MINUTE)
        list.addReminder("Later", monday + UtcClock.HOUR)
        assertTrue(list.takeDue(monday).isEmpty())
        assertEquals(listOf("Soon"), list.takeDue(monday + 2 * UtcClock.MINUTE).map { it.title })
        assertTrue(list.takeDue(monday + 2 * UtcClock.MINUTE).isEmpty())
        list.deleteReminder(list.reminders().first { it.title == "Later" }.id)
        assertEquals(listOf("id1"), alarms.cancelled)
    }

    @Test
    fun remindersOffMakesTimedPayloadsTasks() {
        val alarms = Alarms()
        val list = list(alarms, MemoryStorage(remindersEnabled = false))
        assertEquals(RemindMeOutcome.TaskAdded("Call Ana"), list.addSpoken("Call Ana in 1 hour"))
        assertTrue(alarms.scheduled.isEmpty())
    }
}
