package com.fersaiyan.cyanbridge.shared.plugins

import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/*
 * Remind Me (formerly Errand Brain) outside the Android app module: its list is filled from glasses questions only (the
 * SMART `[remind]` tag), with no microphone of its own and no cloud call. Port of the Android app's RemindMe,
 * RemindMeSpoken, RemindMeWhen and ErrandBrainSpokenTask; keep both in sync. Platforms without a Clock app API (iOS)
 * take Android's "no Clock app" path: alarms and timers become Remind Me reminders, spoken when they are due.
 */

/** What a `[remind]` payload did (Android: RemindMeSpoken.Outcome without the Clock app outcomes). */
sealed interface RemindMeOutcome {
    data class ReminderSet(val title: String, val atMs: Long) : RemindMeOutcome
    data class TaskAdded(val title: String) : RemindMeOutcome
    data object NothingToDo : RemindMeOutcome
}

/** Local date and time on the platform clock (Android: java.time.ZonedDateTime in the system zone). */
interface RemindMeClock {
    val nowMs: Long

    /** ISO day of week of [ms] in the local zone: 1 = Monday … 7 = Sunday. */
    fun dayOfWeek(ms: Long): Int

    /** [hour]:[minute]:00 local time on the day [plusDays] after [ms]'s local date. */
    fun atLocal(ms: Long, plusDays: Int, hour: Int, minute: Int): Long
}

/**
 * The time words of a `[remind]` payload (Android: RemindMeWhen, port of the bench's remind_parse.py grammar).
 * "Tomorrow" in the small hours (before [SMALL_HOURS_END] o'clock) means the coming morning: at 01:37, "tomorrow 6 AM"
 * is 06:00 today. It stays the next calendar day when that time has passed and for any "tomorrow" said from 05:00 on.
 */
object RemindMeWhen {
    /** Before this hour, "tomorrow <time>" still ahead today means today (the night has not ended for the speaker). */
    const val SMALL_HOURS_END = 5

    sealed interface When {
        /** A moment ([atMs]); [dayGiven] is false for a bare clock (next occurrence). */
        data class At(val atMs: Long, val dayGiven: Boolean) : When
        data class After(val durationMs: Long) : When
    }

    /** The time found in a payload, the day of a day-only mention ("Pay the bill today"), and the spans used. */
    data class Found(val `when`: When?, val dueDay: String?, val spans: List<IntRange>)

    private const val UNIT = "(minutes?|mins?|m|hours?|hrs?|h)"
    private val RELATIVE = Regex("""(?:\bin\s+)?(?:\b(\d{1,4})\s*-?\s*|\b(an?|one)\s+|\b(half an?)\s+)$UNIT\b""", RegexOption.IGNORE_CASE)
    private val DAYS = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
    private val DAY = Regex("""\b(today|tonight|tomorrow|${DAYS.joinToString("|")})\b""", RegexOption.IGNORE_CASE)
    private val CLOCK = Regex(
        """\b(\d{1,2}):(\d{2})\s*(am|pm|a\.m\.|p\.m\.)?(?![a-zA-Z])|\b(\d{1,2})\s*(am|pm|a\.m\.|p\.m\.)(?![a-zA-Z])""",
        RegexOption.IGNORE_CASE,
    )

    fun find(body: String, clock: RemindMeClock, nowMs: Long = clock.nowMs): Found {
        val rel = RELATIVE.find(body)
        val day = DAY.find(body)
        val time = CLOCK.find(body)
        if (rel != null && !(time != null && time.range.first < rel.range.first)) {
            return Found(When.After(relativeDuration(rel)), null, listOf(rel.range))
        }
        if (time == null && day == null) return Found(null, null, emptyList())
        val spans = listOfNotNull(time?.range, day?.range)
        val hm = time?.let(::hourMinute) ?: return Found(null, day?.groupValues?.get(1)?.lowercase(), spans)
        val dayWord = day?.groupValues?.get(1)?.lowercase()
        return Found(When.At(resolve(dayWord, hm.first, hm.second, clock, nowMs), dayWord != null), null, spans)
    }

    private fun relativeDuration(m: MatchResult): Long {
        val g = m.groupValues
        if (g[3].isNotEmpty()) return 30 * MINUTE_MS
        val n = g[1].toLongOrNull() ?: 1L
        return if (g[4].lowercase().startsWith("h")) n * HOUR_MS else n * MINUTE_MS
    }

