package com.fersaiyan.cyanbridge.shared.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class StoredLogRedactorTest {
    @Test
    fun whatWasSaidIsNotKept() {
        listOf(
            """SMART: camera for "what is on my desk" (photo with every question)""",
            """SMART: camera for "what is on my de""",
            "Pro heard: what is on my desk",
            "Pro decision reply in 812 ms (40 chars): On my desk is a lamp",
            "On-device answer from the transcript: what is on my desk",
            "Walking Aid frame described by the AI provider: my desk",
            "contact me@example.com",
        ).forEach { line ->
            val kept = StoredLogRedactor.redact(line)
            assertFalse("my de" in kept || "example.com" in kept, kept)
        }
    }

    @Test
    fun diagnosticLinesStayReadable() {
        listOf(
            "SMART photo: still arriving after 10300 ms; waiting for it",
            "Characteristics ready: write=AA13, notify=AA14, AA15",
            "Glasses media counts: 3 photos, 1 videos, 0 audio",
        ).forEach { assertEquals(it, StoredLogRedactor.redact(it)) }
    }
}
