package com.fersaiyan.cyanbridge.shared.plugins.walkingaid

import com.fersaiyan.cyanbridge.plugins.walkingaid.CameraMotionEstimate
import com.fersaiyan.cyanbridge.plugins.walkingaid.ExploreObjectGroup
import com.fersaiyan.cyanbridge.plugins.walkingaid.WarningDecision
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox
import com.fersaiyan.cyanbridge.shared.glasses.GlassesVideoRefusal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a blind wearer hears: above all, that Walking Aid never stays silent while it cannot see. */
@OptIn(ExperimentalCoroutinesApi::class)
class WalkingAidSessionTest {
    /** Each sentence takes one second. */
    private class FakeVoice : WalkingAidVoice {
        val said = mutableListOf<String>()
        val cut = mutableListOf<String>()
        var refuses = false
        var hangs = false
        private var running: CompletableDeferred<Unit>? = null

        override suspend fun say(text: String, flush: Boolean): WalkingAidSpeech {
            if (refuses) return WalkingAidSpeech.REFUSED
            if (flush) stop()
            if (hangs) awaitCancellation()
            val stopped = CompletableDeferred<Unit>().also { running = it }
            said += text
            if (withTimeoutOrNull(1_000L) { stopped.await() } == null) return WalkingAidSpeech.SPOKEN
            cut += text
            return WalkingAidSpeech.CUT_OFF
        }

        override fun stop() {
            running?.complete(Unit)
            running = null
        }
    }

    private object FakeWords : WalkingAidWords {
        override suspend fun notice(notice: WalkingAidNotice) = notice.name
        override suspend fun warning(decision: WarningDecision, clockHour: Int?) = "warning ${decision.kind} ${decision.label}"
        override suspend fun scene(group: ExploreObjectGroup, clockHour: Int?) = "scene ${group.label} ${group.position}"
    }

    private inner class Rig(val test: TestScope, settings: WalkingAidSessionSettings = WalkingAidSessionSettings(safetyNotice = false)) {
        val voice = FakeVoice()
        var busy = false
        var vibrations = 0
        val session = WalkingAidSession(
            scope = test.backgroundScope,
            voice = voice,
            words = FakeWords,
            settings = { settings },
            assistantBusy = { busy },
            vibrate = { vibrations++ },
            clock = { test.currentTime },
        )

        fun frame(vararg objects: DetectedObject, ageMs: Long = 100L) =
            session.onFrame(objects.toList(), CameraMotionEstimate.NONE, test.currentTime - ageMs)

        /** [ms] of video at 5 pictures a second. */
        fun video(ms: Long, vararg objects: DetectedObject) = repeat((ms / 200).toInt()) {
            frame(*objects)
            test.advanceTimeBy(200)
        }
    }

    private fun thing(label: String, box: NormalizedBox = NormalizedBox(0.4f, 0.4f, 0.6f, 0.6f)) = DetectedObject(label, 0.9f, box, "center")

    @Test
    fun saysThatItSeesOnlyAfterAPictureWasAnalysed() = runTest {
        val rig = Rig(this, WalkingAidSessionSettings())
        rig.session.start(photos = false)
        advanceTimeBy(20_000)
        assertEquals(listOf("SAFETY", "STARTING"), rig.voice.said)
        assertFalse(rig.session.isSeeing)
        // Without any picture it says so, and again while it lasts.
        advanceTimeBy(10_000)
        assertEquals("CAMERA_LOST", rig.voice.said.last())
        advanceTimeBy(61_000)
        assertEquals(2, rig.voice.said.count { it == "CAMERA_LOST" })
        rig.video(2_000)
        assertEquals("SEEING", rig.voice.said.last())
        assertTrue(rig.session.isSeeing)
    }

