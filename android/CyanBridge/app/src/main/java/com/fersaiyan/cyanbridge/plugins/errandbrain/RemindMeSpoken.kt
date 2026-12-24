package com.fersaiyan.cyanbridge.plugins.errandbrain

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * What a SMART Remind Me payload asks for, and doing it: "alarm tomorrow 06:00" → the Clock app, "timer 10 minutes" →
 * the Clock app, "reminder tuesday 15:00: Dentist" → the calendar or Remind Me's own alarm, "todo: Bread" → the list.
 * A payload without a kind word ("Call Ana in 1 hour") is a reminder when it names a time, else a to-do.
 */
internal object RemindMeSpoken {
    enum class Kind { ALARM, TIMER, REMINDER, TODO }

    sealed interface Outcome {
        data class AlarmSet(val time: String, val needsTap: Boolean) : Outcome
        data class TimerSet(val minutes: Long, val needsTap: Boolean) : Outcome
        data class ReminderSet(val title: String, val atMs: Long, val inCalendar: Boolean) : Outcome
        data class TaskAdded(val title: String) : Outcome
        data object NothingToDo : Outcome
    }

    private val KIND = Regex("""(?i)^\s*(alarm|timer|reminder|todo|to-do)\b\s*:?\s*""")
    private val KIND_WORDS = Regex("""(?i)\b(?:alarms?|timers?|reminders?|wake me up)\b""")
    // Request words left around the task once the time is out ("remind me to", "set an alarm for", "at", ...).
    private val NOISE = Regex(
        """(?i)^(?:remind me (?:to|about|of)|don't let me forget(?: to)?|add (?:a )?reminder(?: to| for)?|""" +
            """set (?:an? )?(?:alarm|timer|reminder)(?: for)?|set(?: an?)?|about|to|at|on|for|,|:|-)(?:\s+|$)""",
    )

    data class Parsed(val kind: Kind, val `when`: RemindMeWhen.When?, val title: String?)

    /** The bench's remind_parse.py, plus a relative time in the spoken language ("em 20 minutos") as a fallback. */
    fun parse(payload: String, now: ZonedDateTime): Parsed {
        val text = payload.replace(Regex("""\s+"""), " ").trim().trimEnd('.').trim()
        val km = KIND.find(text)
        var kind = when (km?.groupValues?.get(1)?.lowercase()) {
            "alarm" -> Kind.ALARM
            "timer" -> Kind.TIMER
            "reminder" -> Kind.REMINDER
            "todo", "to-do" -> Kind.TODO
            else -> null
        }
        var body = km?.let { text.substring(it.range.last + 1) } ?: text
        val found = if (kind == Kind.TODO) RemindMeWhen.Found(null, null, emptyList()) else RemindMeWhen.find(body, now)
        var whenFound = found.`when`
        val spans = found.spans.toMutableList()
        if (whenFound == null && kind != Kind.TODO && found.dueDay == null) {
            ErrandBrainSpokenTask.reminderOf(body, now.toInstant().toEpochMilli())?.let {
                whenFound = RemindMeWhen.When.At(it.atMs, dayGiven = true)
                body = it.title
                spans.clear()
            }
        }
        if (kind == null) {
            kind = when {
                Regex("""(?i)\balarm\b|\bwake\b""").containsMatchIn(body) -> Kind.ALARM
                Regex("""(?i)\btimer\b""").containsMatchIn(body) -> Kind.TIMER
                whenFound != null -> Kind.REMINDER
                else -> Kind.TODO
            }
            KIND_WORDS.findAll(body).forEach { spans += it.range }
        }
        return Parsed(kind, whenFound, title(body, spans))
    }

