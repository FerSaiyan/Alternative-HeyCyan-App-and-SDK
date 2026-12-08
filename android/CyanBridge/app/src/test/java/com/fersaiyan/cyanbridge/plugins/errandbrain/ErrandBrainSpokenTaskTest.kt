package com.fersaiyan.cyanbridge.plugins.errandbrain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ErrandBrainSpokenTaskTest {
    private val now = 1_000_000L

    @Test fun `a relative time makes a reminder without the time words`() {
        assertEquals(ErrandBrainSpokenTask.Reminder("Call Ana", now + 3_600_000L), ErrandBrainSpokenTask.reminderOf("Call Ana in 1 hour.", now))
        assertEquals(ErrandBrainSpokenTask.Reminder("Take the cake out", now + 20 * 60_000L), ErrandBrainSpokenTask.reminderOf("Take the cake out in 20 minutes", now))
        assertEquals(ErrandBrainSpokenTask.Reminder("Tirar o bolo", now + 15 * 60_000L), ErrandBrainSpokenTask.reminderOf("Tirar o bolo em 15 minutos", now))
        assertEquals(ErrandBrainSpokenTask.Reminder("Llamar a mamá", now + 2 * 3_600_000L), ErrandBrainSpokenTask.reminderOf("En 2 horas llamar a mamá", now))
        assertEquals(ErrandBrainSpokenTask.Reminder("Mama anrufen", now + 5 * 60_000L), ErrandBrainSpokenTask.reminderOf("Mama anrufen in 5 Minuten", now))
        assertEquals(ErrandBrainSpokenTask.Reminder("Позвонить маме", now + 10 * 60_000L), ErrandBrainSpokenTask.reminderOf("Позвонить маме через 10 минут", now))
    }

    @Test fun `no relative time is a plain task`() {
        assertNull(ErrandBrainSpokenTask.reminderOf("Pay the electricity bill", now))
        // "in" without a number, or a number that is not a time, is not a reminder.
        assertNull(ErrandBrainSpokenTask.reminderOf("Buy 2 bottles of water in the shop", now))
        assertNull(ErrandBrainSpokenTask.reminderOf("in 0 minutes", now))
        assertEquals("Pay the bill", ErrandBrainSpokenTask.cleanTitle("  Pay  the bill. "))
        assertNull(ErrandBrainSpokenTask.cleanTitle(" . "))
    }

    @Test fun `a request phrase copied into the task is dropped`() {
        assertEquals("Buy milk", ErrandBrainSpokenTask.cleanTitle("Remind me to buy milk."))
        assertEquals("Pay the bill", ErrandBrainSpokenTask.cleanTitle("Add a reminder to pay the bill"))
        assertEquals("Comprar pão", ErrandBrainSpokenTask.cleanTitle("Me lembre de comprar pão"))
        assertEquals(ErrandBrainSpokenTask.Reminder("Take the cake out", now + 20 * 60_000L), ErrandBrainSpokenTask.reminderOf("Remind me to take the cake out in 20 minutes", now))
        // Only at the start: a task that mentions reminding stays whole.
        assertEquals("Ask Ana to remind me about the bill", ErrandBrainSpokenTask.cleanTitle("Ask Ana to remind me about the bill"))
    }
}