    @Test
    fun aFrozenVideoIsToldAndItsReturnToo() = runTest {
        val rig = Rig(this)
        rig.session.start(photos = false)
        rig.video(4_000)
        advanceTimeBy(7_000)
        assertEquals("CAMERA_LOST", rig.voice.said.last())
        assertFalse(rig.session.isSeeing)
        rig.video(2_000)
        assertEquals("CAMERA_BACK", rig.voice.said.last())
    }

    @Test
    fun picturesThatArriveTooLateDoNotCountAsSeeing() = runTest {
        val rig = Rig(this)
        rig.session.start(photos = false)
        rig.video(2_000)
        repeat(50) {
            rig.frame(thing("pole", NormalizedBox(0.4f, 0f, 0.6f, 1f)), ageMs = 7_000)
            advanceTimeBy(200)
        }
        assertEquals("CAMERA_LOST", rig.voice.said.last())
        assertTrue(rig.voice.said.none { it.startsWith("warning") })
    }

    @Test
    fun photosHaveTimeForThreeIntervalsAndAQuestionDoesNotCount() = runTest {
        val rig = Rig(this)
        rig.session.start(photos = true)
        rig.video(2_000)
        advanceTimeBy(18_000)
        assertTrue("CAMERA_LOST" !in rig.voice.said)
        rig.busy = true
        advanceTimeBy(30_000)
        rig.busy = false
        advanceTimeBy(18_000)
        assertTrue("CAMERA_LOST" !in rig.voice.said)
        advanceTimeBy(5_000)
        assertEquals("CAMERA_LOST", rig.voice.said.last())
    }

    @Test
    fun aHazardWarningCutsTheDescriptionOffAndIsNotHeldByAQuestion() = runTest {
        val rig = Rig(this)
        rig.session.start(photos = false)
        rig.video(3_000)
        // A bench ahead is described; a pole in the path is a warning.
        while (rig.voice.said.lastOrNull() != "Scene bench center") rig.video(200, thing("bench"))
        rig.video(200, thing("bench"), thing("pole", NormalizedBox(0.45f, 0.1f, 0.55f, 0.95f)))
        assertEquals("warning obstacle pole", rig.voice.said.last())
        assertEquals("Scene bench center", rig.voice.cut.last())
        rig.busy = true
        rig.video(9_000)
        rig.video(400, thing("stairs", NormalizedBox(0.2f, 0.4f, 0.8f, 1f)))
        assertEquals("warning obstacle stairs", rig.voice.said.last())
    }

    @Test
    fun aLockedPhoneIsToldAtOnceAndNothingIsClaimedUntilAPictureComes() = runTest {
        val rig = Rig(this)
        rig.session.start(photos = false)
        rig.video(3_000)
        rig.busy = true
        launch { rig.session.pause() }
        advanceTimeBy(100)
        assertEquals("PAUSED", rig.voice.said.last())
        assertFalse(rig.session.isSeeing)
        // A late picture changes nothing.
        rig.video(1_000, thing("pole", NormalizedBox(0.4f, 0f, 0.6f, 1f)))
        assertEquals("PAUSED", rig.voice.said.last())
        rig.busy = false
        rig.session.resume()
        advanceTimeBy(5_000)
        assertEquals("STARTING", rig.voice.said.last())
        rig.video(2_000)
        assertEquals("CAMERA_BACK", rig.voice.said.last())
    }

    @Test
    fun aWarningNobodyHeardVibratesAndASentenceThatNeverEndsDoesNotSilenceTheRest() = runTest {
        val rig = Rig(this)
        rig.session.start(photos = false)
        rig.video(3_000)
        rig.voice.refuses = true
        rig.video(400, thing("pole", NormalizedBox(0.4f, 0f, 0.6f, 1f)))
        assertEquals(1, rig.vibrations)
        rig.voice.refuses = false
        rig.video(5_000)
        assertEquals("CAMERA_BACK", rig.voice.said.last())

        rig.voice.hangs = true
        advanceTimeBy(8_000)
        rig.voice.hangs = false
        advanceTimeBy(12_000)
        assertEquals("CAMERA_LOST", rig.voice.said.last())
    }