    private fun hourMinute(m: MatchResult): Pair<Int, Int>? {
        val g = m.groupValues
        val (h0, mi, ap) = if (g[1].isNotEmpty()) Triple(g[1].toInt(), g[2].toInt(), g[3]) else Triple(g[4].toInt(), 0, g[5])
        var h = h0
        if (ap.isNotEmpty()) {
            val pm = ap.lowercase().replace(".", "") == "pm"
            h = h % 12 + if (pm) 12 else 0
        }
        return if (h < 24 && mi < 60) h to mi else null
    }

    private fun resolve(day: String?, h: Int, mi: Int, clock: RemindMeClock, nowMs: Long): Long {
        val base = clock.atLocal(nowMs, 0, h, mi)
        return when (day) {
            null -> if (base > nowMs) base else clock.atLocal(nowMs, 1, h, mi)
            "today", "tonight" -> base
            "tomorrow" ->
                if (nowMs < clock.atLocal(nowMs, 0, SMALL_HOURS_END, 0) && base > nowMs) base else clock.atLocal(nowMs, 1, h, mi)
            else -> {
                val target = DAYS.indexOf(day) + 1
                var ahead = ((target - clock.dayOfWeek(nowMs)) + 7) % 7
                if (ahead == 0 && base <= nowMs) ahead = 7
                clock.atLocal(nowMs, ahead, h, mi)
            }
        }
    }

    internal const val MINUTE_MS = 60_000L
    internal const val HOUR_MS = 60 * MINUTE_MS
}

/** The task of a `[remind]` reply (Android: ErrandBrainSpokenTask): a reminder when it names a relative time. */
object RemindMeSpokenTask {
    data class Reminder(val title: String, val atMs: Long)

    // "in 20 minutes", "em 1 hora", "en 2 horas", "in 5 Minuten", "dans 10 minutes", "tra 3 ore", "fra 1 ora", "через 5 минут".
    private val RELATIVE_TIME = Regex(
        """(?<![\p{L}\d])(?:in|em|en|dans|tra|fra|через)\s+(\d{1,4})\s*""" +
            """(min(?:s|ute|utes|uten|uto|utos|uti)?|минут\p{L}*|h|hrs?|hours?|horas?|stunden?|heures?|or[ae]|час\p{L}*)(?![\p{L}\d])""",
        RegexOption.IGNORE_CASE,
    )

    /** A reminder when [task] names a relative time, else null (a plain task). */
    fun reminderOf(task: String, nowMs: Long): Reminder? {
        val match = RELATIVE_TIME.find(task) ?: return null
        val quantity = match.groupValues[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
        val unit = match.groupValues[2].lowercase()
        val hours = unit.startsWith("h") || unit.startsWith("stund") || unit.startsWith("heure") ||
            unit.startsWith("or") || unit.startsWith("час")
        val title = cleanTitle(task.removeRange(match.range)) ?: return null
        return Reminder(title, nowMs + quantity * if (hours) RemindMeWhen.HOUR_MS else RemindMeWhen.MINUTE_MS)
    }

    /** The task's title without a leading request phrase, trailing punctuation and doubled spaces; null when empty. */
    fun cleanTitle(task: String): String? =
        task.replace(Regex("\\s{2,}"), " ").trim().replace(REQUEST_PREFIX, "").trim('.', ',', ';', ':', '!').trim().take(MAX_TITLE)
            .replaceFirstChar { it.uppercaseChar() }.takeIf { it.isNotBlank() }

    private const val MAX_TITLE = 100

    // Request words in front of the task, in the app's languages (only at the start; the rest is the task).
    private val REQUEST_PREFIX = Regex(
        "^(?:please\\s+)?(?:remind me(?: to)?|add (?:a )?reminder(?: to)?|add to my list:?|remember to|don'?t let me forget(?: to)?|" +
            "(?:me )?lembre(?:-me)?(?: de)?|lembrar de|adicione(?: à lista)?:?|recuérdame(?: que)?|erinnere mich(?: daran)?(?:,)?|" +
            "rappelle-moi(?: de)?|ricordami(?: di)?|напомни(?: мне)?|提醒我)\\s+",
        RegexOption.IGNORE_CASE,
    )
}

/** What a `[remind]` payload asks for (Android: RemindMeSpoken.parse). */
object RemindMeSpoken {
    enum class Kind { ALARM, TIMER, REMINDER, TODO }

    data class Parsed(val kind: Kind, val `when`: RemindMeWhen.When?, val title: String?)

