package com.fersaiyan.cyanbridge.plugins.errandbrain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime

class RemindMeSpokenTest {
    // Friday 2026-12-04 10:00 in São Paulo.
    private val now = ZonedDateTime.of(2026, 12, 4, 10, 0, 0, 0, ZoneId.of("America/Sao_Paulo"))
    private fun at(day: Int, h: Int, m: Int) = ZonedDateTime.of(2026, 12, day, h, m, 0, 0, now.zone).toInstant().toEpochMilli()

    @Test fun `structured payloads`() {
        assertEquals(
            RemindMeSpoken.Parsed(RemindMeSpoken.Kind.ALARM, RemindMeWhen.When.At(at(5, 6, 0), true), null),
            RemindMeSpoken.parse("alarm tomorrow 06:00", now),
        )
        assertEquals(
            RemindMeSpoken.Parsed(RemindMeSpoken.Kind.TIMER, RemindMeWhen.When.After(Duration.ofMinutes(10)), null),
            RemindMeSpoken.parse("timer 10 minutes", now),
        )
        assertEquals(
            RemindMeSpoken.Parsed(RemindMeSpoken.Kind.REMINDER, RemindMeWhen.When.At(at(8, 15, 0), true), "Dentist"),
            RemindMeSpoken.parse("reminder tuesday 15:00: dentist", now),
        )
        assertEquals(RemindMeSpoken.Parsed(RemindMeSpoken.Kind.TODO, null, "Bread"), RemindMeSpoken.parse("todo: Bread", now))
    }

    @Test fun `natural payloads`() {
        assertEquals(
            RemindMeSpoken.Parsed(RemindMeSpoken.Kind.REMINDER, RemindMeWhen.When.After(Duration.ofHours(1)), "Call Ana"),
            RemindMeSpoken.parse("Call Ana in 1 hour.", now),
        )
        assertEquals(RemindMeSpoken.Kind.ALARM, RemindMeSpoken.parse("Alarm tomorrow 06:00.", now).kind)
        assertEquals(RemindMeSpoken.Parsed(RemindMeSpoken.Kind.TODO, null, "Pay the electricity bill"), RemindMeSpoken.parse("Pay the electricity bill", now))
        // A relative time in the spoken language still makes a reminder.
        assertEquals(RemindMeSpoken.Kind.REMINDER, RemindMeSpoken.parse("Tirar o bolo em 20 minutos", now).kind)
    }

    @Test fun `times resolve to the right day`() {
        assertEquals(at(4, 18, 0), (RemindMeWhen.find("today 18:00", now).`when` as RemindMeWhen.When.At).atMs)
        // A bare time already past today is tomorrow's.
        assertEquals(at(5, 9, 30), (RemindMeWhen.find("09:30", now).`when` as RemindMeWhen.When.At).atMs)
        // Today's weekday at a past time is next week's.
        assertEquals(at(11, 9, 0), (RemindMeWhen.find("friday 09:00", now).`when` as RemindMeWhen.When.At).atMs)
        assertNull(RemindMeWhen.find("buy 2 apples", now).`when`)
    }

    @Test fun `natural English with 12-hour times (the shipped format)`() {
        assertEquals(
            RemindMeSpoken.Parsed(RemindMeSpoken.Kind.ALARM, RemindMeWhen.When.At(at(5, 6, 0), true), null),
            RemindMeSpoken.parse("Alarm tomorrow 6 AM.", now),
        )
        assertEquals(
            RemindMeSpoken.Parsed(RemindMeSpoken.Kind.REMINDER, RemindMeWhen.When.At(at(4, 18, 0), true), "Call the bank"),
            RemindMeSpoken.parse("Call the bank today 6 PM.", now),
        )
        assertEquals(
            RemindMeSpoken.Parsed(RemindMeSpoken.Kind.REMINDER, RemindMeWhen.When.At(at(8, 15, 0), true), "Dentist"),
            RemindMeSpoken.parse("Dentist on Tuesday at 3 pm", now),
        )
        assertEquals(RemindMeWhen.When.After(Duration.ofMinutes(30)), RemindMeSpoken.parse("Call Ana in half an hour", now).`when`)
        assertEquals(RemindMeWhen.When.After(Duration.ofMinutes(15)), RemindMeSpoken.parse("15-minute timer", now).`when`)
        assertEquals(RemindMeSpoken.Kind.TIMER, RemindMeSpoken.parse("15-minute timer", now).kind)
        assertEquals(RemindMeSpoken.Parsed(RemindMeSpoken.Kind.REMINDER, RemindMeWhen.When.At(at(4, 18, 0), false), "Call the bank"),
            RemindMeSpoken.parse("Remind me to call the bank at 6:00 PM", now))
        // A day without a time is a to-do; a bare number is not a time.
        assertEquals(RemindMeSpoken.Parsed(RemindMeSpoken.Kind.TODO, null, "Pay the bill"), RemindMeSpoken.parse("Pay the bill today", now))
        assertEquals(RemindMeSpoken.Kind.TODO, RemindMeSpoken.parse("Buy 7 apples", now).kind)
    }

    @Test fun `tomorrow said in the small hours means the coming morning`() {
        val night = ZonedDateTime.of(2026, 12, 4, 1, 37, 0, 0, now.zone)
        // 01:37: "tomorrow 6 AM" is this morning, so it stays a Clock alarm (under 24 h away).
        assertEquals(at(4, 6, 0), (RemindMeWhen.find("tomorrow 6 AM", night).`when` as RemindMeWhen.When.At).atMs)
        // A time already past tonight is still the next day.
        assertEquals(at(5, 1, 0), (RemindMeWhen.find("tomorrow 1 AM", night).`when` as RemindMeWhen.When.At).atMs)
        // From 05:00 on, tomorrow is the next calendar day.
        val early = ZonedDateTime.of(2026, 12, 4, 5, 0, 0, 0, now.zone)
        assertEquals(at(5, 6, 0), (RemindMeWhen.find("tomorrow 6 AM", early).`when` as RemindMeWhen.When.At).atMs)
        // Today and bare times are unchanged.
        assertEquals(at(4, 6, 0), (RemindMeWhen.find("6 AM", night).`when` as RemindMeWhen.When.At).atMs)
    }
}
