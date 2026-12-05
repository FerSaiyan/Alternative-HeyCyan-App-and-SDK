package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WalkingAidSceneFormatterTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    @Config(qualifiers = "en")
    fun formatsEnglishCountsAndDirections() {
        assertEquals("person ahead.", WalkingAidSceneFormatter.format(context, ExploreObjectGroup("person", "center", 1)))
        assertEquals("2 people on your left.", WalkingAidSceneFormatter.format(context, ExploreObjectGroup("person", "left", 2)))
    }

    @Test
    @Config(qualifiers = "pt-rBR")
    fun usesAppLanguageForNounsAndAnnouncementTemplate() {
        val phrase = WalkingAidSceneFormatter.format(context, ExploreObjectGroup("person", "center", 2))
        assertFalse(phrase.contains("people"))
        assertFalse(phrase.contains("ahead"))
        assertTrue(phrase.contains("pessoas"))
    }

    @Test
    @Config(qualifiers = "en")
    fun selectedAppLanguageOverridesPhoneLanguage() {
        context.getSharedPreferences("app_language", Context.MODE_PRIVATE).edit()
            .putString("selected_language", "PORTUGUESE_BRAZIL").apply()
        val phrase = WalkingAidSceneFormatter.format(context, ExploreObjectGroup("person", "center", 2))
        assertTrue(phrase.contains("pessoas"))
        assertFalse(phrase.contains("ahead"))
    }

    @Test
    @Config(qualifiers = "ru")
    fun russianUsesCountSpecificPluralForms() {
        val resource = WalkingAidSceneFormatter.labelResource("person")
        assertEquals("человек", context.resources.getQuantityString(resource, 1))
        assertEquals("человека", context.resources.getQuantityString(resource, 2))
        assertEquals("человек", context.resources.getQuantityString(resource, 5))
    }

    @Test
    @Config(qualifiers = "en")
    fun clockDirectionsAndTwoSlotSentences() {
        // (box centre, FOV) -> clock hour: angle = (x - 0.5) * FOV, 30 degrees per hour, clamped to 9..3.
        listOf(
            0.5f to 100f to 12, 0.85f to 100f to 1, 1f to 100f to 2, 0f to 100f to 10, 0.2f to 100f to 11,
            1f to 118f to 2, 0f to 200f to 9, 1f to 200f to 3, Float.NaN to 100f to 12,
        ).forEach { (input, hour) -> assertEquals("$input", hour, WalkingAidDirections.clockHour(input.first, input.second)) }
        assertEquals(118f, WalkingAidDirections.horizontalFovDegrees(com.fersaiyan.cyanbridge.shared.devices.DeviceClass.MENTRA_LIVE))
        assertEquals(WalkingAidDirections.DEFAULT_HORIZONTAL_FOV_DEGREES, WalkingAidDirections.horizontalFovDegrees(null))

        assertEquals("car at 2 o'clock.", WalkingAidSceneFormatter.format(context, ExploreObjectGroup("car", "right", 1), clockHour = 2))
        // A total spread over several directions keeps "around you".
        assertEquals("3 people around you.", WalkingAidSceneFormatter.format(context, ExploreObjectGroup("person", "around", 3), clockHour = 12))
        assertEquals(
            "Person ahead. Car on your right.",
            WalkingAidSceneFormatter.utterance(context, listOf(
                WalkingAidSceneFormatter.format(context, ExploreObjectGroup("person", "center", 1)),
                WalkingAidSceneFormatter.format(context, ExploreObjectGroup("car", "right", 1)),
            )),
        )
    }

    @Test
    @Config(qualifiers = "ru")
    fun clockHoursUseCountSpecificForms() {
        val clock = { hour: Int -> context.resources.getQuantityString(R.plurals.walking_aid_position_clock, hour, hour) }
        assertEquals(listOf("на 1 час", "на 2 часа", "на 10 часов"), listOf(clock(1), clock(2), clock(10)))
    }

    @Test
    fun unknownLabelsUseTranslatedGenericObject() {
        assertEquals(R.plurals.walking_aid_object_unknown, WalkingAidSceneFormatter.labelResource("unsupported"))
    }
}
