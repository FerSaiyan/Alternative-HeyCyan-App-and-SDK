package com.fersaiyan.cyanbridge.localmodels.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The "Initializing local model" rule, now shared (Android LocalModelLoadAnnouncerTest runs on the app too). */
class LocalModelLoadAnnouncerCommonTest {
    private var now = 0L
    private val announcer = LocalModelLoadAnnouncer(clock = { now })
    private val spoken = mutableListOf<String>()

    @Test
    fun warmQuestionStaysSilent() {
        announcer.arm { spoken += it }
        announcer.disarm()
        assertTrue(spoken.isEmpty())
    }

    @Test
    fun loadAlreadyRunningWhenTheQuestionIsRecordedAnnouncesOnce() {
        announcer.onColdLoadStarted("gemma")
        announcer.arm { spoken += it }
        announcer.arm { spoken += it }
        announcer.onColdLoadStarted("gemma-audio")
        assertEquals(listOf("gemma"), spoken)
    }

    @Test
    fun loadStartingAfterArmingAnnouncesAndTheNextQuestionCanAnnounceAgain() {
        announcer.arm { spoken += it }
        announcer.onColdLoadStarted("gemma")
        announcer.onColdLoadFinished()
        announcer.disarm()
        announcer.arm { spoken += it }
        announcer.disarm()
        announcer.arm { spoken += it }
        announcer.onColdLoadStarted("gemma")
        assertEquals(listOf("gemma", "gemma"), spoken)
    }

    @Test
    fun loadFinishedDuringRecordingIsNotAnnounced() {
        announcer.onColdLoadStarted("gemma")
        announcer.onColdLoadFinished()
        announcer.arm { spoken += it }
        assertTrue(spoken.isEmpty())
        assertFalse(announcer.isColdLoading)
    }

    @Test
    fun staleArmsAreSilent() {
        announcer.arm { spoken += it }
        now += 4 * 60_000L
        announcer.onColdLoadStarted("gemma")
        assertTrue(spoken.isEmpty())
    }

    @Test
    fun theFreeCloudLimitWarmStaysSilentForTheQuestionThatHeardTheLimitSentence() {
        announcer.arm { spoken += it }
        announcer.quietForArmedQuestion()
        announcer.onColdLoadStarted("gemma")
        assertTrue(spoken.isEmpty())
        announcer.disarm()
        announcer.arm { spoken += it }
        assertEquals(listOf("gemma"), spoken)
    }
}