    private fun title(body: String, spans: List<IntRange>): String? {
        var text = body
        spans.sortedByDescending { it.first }.forEach { r -> text = text.substring(0, r.first) + " " + text.substring(r.last + 1) }
        text = text.replace(Regex("""\s+"""), " ").trim(' ', '.', ',', ':', ';', '-')
        repeat(3) {
            text = NOISE.replace(text, "").trim(' ', '.', ',', ':', ';', '-')
            text = text.replace(Regex("""(?i)\s+(?:at|on|in|for)$"""), "")
        }
        return ErrandBrainSpokenTask.cleanTitle(text)
    }

    fun run(context: Context, payload: String, now: ZonedDateTime = ZonedDateTime.now()): Outcome {
        val parsed = parse(payload, now)
        val nowMs = now.toInstant().toEpochMilli()
        val label = parsed.title.orEmpty()
        return when (parsed.kind) {
            Kind.TIMER -> when (val w = parsed.`when`) {
                is RemindMeWhen.When.After -> {
                    val result = RemindMeClock.setTimer(context, w.duration.seconds.toInt(), label)
                    if (result == RemindMeClock.Result.NO_CLOCK_APP) reminder(context, label.ifBlank { "Timer" }, nowMs + w.duration.toMillis(), nowMs)
                    else Outcome.TimerSet(w.duration.toMinutes(), needsTap = result == RemindMeClock.Result.NEEDS_TAP)
                }
                else -> Outcome.NothingToDo
            }
            Kind.ALARM -> {
                val atMs = when (val w = parsed.`when`) {
                    is RemindMeWhen.When.At -> w.atMs
                    is RemindMeWhen.When.After -> nowMs + w.duration.toMillis()
                    null -> return Outcome.NothingToDo
                }
                val at = Instant.ofEpochMilli(atMs).atZone(now.zone)
                // A Clock alarm rings at the next occurrence of its time; another day becomes a reminder.
                if (atMs - nowMs > DAY_MS) return reminder(context, label.ifBlank { "Alarm" }, atMs, nowMs)
                val result = RemindMeClock.setAlarm(context, at.hour, at.minute, label)
                if (result == RemindMeClock.Result.NO_CLOCK_APP) reminder(context, label.ifBlank { "Alarm" }, atMs, nowMs)
                else Outcome.AlarmSet("%02d:%02d".format(at.hour, at.minute), needsTap = result == RemindMeClock.Result.NEEDS_TAP)
            }
            Kind.REMINDER, Kind.TODO -> {
                val atMs = when (val w = parsed.`when`) {
                    // A reminder for a time that has passed would ring at once: it goes on the list.
                    is RemindMeWhen.When.At -> w.atMs.takeIf { it > nowMs }
                    is RemindMeWhen.When.After -> nowMs + w.duration.toMillis()
                    null -> null
                }
                val title = parsed.title ?: return Outcome.NothingToDo
                if (atMs != null && ErrandBrainPreferences.isReminderEnabled(context)) reminder(context, title, atMs, nowMs)
                else Outcome.TaskAdded(title).also { RemindMe.addTask(context, title, nowMs) }
            }
        }
    }

    /** A timed reminder: in the chosen calendar when that is set up, else Remind Me's own. */
    private fun reminder(context: Context, title: String, atMs: Long, nowMs: Long): Outcome {
        val calendarId = ErrandBrainPreferences.calendarId(context)
        if (ErrandBrainPreferences.remindersInCalendar(context) && calendarId != null &&
            RemindMeCalendar.addReminder(context, calendarId, title, atMs)
        ) {
            return Outcome.ReminderSet(title, atMs, inCalendar = true)
        }
        RemindMe.addReminder(context, title, atMs, nowMs)
        return Outcome.ReminderSet(title, atMs, inCalendar = false)
    }

    fun timeText(context: Context, atMs: Long): String {
        val at = Instant.ofEpochMilli(atMs).atZone(ZoneId.systemDefault())
        val sameDay = at.toLocalDate() == ZonedDateTime.now().toLocalDate()
        val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(atMs))
        return if (sameDay) time else java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(atMs))
    }

    private const val DAY_MS = 24 * 60 * 60_000L
}
