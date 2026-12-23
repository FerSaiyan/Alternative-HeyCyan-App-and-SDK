package com.fersaiyan.cyanbridge.shared.ui.dialog

import kotlin.test.Test
import kotlin.test.assertEquals

class SecondsLeftTest {
    @Test
    fun theCountFollowsTheClockHoweverRarelyItIsRead() {
        fun at(ms: Long) = secondsLeft(startedAt = 5_000, windowMs = 20_000, now = 5_000 + ms)
        assertEquals(listOf(20, 20, 19, 7, 1, 0, 0), listOf(0L, 900, 1_000, 13_500, 19_999, 20_000, 60_000).map(::at))
    }
}
