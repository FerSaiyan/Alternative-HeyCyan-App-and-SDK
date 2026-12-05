package com.fersaiyan.cyanbridge.plugins.walkingaid

import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.agent.ProSubscriptionPrefs
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WalkingAidReadinessCheckerTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before
    fun setUp() {
        WalkingAidPreferences.setMode(context, WalkingAidMode.WALKING)
        ProSubscriptionPrefs.clearEntitlement(context)
        WalkingAidPreferences.setImageDescriptionSource(context, "local")
        WalkingAidPreferences.setYoloModelType(context, WalkingAidPreferences.MODEL_TYPE_YOLO11)
        WalkingAidPreferences.setDepthEnabled(context, true)
        WalkingAidPreferences.setDepthSource(context, "local")
        WalkingAidPreferences.setStateModelSource(context, "local")
        File(context.filesDir, "yolo11n_float16.tflite").delete()
    }

    @Test
    fun exploreRequiresOnlyDetectorEvenWithSavedCloudSettings() {
        WalkingAidPreferences.setMode(context, WalkingAidMode.EXPLORE)
        WalkingAidPreferences.setImageDescriptionSource(context, "cloud")
        WalkingAidPreferences.setDepthSource(context, "cloud")
        val detector = File(context.filesDir, "yolo11n_float16.tflite")
        detector.writeBytes(ByteArray(1024))
        try {
            val readiness = WalkingAidReadinessChecker.checkReadiness(context)
            assertTrue(readiness.isReady)
            assertFalse(readiness.requiresProForCloud)
        } finally {
            detector.delete()
        }
    }

    @Test
    fun checkReadiness_returnsNotReady_whenLocalAssetsMissing() {
        val readiness = WalkingAidReadinessChecker.checkReadiness(context)
        assertFalse(readiness.isReady)
        assertFalse(readiness.yoloReady)
        assertFalse(readiness.depthReady)
        assertTrue(readiness.llmReady)
        assertTrue(readiness.missingDetails.isNotEmpty())
    }

    @Test
    fun checkReadiness_storedCloudChoiceNeedsNoPro() {
        // A "cloud" choice saved by an older version is ignored: Walking Aid's vision is local only now.
        File(context.filesDir, "yolo11n_float16.tflite").writeBytes(ByteArray(1024))
        WalkingAidPreferences.setImageDescriptionSource(context, "cloud")
        WalkingAidPreferences.setDepthSource(context, "cloud")
        val readiness = WalkingAidReadinessChecker.checkReadiness(context)
        assertFalse(readiness.requiresProForCloud)
        assertTrue(readiness.yoloReady)
    }

    @Test
    fun checkReadiness_cloudEnrichmentStillRequiresLocalSafetyDetector() {
        ProSubscriptionPrefs.setSubscribed(context, true)
        ProSubscriptionPrefs.setExpiresAt(context, System.currentTimeMillis() + 86400000L)
        WalkingAidPreferences.setImageDescriptionSource(context, "cloud")
        WalkingAidPreferences.setDepthEnabled(context, false)

        val readiness = WalkingAidReadinessChecker.checkReadiness(context)

        assertFalse(readiness.isReady)
        assertFalse(readiness.yoloReady)
        assertFalse(readiness.requiresProForCloud)
    }

    @Test
    fun checkReadiness_doesNotRequireSceneLlm() {
        WalkingAidPreferences.setDepthEnabled(context, false)
        val detector = File(context.filesDir, "yolo11n_float16.tflite")
        detector.writeBytes(ByteArray(1024))

        try {
            val readiness = WalkingAidReadinessChecker.checkReadiness(context)

            assertTrue(readiness.isReady)
            assertTrue(readiness.yoloReady)
            assertTrue(readiness.depthReady)
            assertTrue(readiness.llmReady)
            assertTrue(readiness.missingDetails.isEmpty())
        } finally {
            detector.delete()
        }
    }
}
