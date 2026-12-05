package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WalkingAidPreferencesTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        // Clear prefs before each test
        context.getSharedPreferences("walking_aid_prefs", Context.MODE_PRIVATE)
            .edit().clear().apply()
    }

    @Test
    fun existingUsersDefaultToWalkingAndInvalidModeFallsBack() {
        assertEquals(WalkingAidMode.WALKING, WalkingAidPreferences.getMode(context))
        context.getSharedPreferences("walking_aid_prefs", Context.MODE_PRIVATE).edit()
            .putString("mode", "unknown_mode").apply()
        assertEquals(WalkingAidMode.WALKING, WalkingAidPreferences.getMode(context))
    }

    @Test
    fun fastNarrationShortensPausesAndPairsGroups() {
        assertEquals(false, WalkingAidPreferences.isFastNarration(context))
        assertEquals(false, WalkingAidPreferences.isClockDirections(context))
        assertEquals(true, WalkingAidPreferences.isPhoneVibrationEnabled(context))
        assertEquals(300L, WalkingAidPacing.pauseAfterSpeechMs(1_000L, fast = true))
        assertEquals(200L, WalkingAidPacing.pauseAfterSpeechMs(200L, fast = true))
        assertEquals(1_000L, WalkingAidPacing.pauseAfterSpeechMs(1_000L, fast = false))
        assertEquals(listOf(1, 2, 2), listOf(1f to false, 1f to true, 1.5f to false).map { (rate, fast) -> WalkingAidPacing.groupsPerUtterance(fast, rate) })
        // "3 cars ahead." is ~1.45 s at 1.0x (3 words + pause), half that at 2.0x; a cut-off pair keeps what was said.
        val pair = listOf("3 cars ahead.", "Car on your right.")
        assertEquals(listOf(0, 1, 2), listOf(1_000L, 1_600L, 5_000L).map { WalkingAidPacing.sentencesHeard(pair, it, 1.0f) })
        assertEquals(1, WalkingAidPacing.sentencesHeard(pair, 900L, 2.0f))
    }

    @Test
    fun setAndGetCaptureIntervalSeconds() {
        WalkingAidPreferences.setCaptureIntervalSeconds(context, 10)
        assertEquals(10, WalkingAidPreferences.getCaptureIntervalSeconds(context))

        // Clamped to range
        WalkingAidPreferences.setCaptureIntervalSeconds(context, 1)
        assertTrue(WalkingAidPreferences.getCaptureIntervalSeconds(context) >= 2)

        WalkingAidPreferences.setCaptureIntervalSeconds(context, 100)
        assertTrue(WalkingAidPreferences.getCaptureIntervalSeconds(context) <= 60)
    }

    @Test
    fun setAndGetImageHistoryMaxCount() {
        WalkingAidPreferences.setImageHistoryMaxCount(context, 100)
        assertEquals(100, WalkingAidPreferences.getImageHistoryMaxCount(context))

        // Clamped to range
        WalkingAidPreferences.setImageHistoryMaxCount(context, 5)
        assertTrue(WalkingAidPreferences.getImageHistoryMaxCount(context) >= 10)

        WalkingAidPreferences.setImageHistoryMaxCount(context, 500)
        assertTrue(WalkingAidPreferences.getImageHistoryMaxCount(context) <= 200)
    }

    @Test
    fun getImageDescriptionModelOverrideReturnsNullForLocal() {
        WalkingAidPreferences.setImageDescriptionSource(context, "local")
        assertNull(WalkingAidPreferences.getImageDescriptionModelOverride(context))
    }

    @Test
    fun aStoredCloudVisionChoiceIsIgnored() {
        // Owner, 2026-12-03: Walking Aid's detection and depth stay on the phone (only questions may use the cloud).
        WalkingAidPreferences.setImageDescriptionSource(context, "cloud")
        WalkingAidPreferences.setImageDescriptionCloudModelId(context, "deepseek/deepseek-v4-flash")
        WalkingAidPreferences.setDepthSource(context, "cloud")
        WalkingAidPreferences.setDepthCloudModelId(context, "deepseek/deepseek-v4-flash")
        assertEquals("local", WalkingAidPreferences.getImageDescriptionSource(context))
        assertEquals("local", WalkingAidPreferences.getDepthSource(context))
        assertNull(WalkingAidPreferences.getImageDescriptionModelOverride(context))
        assertNull(WalkingAidPreferences.getDepthModelOverride(context))
    }

    @Test
    fun getDepthModelOverrideReturnsNullForLocal() {
        WalkingAidPreferences.setDepthSource(context, "local")
        assertNull(WalkingAidPreferences.getDepthModelOverride(context))
    }

    @Test
    fun aDeclinedModelOfferStaysDeclinedForThatModelOnly() {
        assertFalse(WalkingAidModelOffers.declined(context, "depth-v2"))
        WalkingAidModelOffers.decline(context, "depth-v2")
        WalkingAidModelOffers.decline(context, "depth-v2")
        assertTrue(WalkingAidModelOffers.declined(context, "depth-v2"))
        assertFalse("a newer model is offered once more", WalkingAidModelOffers.declined(context, "depth-v3"))
    }
}
