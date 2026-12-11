package com.fersaiyan.cyanbridge.plugins.errandbrain

import java.time.DayOfWeek
import java.time.Duration
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * The time words of a SMART `[remind]` payload. The model is asked for them in English ("today 6 PM", "tomorrow
 * 7:30 AM", "Tuesday 3 PM", "in 20 minutes"); it copies "6 PM" far better than it converts it to 24 h (host 2026-12-06:
 * 9/9 vs 5/9), and miscounts days, so the app computes the date. Port of the bench's remind_parse.py grammar:
 *   RELATIVE := [in] N UNIT   N = digits | a | an | one | half an (30 min); "N-minute" too
 *   DAY      := today | tonight | tomorrow | monday .. sunday
 *   CLOCK    := H:MM | HH:MM | H[:MM] am|pm|a.m.|p.m.   (a bare "7" is not a time)
 * A clock without a day is its next occurrence; a weekday is the next such day (today only if still ahead).
 * "Tomorrow" in the small hours (before [SMALL_HOURS_END] o'clock) means the coming morning: at 01:37, "tomorrow 6 AM"
 * is 06:00 today, because the speaker has not slept yet. It stays the next calendar day when that time has passed
 * ("tomorrow 1 AM" at 03:00) and for any "tomorrow" said from 05:00 on. Keep in sync with shared RemindMeWhen.
 */
internal object RemindMeWhen {
    /** Before this hour, "tomorrow <time>" still ahead today means today (the night has not ended for the speaker). */
    const val SMALL_HOURS_END = 5

    sealed interface When {
        /** A moment ([atMs]); [dayGiven] is false for a bare clock (next occurrence). */
        data class At(val atMs: Long, val dayGiven: Boolean) : When
        data class After(val duration: Duration) : When
    }

    /** The time found in a payload, the day of a day-only mention ("Pay the bill today"), and the spans used. */
    data class Found(val `when`: When?, val dueDay: String?, val spans: List<IntRange>)

    private const val UNIT = "(minutes?|mins?|m|hours?|hrs?|h)"
    private val RELATIVE = Regex("""(?i)(?:\bin\s+)?(?:\b(\d{1,4})\s*-?\s*|\b(an?|one)\s+|\b(half an?)\s+)$UNIT\b""")
    private val DAYS = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
    private val DAY = Regex("""(?i)\b(today|tonight|tomorrow|${DAYS.joinToString("|")})\b""")
    private val CLOCK = Regex(
        """(?i)\b(\d{1,2}):(\d{2})\s*(am|pm|a\.m\.|p\.m\.)?(?![a-z])|\b(\d{1,2})\s*(am|pm|a\.m\.|p\.m\.)(?![a-z])""",
    )

    fun find(body: String, now: ZonedDateTime): Found {
        val rel = RELATIVE.find(body)
        val day = DAY.find(body)
        val clock = CLOCK.find(body)
        if (rel != null && !(clock != null && clock.range.first < rel.range.first)) {
            return Found(When.After(relativeDuration(rel)), null, listOf(rel.range))
        }
        if (clock == null && day == null) return Found(null, null, emptyList())
        val spans = listOfNotNull(clock?.range, day?.range)
        val hm = clock?.let(::hourMinute) ?: return Found(null, day?.groupValues?.get(1)?.lowercase(), spans)
        val dayWord = day?.groupValues?.get(1)?.lowercase()
        return Found(When.At(resolve(dayWord, hm.first, hm.second, now).toInstant().toEpochMilli(), dayWord != null), null, spans)
    }

    private fun relativeDuration(m: MatchResult): Duration {
        val (digits, word, half, unit) = m.destructured
        if (half.isNotEmpty()) return Duration.ofMinutes(30)
        val n = digits.toLongOrNull() ?: 1L
        return if (unit.lowercase().startsWith("h")) Duration.ofHours(n) else Duration.ofMinutes(n)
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

    private fun resolve(day: String?, h: Int, mi: Int, now: ZonedDateTime): ZonedDateTime {
        val base = now.truncatedTo(ChronoUnit.MINUTES).withHour(h).withMinute(mi)
        return when (day) {
            null -> if (base.isAfter(now)) base else base.plusDays(1)
            "today", "tonight" -> base
            "tomorrow" -> if (now.hour < SMALL_HOURS_END && base.isAfter(now)) base else base.plusDays(1)
            else -> {
                val target = DayOfWeek.valueOf(day.uppercase())
                var ahead = ((target.value - now.dayOfWeek.value) + 7) % 7
                if (ahead == 0 && !base.isAfter(now)) ahead = 7
                base.plusDays(ahead.toLong())
            }
        }
    }
}