    @Test
    fun exploreDescribesButNeverWarns() = runTest {
        val rig = Rig(this, WalkingAidSessionSettings(mode = WalkingAidMode.EXPLORE))
        rig.session.start(photos = false)
        rig.video(6_000, thing("pole", NormalizedBox(0.4f, 0f, 0.6f, 1f)))
        // The first picture came before "starting" was said: only the news is.
        assertEquals(listOf("SEEING", "Scene pole center"), rig.voice.said)
        rig.session.stop()
        advanceTimeBy(60_000)
        assertEquals(2, rig.voice.said.size)
    }

    @Test
    fun oldBusNewsIsDroppedAndTheNewestReplacesOneStillWaiting() = runTest {
        val rig = Rig(this)
        rig.session.start(photos = false)
        rig.video(3_000)
        rig.busy = true
        rig.session.news { "bus 1" }
        rig.session.news { "bus 2" }
        rig.video(2_000)
        rig.busy = false
        rig.video(3_000)
        assertEquals("bus 2", rig.voice.said.last())
        rig.busy = true
        rig.session.news { "bus 3" }
        rig.video(20_000)
        rig.busy = false
        rig.video(3_000)
        assertTrue("bus 3" !in rig.voice.said && "bus 1" !in rig.voice.said)
    }

    /** A person [side] frame widths tall and wide, straight ahead. */
    private fun person(side: Float) = thing("person", NormalizedBox(0.5f - side / 2, 0.5f - side / 2, 0.5f + side / 2, 0.5f + side / 2))

    /** The person grows by [rate] a second as captured; pictures come every [everyMs] with an uneven delay to the phone. */
    private fun Rig.approach(everyMs: Long, forMs: Long, rate: Float) {
        val delays = longArrayOf(100, 100 + everyMs.coerceAtMost(400) * 3 / 4, 120, 100 + everyMs.coerceAtMost(400) / 2)
        val startMs = test.currentTime
        repeat((forMs / everyMs).toInt()) { i ->
            val ageMs = delays[i % delays.size]
            val seconds = (test.currentTime - ageMs - startMs) / 1000f
            frame(person((0.14f * kotlin.math.exp(rate * seconds)).coerceAtMost(0.95f)), ageMs = ageMs)
            test.advanceTimeBy(everyMs)
        }
    }

    @Test
    fun growthCountsInCaptureTimeForVideoAndForPhotos() = runTest {
        for (everyMs in listOf(100L, 250L, 3_000L)) {
            for ((rate, warns) in listOf(0.5f to true, 0.25f to false)) { // Contact in 2 s or in 4 s; the limit is 3 s.
                val rig = Rig(this)
                rig.session.start(photos = everyMs > 1_000)
                rig.approach(everyMs, forMs = if (everyMs > 1_000) 9_000 else 4_000, rate = rate)
                assertEquals(warns, "warning approaching person" in rig.voice.said, "$everyMs ms, $rate: ${rig.voice.said}")
                rig.session.stop()
                advanceTimeBy(20_000)
            }
        }
    }

    @Test
    fun aPhotoIsNotMeasuredAgainstTheVideo() = runTest {
        val rig = Rig(this)
        rig.session.start(photos = false)
        rig.video(3_000, person(0.15f))
        rig.session.photosInstead()
        // The same person, larger because the photo shows less of the scene.
        rig.frame(person(0.3f))
        advanceTimeBy(2_000)
        assertFalse(rig.voice.said.any { "approaching" in it }, rig.voice.said.toString())
    }

    @Test
    fun tooLittleBatteryForVideoIsSaid() = runTest {
        val rig = Rig(this)
        rig.session.start(photos = false)
        rig.session.photosInstead(GlassesVideoRefusal.LOW_BATTERY)
        advanceTimeBy(20_000)
        assertTrue(WalkingAidNotice.PHOTOS_LOW_BATTERY.name in rig.voice.said, rig.voice.said.toString())
        rig.session.stop()
    }
}
