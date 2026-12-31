package com.fersaiyan.cyanbridge.media.rtsp

import com.fersaiyan.cyanbridge.glasses.HeyCyanCameraVersions
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoProfile
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser.GEMINI_LIVE
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser.PREVIEW
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser.WALKING_AID
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LiveVideoQualityTest {
    private val context = RuntimeEnvironment.getApplication()
    private val glassesOwn = LiveVideoProfile(1600, 1200, 30, 1_500_000)
    private val ours = "WIFIAM01G1_1.00.91_2612231200"
    private val stock = "WIFIAM01G1_1.00.28_2603031800"

    @After fun tearDown() = LiveVideoQuality.select(context, null)

    private fun session(user: LiveVideoUser, version: String?, debug: Boolean) = LiveVideoQuality.newSession(context, user, version, debug)

    /** What is set on glasses that have the control; null: nothing. */
    private fun asked(user: LiveVideoUser, version: String?, debug: Boolean) = session(user, version, debug)?.wanted(glassesOwn)

    @Test fun releaseBuildsAskOnlyForLiveAndWalkingAidOnGlassesThatMayBeOurs() {
        LiveVideoQuality.select(context, LiveVideoProfile.STEADY) // Left over from a debug build.
        for (version in listOf(ours, null, "")) {
            assertEquals(LiveVideoProfile.GEMINI_LIVE, asked(GEMINI_LIVE, version, debug = false))
            assertEquals(LiveVideoProfile.WALKING_AID, asked(WALKING_AID, version, debug = false))
        }
        for (user in LiveVideoUser.entries) assertNull("$user: no request at all", session(user, stock, debug = false))
        for (version in listOf(ours, stock, null)) assertNull("the preview", session(PREVIEW, version, debug = false))
    }

    @Test fun debugBuildsAlwaysAskAndTheCardWinsExceptForWalkingAid() {
        for (version in listOf(ours, stock, null)) {
            LiveVideoQuality.select(context, null)
            assertEquals(LiveVideoProfile.GEMINI_LIVE, asked(GEMINI_LIVE, version, debug = true))
            assertEquals(LiveVideoProfile.WALKING_AID, asked(WALKING_AID, version, debug = true))
            assertNotNull(session(PREVIEW, version, debug = true))
            assertNull(asked(PREVIEW, version, debug = true))
            LiveVideoQuality.select(context, LiveVideoProfile.STEADY)
            assertEquals(LiveVideoProfile.STEADY, asked(GEMINI_LIVE, version, debug = true))
            assertEquals(LiveVideoProfile.STEADY, asked(PREVIEW, version, debug = true))
            assertEquals(LiveVideoProfile.WALKING_AID, asked(WALKING_AID, version, debug = true))
        }
    }

    @Test fun glassesWithoutTheControlAreAskedOnce() {
        val unsupported = session(GEMINI_LIVE, null, debug = false)!!
        assertTrue(unsupported.asks)
        unsupported.onUnsupported()
        assertFalse(unsupported.asks)
        val silent = session(WALKING_AID, null, debug = false)!!
        silent.onNoAnswer()
        assertFalse(silent.asks)
        assertFalse("nothing was set", silent.fallBack())
    }

    @Test fun noPictureFallsBackToTheGlassesOwnVideoOnce() {
        val session = session(GEMINI_LIVE, ours, debug = false)!!
        assertEquals(LiveVideoProfile.GEMINI_LIVE, session.wanted(glassesOwn))
        assertTrue(session.fallBack())
        assertEquals("set back", glassesOwn, session.wanted(LiveVideoProfile.GEMINI_LIVE))
        assertFalse(session.fallBack())
        assertNull("not asked for again", asked(GEMINI_LIVE, ours, debug = false))

        // A stream that showed pictures and does not reopen later is not the profile's fault.
        val worked = session(WALKING_AID, ours, debug = false)!!
        assertEquals(LiveVideoProfile.WALKING_AID, worked.wanted(glassesOwn))
        worked.onPicture()
        assertFalse(worked.fallBack())
        assertEquals(LiveVideoProfile.WALKING_AID, asked(WALKING_AID, ours, debug = false))
    }

    @Test fun theVersionIsRememberedPerGlassesAndForgottenByAnUpdate() {
        val one = "AA:BB:CC:00:00:01"
        val two = "AA:BB:CC:00:00:02"
        fun known(address: String) = HeyCyanCameraVersions.known(context, address)
        assertNull(known(one))
        HeyCyanCameraVersions.onRead(" $stock ", one, context)
        HeyCyanCameraVersions.onRead("", one, context)
        assertEquals(stock, known(one.lowercase()))
        assertNull(known(two))

        HeyCyanCameraVersions.forget(context, one)
        assertNull(known(one))
        HeyCyanCameraVersions.onRead(stock, one, context)
        assertNull("the glasses may still repeat the old version", known(one))
        assertNotNull("so they are asked", session(GEMINI_LIVE, known(one), debug = false))
        HeyCyanCameraVersions.onRead(ours, one, context)
        assertEquals(ours, known(one))
    }

    /**
     * However Live or Walking Aid start (button, voice, glasses button, plugin card, shortcut, restart, reopen), a
     * HeyCyan stream opens in LivePreviewManager, for a named user, with the video LiveVideoQuality decided.
     */
    @Test fun everyHeyCyanStreamPassesThroughOnePlace() {
        val main = File("src/main/java")
        fun users(call: String) = main.walkTopDown().filter { it.extension == "kt" }
            .flatMap { file -> file.readLines().filter { call in it && !it.trimStart().startsWith("class") && "class $call" !in it }.map { file.name } }.toList()
        assertEquals(listOf("LivePreviewManager.kt"), users("LiveVideoQuality.newSession("))
        assertEquals(listOf("LivePreviewManager.kt"), users("videoControl = videoControl"))
        assertEquals(1, users("GlassesRtspRelay(").count { it == "LivePreviewManager.kt" })
        assertEquals(setOf("LivePreviewManager.kt", "EyevueLiveConnection.kt", "TuneBudsLiveConnection.kt", "MoyoungLiveConnection.kt"), users("GlassesRtspRelay(").toSet())
        // The visible preview, and the capture that both features share.
        assertEquals(setOf("MainActivity.kt", "WalkingAidLiveVideoCapture.kt"), users(" LivePreviewManager(").toSet() + users(".LivePreviewManager(").toSet())
        assertEquals(setOf("GeminiLiveVisionController.kt", "WalkingAidService.kt"), users("WalkingAidLiveVideoCapture(").toSet())
        // Every Live session, in the service or on the preview screen, gets its video from the same controller.
        assertEquals(setOf("GeminiLiveForegroundService.kt", "GeminiLiveDestination.kt"), users("GeminiLiveVisionController(").toSet())
    }
}
