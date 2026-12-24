package com.fersaiyan.cyanbridge.ota

import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The next stream (preview, Live, Walking Aid) while the last one still ends on the glasses. */
@OptIn(ExperimentalCoroutinesApi::class)
class HeyCyanLiveTest {
    @After
    fun free() {
        GlassesSessionCoordinator.clearForDisconnectedDevice()
        while (HeyCyanLive.isEnding) HeyCyanLive.onEnded()
    }

    @Test
    fun `a start waits for the stream that is ending`() = runTest {
        val last = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.LIVE_PREVIEW)!!
        assertNull("another stream runs", HeyCyanLive.acquireGlasses())

        HeyCyanLive.onEnding()
        val next = async { HeyCyanLive.acquireGlasses() }
        delay(3_500)
        assertFalse(next.isCompleted)
        HeyCyanLive.onEnded()
        delay(50)
        GlassesSessionCoordinator.release(last)
        assertNotNull(next.await())
    }

    @Test
    fun `a start does not wait for other users of the glasses`() = runTest {
        val last = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.LIVE_PREVIEW)!!
        HeyCyanLive.onEnding()
        val next = async { HeyCyanLive.acquireGlasses() }
        delay(50)
        GlassesSessionCoordinator.release(last)
        GlassesSessionCoordinator.tryAcquireLease(GlassesSession.MEDIA_SYNC)
        assertNull(next.await())
        assertEquals(GlassesSession.MEDIA_SYNC, GlassesSessionCoordinator.currentSession())
    }
}
