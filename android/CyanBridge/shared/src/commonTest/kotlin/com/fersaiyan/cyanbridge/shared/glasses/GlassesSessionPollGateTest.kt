package com.fersaiyan.cyanbridge.shared.glasses

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GlassesSessionPollGateTest {
    @Test
    fun anyHeldSessionBlocksAPeriodicPoll() {
        assertFalse((null as GlassesSession?).blocksPeriodicPoll(), "no session lets the poll run")
        // Every lease is exclusive today, so each one defers a periodic status/battery poll.
        GlassesSession.entries.forEach { assertTrue(it.blocksPeriodicPoll(), it.label) }
    }
}
