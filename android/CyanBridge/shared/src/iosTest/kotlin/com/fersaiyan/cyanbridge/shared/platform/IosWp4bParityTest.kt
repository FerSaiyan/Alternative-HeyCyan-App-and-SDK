package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingStep
import com.fersaiyan.cyanbridge.shared.ui.onboarding.onboardingSteps
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** iOS parts of the Android 2.6.1 parity work that run without the UI. */
class IosWp4bParityTest {
    @Test
    fun guideAssetsKeepPlainFileNamesAndHashTheRest() {
        assertEquals("photo_9f2c.mp4", IosGlassesGuideRepository.assetFileName("https://cdn.example.com/g/photo_9f2c.mp4?v=2", "mp4"))
        val hashed = IosGlassesGuideRepository.assetFileName("https://cdn.example.com/g/../../etc/passwd", "png")
        assertTrue(hashed.matches(Regex("[0-9a-f]{16}\\.png")), hashed)
        assertEquals(hashed, IosGlassesGuideRepository.assetFileName("https://cdn.example.com/g/../../etc/passwd", "png"))
        // A name with the wrong extension is hashed too.
        assertTrue(IosGlassesGuideRepository.assetFileName("https://cdn.example.com/still.jpg", "png").endsWith(".png"))
    }

    @Test
    fun guideFoldersAndUrlsAreSafe() {
        assertEquals("1A2B_C3D4_EF", IosGlassesGuideRepository.macKey("1a2b-c3d4-ef"))
        assertEquals("unknown", IosGlassesGuideRepository.macKey("  "))
        assertTrue(IosGlassesGuideRepository.isAllowedAssetUrl("https://cdn.example.com/a.mp4"))
        assertFalse(IosGlassesGuideRepository.isAllowedAssetUrl("http://cdn.example.com/a.mp4"))
        assertFalse(IosGlassesGuideRepository.isAllowedAssetUrl("https:///a.mp4"))
    }

    @Test
    fun syncGoesOnWithoutAskingWhenTheBatteryIsFineOrTheReadingIsOld() = runBlocking {
        val now = 1_000_000_000L
        assertTrue(IosLowBatteryWarning.confirmOrCancel(percent = 80, charging = false, readAtMs = now, nowMs = now))
        // Charging glasses start Wi-Fi at any level.
        assertTrue(IosLowBatteryWarning.confirmOrCancel(percent = 5, charging = true, readAtMs = now, nowMs = now))
        // A reading older than 10 minutes is not trusted.
        assertTrue(IosLowBatteryWarning.confirmOrCancel(percent = 5, charging = false, readAtMs = now - 11 * 60_000L, nowMs = now))
        assertTrue(IosLowBatteryWarning.confirmOrCancel(percent = null, charging = null, readAtMs = 0L, nowMs = now))
    }

    @Test
    fun setupHasAndroidsOptionalFeaturesStepUnlessPluginsAreComingSoon() {
        val steps = onboardingSteps(iosOnboardingFeatures())
        assertEquals(!IOS_PLUGINS_COMING_SOON, OnboardingStep.OPTIONAL_FEATURES in steps)
        assertEquals(OnboardingStep.GLASSES_CONNECTION, steps.first())
        assertEquals(OnboardingStep.FINISH, steps.last())
        val withPlugins = onboardingSteps(iosOnboardingFeatures().copy(pluginsTab = true))
        assertTrue(withPlugins.indexOf(OnboardingStep.VOICE_QUESTIONS) < withPlugins.indexOf(OnboardingStep.OPTIONAL_FEATURES))
    }
}