    private val KIND = Regex("""^\s*(alarm|timer|reminder|todo|to-do)\b\s*:?\s*""", RegexOption.IGNORE_CASE)
    private val KIND_WORDS = Regex("""\b(?:alarms?|timers?|reminders?|wake me up)\b""", RegexOption.IGNORE_CASE)
    private val ALARM_WORD = Regex("""\balarm\b|\bwake\b""", RegexOption.IGNORE_CASE)
    private val TIMER_WORD = Regex("""\btimer\b""", RegexOption.IGNORE_CASE)
    // Request words left around the task once the time is out ("remind me to", "set an alarm for", "at", ...).
    private val NOISE = Regex(
        """^(?:remind me (?:to|about|of)|don't let me forget(?: to)?|add (?:a )?reminder(?: to| for)?|""" +
            """set (?:an? )?(?:alarm|timer|reminder)(?: for)?|set(?: an?)?|about|to|at|on|for|,|:|-)(?:\s+|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_PREPOSITION = Regex("""\s+(?:at|on|in|for)$""", RegexOption.IGNORE_CASE)

    fun parse(payload: String, clock: RemindMeClock, nowMs: Long = clock.nowMs): Parsed {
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
        val found = if (kind == Kind.TODO) RemindMeWhen.Found(null, null, emptyList()) else RemindMeWhen.find(body, clock, nowMs)
        var whenFound = found.`when`
        val spans = found.spans.toMutableList()
        if (whenFound == null && kind != Kind.TODO && found.dueDay == null) {
            RemindMeSpokenTask.reminderOf(body, nowMs)?.let {
                whenFound = RemindMeWhen.When.At(it.atMs, dayGiven = true)
                body = it.title
                spans.clear()
            }
        }
        if (kind == null) {
            kind = when {
                ALARM_WORD.containsMatchIn(body) -> Kind.ALARM
                TIMER_WORD.containsMatchIn(body) -> Kind.TIMER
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
            text = text.replace(TRAILING_PREPOSITION, "")
        }
        return RemindMeSpokenTask.cleanTitle(text)
    }
}

@Serializable
data class RemindMeTask(
    val id: String,
    val timestampMs: Long,
    val title: String,
    val description: String = "",
    val isCompleted: Boolean = false,
    val priority: String = "MEDIUM",
    val dueDate: Long? = null,
    val category: String = "personal",
)

@Serializable
data class RemindMeReminder(
    val id: String,
    val timestampMs: Long,
    val title: String,
    val description: String = "",
    val reminderTime: Long,
    val isTriggered: Boolean = false,
)

/** Rings a reminder when it is due (iOS: a timer while the app runs, a local notification otherwise). */
interface RemindMeAlarms {
    fun schedule(reminder: RemindMeReminder)
    fun cancel(reminder: RemindMeReminder)
}

/** Where Remind Me keeps its list (JSON) and reads its settings. */
interface RemindMeStorage {
    var tasksJson: String
    var remindersJson: String
    val maxHistory: Int
    val remindersEnabled: Boolean
    val defaultPriority: String
    val defaultCategory: String
}

/** The Remind Me store ([PluginPrefs.ErrandBrainStore], the Android JSON fields) and settings ([PluginPrefs.ErrandBrain]). */
class PreferencesRemindMeStorage(private val store: PlatformPreferences, private val settings: PlatformPreferences) : RemindMeStorage {
    override var tasksJson: String
        get() = store[PluginPrefs.ErrandBrainStore.tasksJson]
        set(value) { store[PluginPrefs.ErrandBrainStore.tasksJson] = value }
    override var remindersJson: String
        get() = store[PluginPrefs.ErrandBrainStore.remindersJson]
        set(value) { store[PluginPrefs.ErrandBrainStore.remindersJson] = value }
    override val maxHistory: Int get() = settings[PluginPrefs.ErrandBrain.maxHistory]
    override val remindersEnabled: Boolean get() = settings[PluginPrefs.ErrandBrain.reminderEnabled]
    override val defaultPriority: String get() = settings[PluginPrefs.ErrandBrain.defaultPriority]
    override val defaultCategory: String get() = settings[PluginPrefs.ErrandBrain.defaultCategory]
}

/**
 * Remind Me's list. One instance per process, so the screen, the voice path and the alarm never overwrite each other.
 */
class RemindMeList(
    private val storage: RemindMeStorage,
    private val clock: RemindMeClock,
    private val alarms: RemindMeAlarms,
    private val newId: () -> String,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val taskList = ListSerializer(RemindMeTask.serializer())
    private val reminderList = ListSerializer(RemindMeReminder.serializer())

    private val maxHistory: Int get() = storage.maxHistory.coerceAtLeast(50)

    fun tasks(): List<RemindMeTask> =
        runCatching { json.decodeFromString(taskList, storage.tasksJson) }.getOrDefault(emptyList())

    fun reminders(): List<RemindMeReminder> =
        runCatching { json.decodeFromString(reminderList, storage.remindersJson) }.getOrDefault(emptyList())

    private fun saveTasks(tasks: List<RemindMeTask>) {
        storage.tasksJson = json.encodeToString(taskList, tasks.takeLast(maxHistory))
    }

    private fun saveReminders(reminders: List<RemindMeReminder>) {
        storage.remindersJson = json.encodeToString(reminderList, reminders.takeLast(maxHistory))
    }

    /** A `[remind]` payload (Android: RemindMeSpoken.run, with the "no Clock app" path for alarms and timers). */
    fun addSpoken(payload: String): RemindMeOutcome {
        val nowMs = clock.nowMs
        val parsed = RemindMeSpoken.parse(payload, clock, nowMs)
        val label = parsed.title.orEmpty()
        val atMs = when (val w = parsed.`when`) {
            // An alarm rings at the next such time, as in a Clock app; a reminder for a time that has passed is a to-do.
            is RemindMeWhen.When.At -> w.atMs.let { if (parsed.kind == RemindMeSpoken.Kind.ALARM && it <= nowMs) it + DAY_MS else it }.takeIf { it > nowMs }
            is RemindMeWhen.When.After -> nowMs + w.durationMs
            null -> null
        }
        return when (parsed.kind) {
            RemindMeSpoken.Kind.TIMER ->
                if (parsed.`when` is RemindMeWhen.When.After && atMs != null) reminder(label.ifBlank { "Timer" }, atMs, nowMs)
                else RemindMeOutcome.NothingToDo
            RemindMeSpoken.Kind.ALARM -> atMs?.let { reminder(label.ifBlank { "Alarm" }, it, nowMs) } ?: RemindMeOutcome.NothingToDo
            RemindMeSpoken.Kind.REMINDER, RemindMeSpoken.Kind.TODO -> {
                val title = parsed.title ?: return RemindMeOutcome.NothingToDo
                if (atMs != null && storage.remindersEnabled) reminder(title, atMs, nowMs)
                else RemindMeOutcome.TaskAdded(title).also { addTask(title, nowMs) }
            }
        }
    }

    private fun reminder(title: String, atMs: Long, nowMs: Long): RemindMeOutcome {
        addReminder(title, atMs, nowMs)
        return RemindMeOutcome.ReminderSet(title, atMs)
    }

    private companion object {
        const val DAY_MS = 24 * 60 * 60_000L
    }

    fun addTask(title: String, nowMs: Long = clock.nowMs) {
        val priority = storage.defaultPriority.uppercase()
            .takeIf { it in setOf("LOW", "MEDIUM", "HIGH", "URGENT") } ?: "MEDIUM"
        saveTasks(
            tasks() + RemindMeTask(
                id = newId(),
                timestampMs = nowMs,
                title = title,
                priority = priority,
                category = storage.defaultCategory,
            ),
        )
    }

    fun addReminder(title: String, atMs: Long, nowMs: Long = clock.nowMs): RemindMeReminder {
        val reminder = RemindMeReminder(newId(), nowMs, title, "", atMs, isTriggered = false)
        saveReminders(reminders() + reminder)
        alarms.schedule(reminder)
        return reminder
    }

    fun setTaskCompleted(taskId: String, completed: Boolean) =
        saveTasks(tasks().map { if (it.id == taskId) it.copy(isCompleted = completed) else it })

    fun deleteTask(taskId: String) = saveTasks(tasks().filterNot { it.id == taskId })

    fun deleteReminder(reminderId: String) {
        val all = reminders()
        all.firstOrNull { it.id == reminderId }?.let(alarms::cancel)
        saveReminders(all.filterNot { it.id == reminderId })
    }

    fun clear() {
        reminders().filter { !it.isTriggered }.forEach(alarms::cancel)
        saveTasks(emptyList())
        saveReminders(emptyList())
    }

    /**
     * Marks every reminder due by now as rung and returns them (oldest first): the platform says each one. A reminder
     * that came due while the app was not running is returned at the next launch or activation.
     */
    fun takeDue(nowMs: Long = clock.nowMs): List<RemindMeReminder> {
        val all = reminders()
        val due = all.filter { !it.isTriggered && it.reminderTime <= nowMs }.sortedBy { it.reminderTime }
        if (due.isEmpty()) return emptyList()
        val ids = due.map { it.id }.toSet()
        saveReminders(all.map { if (it.id in ids) it.copy(isTriggered = true) else it })
        return due
    }

    /** The pending reminders, scheduled again (after a launch: the platform dropped its in-app timers). */
    fun rescheduleAll() {
        reminders().filter { !it.isTriggered }.forEach(alarms::schedule)
    }
}
