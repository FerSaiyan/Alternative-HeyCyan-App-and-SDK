package com.fersaiyan.cyanbridge.shared.localmodels

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The weak-phone setup screen and its routing (owner 2026-12-08). */
class WeakPhoneTest {
    private val ready = LocalModelReadiness.Ready
    private val cloud = WeakPhoneChoice.CLOUD
    private val local = WeakPhoneChoice.LOCAL

    @Test
    fun onlyATooSlowPhoneWithoutAnAnswerSeesTheScreen() {
        assertTrue(WeakPhone.shouldPrompt("too_slow", hasPhotoTime = true, choice = null))
        // slow_photos is only logged (its text is not approved), as are ok and fast.
        assertFalse(WeakPhone.shouldPrompt("slow_photos", hasPhotoTime = true, choice = null))
        assertFalse(WeakPhone.shouldPrompt("ok", hasPhotoTime = true, choice = null))
        assertFalse(WeakPhone.shouldPrompt(null, hasPhotoTime = true, choice = null))
        // Answered once: never again (Settings > Local models changes it).
        assertFalse(WeakPhone.shouldPrompt("too_slow", hasPhotoTime = true, choice = cloud))
        assertFalse(WeakPhone.shouldPrompt("too_slow", hasPhotoTime = true, choice = local))
        // The approved text needs both times.
        assertFalse(WeakPhone.shouldPrompt("too_slow", hasPhotoTime = false, choice = null))
        // The Settings line: too slow, or a choice to change.
        assertTrue(WeakPhone.showsSettingsLine("too_slow", null))
        assertTrue(WeakPhone.showsSettingsLine("fast", local))
        assertFalse(WeakPhone.showsSettingsLine("slow_photos", null))
    }

    @Test
    fun cloudChoiceSendsQuestionsToFreeCloudUntilTheDailyLimit() {
        // "Use free cloud questions": an installed model no longer answers while today's free questions last.
        assertTrue(FreeCloudFallback.routes(ready, cloud, limitReachedToday = false))
        assertTrue(FreeCloudFallback.routes(LocalModelReadiness.Preparing, cloud, limitReachedToday = false))
        // The 10 are used up: the installed model answers for the rest of the UTC day.
        assertFalse(FreeCloudFallback.routes(ready, cloud, limitReachedToday = true))
        assertTrue(FreeCloudFallback.answersLocallyAfterLimit(ready, cloud))
        // "Use the on-phone AI anyway" and no answer: unchanged.
        assertFalse(FreeCloudFallback.routes(ready, local, limitReachedToday = false))
        assertFalse(FreeCloudFallback.routes(ready, null, limitReachedToday = false))
        assertFalse(FreeCloudFallback.answersLocallyAfterLimit(ready, local))
        // No usable model: free cloud whatever the choice, and the limit brings the download offer, not local answers.
        assertTrue(FreeCloudFallback.routes(LocalModelReadiness.NotSelected, local, limitReachedToday = true))
        assertTrue(FreeCloudFallback.routes(LocalModelReadiness.Unsupported, null, limitReachedToday = false))
        assertFalse(FreeCloudFallback.answersLocallyAfterLimit(LocalModelReadiness.NotSelected, cloud))
        assertFalse(FreeCloudFallback.answersLocallyAfterLimit(null, cloud))
    }

    @Test
    fun theScreenRoundsThePredictedTimes() {
        // moto g05 (4 GB, too_slow): voice 5.8 s, photo 40.5 s.
        assertEquals(6, WeakPhone.voiceSeconds(5_800))
        assertEquals(40, WeakPhone.photoSeconds(40_500))
        assertEquals(1, WeakPhone.voiceSeconds(300))
        assertEquals(8, WeakPhone.photoSeconds(7_600))
        assertEquals(55, WeakPhone.photoSeconds(57_000))
        assertEquals(70, WeakPhone.photoSeconds(74_000))
        assertEquals(4, WeakPhone.ramGb(4.0))
        assertEquals(cloud, WeakPhoneChoice.fromKey("cloud"))
        assertEquals(local, WeakPhoneChoice.fromKey("local"))
        assertNull(WeakPhoneChoice.fromKey(""))
    }

    @Test
    fun setupWarnsWhenAVoiceOrPhotoAnswerTakesOverTenSeconds() {
        val e = ModelExpectation(modelName = "Gemma 4 E2B", downloadBytes = 2_600_000_000, voiceMs = 3_900, photoMs = 16_400)
        assertTrue(SpeedWarning.shouldWarn(e, choice = null))
        assertTrue(SpeedWarning.shouldWarn(e.copy(voiceMs = 10_500, photoMs = null), choice = null))
        assertFalse(SpeedWarning.shouldWarn(e.copy(photoMs = 10_000), choice = null))
        // Answered already (weak-phone screen, Settings, an earlier setup) or nothing known: "What to expect" instead.
        assertFalse(SpeedWarning.shouldWarn(e, cloud))
        assertFalse(SpeedWarning.shouldWarn(e.copy(voiceMs = null, photoMs = null), null))
        assertFalse(SpeedWarning.shouldWarn(null, null))
    }
}
