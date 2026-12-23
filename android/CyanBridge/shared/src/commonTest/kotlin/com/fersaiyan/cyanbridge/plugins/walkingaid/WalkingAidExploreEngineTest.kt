package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectionResult
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WalkingAidExploreEngineTest {
    private val engine = WalkingAidExploreEngine()

    @Test
    fun groupsCountsAndWaitsForConfirmationBeforeNarration() {
        val scene = scene("person", "person", "chair")
        engine.update(scene, 1_000, 1_000)
        assertNull(engine.nextAnnouncement(1_000))
        engine.update(scene, 1_700, 1_700)
        // People outrank furniture.
        val first = requireNotNull(engine.nextAnnouncement(1_700))
        assertEquals(ExploreObjectGroup("person", "center", 2), first.group)
        engine.complete(first)
        assertEquals(ExploreObjectGroup("chair", "center", 1), engine.nextAnnouncement(1_700)?.group)
    }

    @Test
    fun duplicateFramesDoNotConfirmANewScene() {
        engine.update(scene("person"), 1_000, 1_000)
        engine.update(scene("person"), 1_000, 1_700)
        assertNull(engine.nextAnnouncement(1_700))
    }

    @Test
    fun completedSceneStaysQuietDespiteTrackIdChurn() {
        confirm(scene("person"))
        engine.complete(requireNotNull(engine.nextAnnouncement(1_700)))
        val changedTrackId = scene("person").let { it.copy(objects = it.objects.map { obj -> obj.copy(trackId = 99) }) }
        engine.update(changedTrackId, 2_000, 2_000)
        assertNull(engine.nextAnnouncement(2_000))
    }

    @Test
    fun flickeringObjectDoesNotPreventStableObjectsFromBeingAnnounced() {
        engine.update(scene("person", "chair"), 1_000, 1_000)
        engine.update(scene("person"), 1_300, 1_300)
        engine.update(scene("person", "chair"), 1_700, 1_700)
        assertEquals("person", engine.nextAnnouncement(1_700)?.group?.label)
    }

    @Test
    fun oneMissedFrameDoesNotForgetWhatWasHeard() {
        confirm(scene("person"))
        engine.complete(requireNotNull(engine.nextAnnouncement(1_700)))
        engine.update(scene(), 2_000, 2_000)
        engine.update(scene("person"), 2_200, 2_200)
        engine.update(scene("person"), 2_900, 2_900)
        assertNull(engine.nextAnnouncement(2_900))
    }

    @Test
    fun anObjectReturningToTheSamePlaceIsRememberedButNotAfterTheMemoryWindow() {
        val engine = WalkingAidExploreEngine(memoryMs = 5_000L)
        engine.update(scene("person"), 1_000, 1_000)
        engine.update(scene("person"), 1_700, 1_700)
        engine.complete(requireNotNull(engine.nextAnnouncement(1_700)))
        engine.update(scene(), 2_000, 2_000)
        engine.update(scene(), 2_700, 2_700)
        engine.update(scene("person"), 3_000, 3_000)
        engine.update(scene("person"), 3_700, 3_700)
        assertNull(engine.nextAnnouncement(3_700), "the same person came back within the memory window")
        // Gone longer than the memory, and back after the 20 s in which the same words are not repeated.
        engine.update(scene(), 4_000, 4_000)
        engine.update(scene(), 29_500, 29_500)
        engine.update(scene("person"), 30_000, 30_000)
        engine.update(scene("person"), 30_700, 30_700)
        assertNotNull(engine.nextAnnouncement(30_700))
    }

    @Test
    fun headTurnShiftsDescribedObjectsWithoutRepeatingAndAnnouncesWhatCameIntoView() {
        val turn = CameraMotionEstimate(deltaXNormalized = -0.15f, confidence = 0.5f)
        engine.update(objects(obj("person", 0.5f)), 1_000, 1_000)
        engine.update(objects(obj("person", 0.5f)), 1_700, 1_700)
        engine.complete(requireNotNull(engine.nextAnnouncement(1_700)))
        // The head turns right: the person slides left, a car enters on the right.
        engine.update(objects(obj("person", 0.35f)), 1_900, 1_900, turn)
        engine.update(objects(obj("person", 0.2f, trackId = 7), obj("car", 0.85f)), 2_100, 2_100, turn.copy(deltaXNormalized = -0.15f))
        engine.update(objects(obj("person", 0.2f, trackId = 8), obj("car", 0.85f)), 2_800, 2_800, CameraMotionEstimate.NONE)
        val next = requireNotNull(engine.nextAnnouncement(2_800))
        assertEquals(ExploreObjectGroup("car", "right", 1), next.group)
        engine.complete(next)
        assertNull(engine.nextAnnouncement(2_800), "the person was already described")
        // Turning back: the person returns to the centre, still known.
        val back = CameraMotionEstimate(deltaXNormalized = 0.15f, confidence = 0.5f)
        engine.update(objects(obj("person", 0.35f, trackId = 9)), 3_000, 3_000, back)
        engine.update(objects(obj("person", 0.5f, trackId = 10)), 3_200, 3_200, back)
        engine.update(objects(obj("person", 0.5f, trackId = 10)), 3_900, 3_900)
        assertNull(engine.nextAnnouncement(3_900))
    }

    @Test
    fun afterAFastHeadTurnTheMotionEstimateMissedNoMoreOfAKindThanSeenIsNew() {
        // Slow detection: the estimate saturates and even points the wrong way while the head turns back.
        val wrong = CameraMotionEstimate(deltaXNormalized = -0.29f, confidence = 0.4f)
        val cars = objects(obj("car", 0.2f), obj("car", 0.5f), obj("car", 0.8f))
        engine.update(cars, 1_000, 1_000)
        engine.update(cars, 1_700, 1_700)
        engine.complete(requireNotNull(engine.nextAnnouncement(1_700)))
        while (engine.nextAnnouncement(1_700)?.also(engine::complete) != null) Unit
        // The same three cars, now at other positions and with new track ids, during the turn.
        val shifted = objects(obj("car", 0.1f, trackId = 40), obj("car", 0.45f, trackId = 41), obj("car", 0.9f, trackId = 42))
        engine.update(shifted, 2_000, 2_000, wrong)
        engine.update(shifted, 2_700, 2_700, wrong)
        assertNull(engine.nextAnnouncement(2_700), "the same number of cars after a head turn is not news")
        // A fourth car is.
        val more = objects(obj("car", 0.1f, trackId = 40), obj("car", 0.3f, trackId = 43), obj("car", 0.45f, trackId = 41), obj("car", 0.9f, trackId = 42))
        engine.update(more, 3_000, 3_000, wrong)
        engine.update(more, 3_700, 3_700, wrong)
        assertNotNull(engine.nextAnnouncement(3_700))
    }

    @Test
    fun aSecondOfAKindIsATotalAndTheSameWordsAreNotRepeatedSoon() {
        engine.update(objects(obj("person", 0.5f)), 1_000, 1_000)
        engine.update(objects(obj("person", 0.5f)), 1_700, 1_700)
        engine.complete(requireNotNull(engine.nextAnnouncement(1_700)))
        // Another person comes into view on the left: "2 people around you", not a second "person ...".
        val two = objects(obj("person", 0.5f), obj("person", 0.15f))
        engine.update(two, 2_000, 2_000)
        engine.update(two, 2_700, 2_700)
        val next = requireNotNull(engine.nextAnnouncement(2_700))
        assertEquals(ExploreObjectGroup("person", "around", 2), next.group)
        engine.complete(next)
        // A flickering third box that leaves and the same two people again: the same words are not said again soon.
        engine.update(objects(obj("person", 0.5f), obj("person", 0.85f)), 3_000, 3_000)
        engine.update(objects(obj("person", 0.5f), obj("person", 0.85f)), 9_700, 9_700)
        val again = engine.nextAnnouncement(9_700)
        assertTrue(again == null || again.group != ExploreObjectGroup("person", "around", 2), "repeated ${again?.group}")
    }

    @Test
    fun wornAccessoriesAndTinyObjectsAreNotNarratedAndImportantThingsComeFirst() {
        val detections = objects(
            obj("person", 0.5f),
            DetectedObject("tie", 0.9f, NormalizedBox(0.47f, 0.4f, 0.53f, 0.6f), "center", trackId = 2),
            DetectedObject("cup", 0.9f, NormalizedBox(0.1f, 0.5f, 0.15f, 0.55f), "left", trackId = 3),
            DetectedObject("chair", 0.9f, NormalizedBox(0.3f, 0.3f, 0.7f, 0.95f), "center", trackId = 4),
            DetectedObject("car", 0.9f, NormalizedBox(0.8f, 0.5f, 0.95f, 0.6f), "right", trackId = 5),
        )
        engine.update(detections, 1_000, 1_000)
        engine.update(detections, 1_700, 1_700)
        val spoken = generateSequence { engine.nextAnnouncement(1_700)?.also(engine::complete) }.map { it.group.label }.toList()
        // A person ahead, then a (smaller) car, then furniture, although the chair is the biggest box.
        assertEquals(listOf("person", "car", "chair"), spoken)
    }

    @Test
    fun changedCountIsNarratedWithoutRepeatingUnchangedGroups() {
        confirm(scene("person", "chair"))
        repeat(2) { engine.complete(requireNotNull(engine.nextAnnouncement(1_700))) }
        engine.update(scene("person", "person", "chair"), 2_000, 2_000)
        engine.update(scene("person", "person", "chair"), 2_700, 2_700)
        val announcement = requireNotNull(engine.nextAnnouncement(2_700))
        assertEquals(ExploreObjectGroup("person", "center", 2), announcement.group)
        engine.complete(announcement)
        assertNull(engine.nextAnnouncement(2_700))
    }

    @Test
    fun staleAndFailedFramesCannotProduceNarration() {
        confirm(scene("person"))
        assertNull(engine.nextAnnouncement(8_000))
        engine.update(DetectionResult(objects = emptyList(), isError = true), 2_000, 2_000)
        assertNull(engine.nextAnnouncement(2_000))
    }

    @Test
    fun pendingObjectsArePrunedImmediatelyButSpeechToleratesBriefDetectionFlicker() {
        confirm(scene("person"))
        val announcement = requireNotNull(engine.nextAnnouncement(1_700))
        engine.update(scene("car"), 2_000, 2_000)
        assertNull(engine.nextAnnouncement(2_000))
        assertTrue(engine.isCurrent(announcement, 2_000))
        engine.update(scene("car"), 2_700, 2_700)
        assertFalse(engine.isCurrent(announcement, 2_700))
    }

    @Test
    fun completionSurvivesUnrelatedSceneChanges() {
        confirm(scene("person"))
        val person = requireNotNull(engine.nextAnnouncement(1_700))
        engine.update(scene("person", "chair"), 2_000, 2_000)
        engine.update(scene("person", "chair"), 2_700, 2_700)
        engine.complete(person)
        assertEquals("chair", engine.nextAnnouncement(2_700)?.group?.label)
    }

    @Test
    fun interruptedSpeechIsNotRememberedAsCompleted() {
        confirm(scene("person"))
        val first = engine.nextAnnouncement(1_700)
        assertEquals(first, engine.nextAnnouncement(1_800))
        engine.reset()
        assertNull(engine.nextAnnouncement(1_800))
    }

    @Test
    fun twoSlotSentencePairsAheadWithASideGroupAndIsHeardOnlyWhenComplete() {
        val detections = objects(obj("person", 0.5f, 1), obj("car", 0.85f, 2), obj("chair", 0.45f, 3))
        engine.update(detections, 1_000, 1_000)
        engine.update(detections, 1_700, 1_700)
        // The most important group, paired with the best group in another direction (not the chair); ahead first.
        val pair = engine.nextAnnouncements(1_700, max = 2)
        assertEquals(listOf(ExploreObjectGroup("person", "center", 1), ExploreObjectGroup("car", "right", 1)), pair.map { it.group })
        assertEquals(0.85f, pair[1].centerX!!, 0.001f)
        // Interrupted: neither group is heard, the same pair is offered again.
        assertEquals(pair, engine.nextAnnouncements(1_800, max = 2))
        pair.forEach(engine::complete)
        // One group per sentence keeps the old order; nothing in another direction is left to pair with.
        assertEquals(listOf(ExploreObjectGroup("chair", "center", 1)), engine.nextAnnouncements(1_800, max = 2).map { it.group })
    }

    @Test
    fun walkingDescribesOneDirectionAtATimeKeepsTheSidesQuietAndAheadIsAlwaysNews() {
        val engine = WalkingAidExploreEngine().apply { walking = true }
        // Parked cars on the right and a far-away person on the left (a small box): only the cars are said.
        val far = DetectedObject("person", 0.9f, NormalizedBox(0.1f, 0.4f, 0.15f, 0.55f), "left", trackId = 9)
        val street = objects(obj("car", 0.75f, 1), obj("car", 0.9f, 2), far)
        engine.update(street, 1_000, 1_000)
        engine.update(street, 1_700, 1_700)
        val cars = requireNotNull(engine.nextAnnouncement(1_700))
        assertEquals(ExploreObjectGroup("car", "right", 2), cars.group)
        engine.complete(cars)
        assertNull(engine.nextAnnouncement(1_700), "a far person at the side is not said")
        // More parked cars on the left while walking on: no running total ("4 cars around you").
        val more = objects(obj("car", 0.75f, 1), obj("car", 0.9f, 2), obj("car", 0.1f, 3), obj("car", 0.2f, 4))
        engine.update(more, 3_000, 3_000)
        engine.update(more, 3_700, 3_700)
        assertNull(engine.nextAnnouncement(3_700), "cars were said at the sides moments ago")
        // A car ahead is news, even right after other cars were said.
        val ahead = objects(*more.objects.toTypedArray(), obj("car", 0.5f, 5))
        engine.update(ahead, 4_000, 4_000)
        engine.update(ahead, 4_700, 4_700)
        assertEquals(ExploreObjectGroup("car", "center", 1), engine.nextAnnouncement(4_700)?.group)
    }

    @Test
    fun walkingDoesNotDescribeWhatAWarningJustNamed() {
        val engine = WalkingAidExploreEngine().apply { walking = true }
        val scene = objects(obj("person", 0.5f, 1))
        engine.update(scene, 1_000, 1_000)
        engine.update(scene, 1_700, 1_700)
        engine.heardInWarning("person", "center")
        assertNull(engine.nextAnnouncement(1_700))
        // A warning about someone ahead does not quiet the people at the sides.
        val beside = objects(obj("person", 0.5f, 1), obj("person", 0.85f, 2))
        engine.update(beside, 2_000, 2_000)
        engine.update(beside, 2_700, 2_700)
        assertEquals(ExploreObjectGroup("person", "right", 1), engine.nextAnnouncement(2_700)?.group)
    }

    private fun confirm(detection: DetectionResult) {
        engine.update(detection, 1_000, 1_000)
        engine.update(detection, 1_700, 1_700)
    }

    private fun objects(vararg objects: DetectedObject) = DetectionResult(objects = objects.toList())

    private fun obj(label: String, centerX: Float, trackId: Long? = null) = DetectedObject(
        label, 0.9f, NormalizedBox(centerX - 0.08f, 0.3f, centerX + 0.08f, 0.8f),
        when { centerX < 0.33f -> "left"; centerX > 0.67f -> "right"; else -> "center" }, trackId = trackId,
    )

    private fun scene(vararg labels: String) = DetectionResult(objects = labels.mapIndexed { index, label ->
        DetectedObject(label, 0.9f, NormalizedBox(0.3f, 0.2f, 0.7f, 0.8f), "center", trackId = index.toLong())
    })
}
