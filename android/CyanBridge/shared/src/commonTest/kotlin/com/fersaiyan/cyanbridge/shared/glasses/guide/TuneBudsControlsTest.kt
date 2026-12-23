package com.fersaiyan.cyanbridge.shared.glasses.guide

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TuneBudsControlsTest {
    private val projects = listOf(
        "5606", "5621", "5625", "562E", "563A", "563B", "563E", "564B", "5651", "5652", "5656", "5657", "5658", "5659",
        "565C", "565E", "565F", "5661", "5665", "5666", "5667", "566A", "5671", "5689", "568A",
    )

    @Test
    fun everyModelTakesAPhotoWithOnePressAndNoGestureDoesTwoThings() {
        projects.forEach { project ->
            val controls = assertNotNull(TuneBudsControls.of(project), project)
            assertTrue(TuneBudsControl(TuneBudsMode.NORMAL, TuneBudsPart.CAMERA, TuneBudsGesture.PRESS, TuneBudsAction.PHOTO) in controls, project)
            controls.filter { it.mode != TuneBudsMode.BUSY }.groupBy { Triple(it.mode, it.part, it.gesture) }
                .forEach { (key, same) -> assertEquals(1, same.size, "$project $key") }
            assertTrue(controls.any { it.action == TuneBudsAction.AI }, project)
            assertTrue(controls.any { it.action == TuneBudsAction.VIDEO } && controls.any { it.action == TuneBudsAction.AUDIO }, project)
        }
    }

    @Test
    fun theProjectIdIsReadInAnyCaseAndUnknownModelsHaveNoMap() {
        assertEquals(TuneBudsControls.of("562E"), TuneBudsControls.of(" 562e "))
        assertNull(TuneBudsControls.of("9999"))
        assertNull(TuneBudsControls.of(null))
    }
}
