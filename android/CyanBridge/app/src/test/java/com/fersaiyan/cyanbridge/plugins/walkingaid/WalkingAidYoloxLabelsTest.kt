package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.LiteRtVisionBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.NpuDType
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectionResult
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/** The YOLOX walking detector's labels through the rest of Walking Aid: names, plurals, Explore, warnings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WalkingAidYoloxLabelsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun setUp() {
        WalkingAidWarningEngine.reset()
    }

    @Test
    fun labelsKeepTheCocoNamesTheAppAlreadyUses() {
        val labels = WalkingAidYoloxModels.LABELS
        assertEquals(40, labels.size)
        // Reader (car / truck / bus), tracker and Explore logic key on these exact strings.
        listOf("person", "car", "truck", "bus", "bicycle", "motorcycle", "dog", "traffic light", "stop sign",
            "fire hydrant", "bench", "chair", "couch", "bed", "toilet", "sink", "refrigerator", "tv", "potted plant")
            .forEach { assertTrue(it, it in labels) }
        assertTrue(labels.none { '_' in it })
        assertEquals("traffic cone", WalkingAidYoloxModels.label(19))
        assertEquals("object", WalkingAidYoloxModels.label(40))
    }

    @Test
    fun everyLabelHasItsOwnPluralInEveryLanguage() {
        val unknown = R.plurals.walking_aid_object_unknown
        WalkingAidYoloxModels.LABELS.forEach { label ->
            assertNotEquals(label, unknown, WalkingAidSceneFormatter.labelResource(label))
        }
        for (tag in listOf("en", "de", "es", "fr", "it", "ko", "pt-BR", "ru", "zh-CN")) {
            val localized = context.createConfigurationContext(
                Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) },
            )
            val generic = localized.resources.getQuantityString(unknown, 1)
            WalkingAidYoloxModels.LABELS.forEach { label ->
                for (count in listOf(1, 2, 5)) {
                    val word = localized.resources.getQuantityString(WalkingAidSceneFormatter.labelResource(label), count)
                    assertTrue("$tag $label x$count", word.isNotBlank() && word != generic)
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "en")
    fun formatsTheNewClassFamilies() {
        fun say(label: String, position: String, count: Int = 1) =
            WalkingAidSceneFormatter.format(context, ExploreObjectGroup(label, position, count))
        assertEquals("stairs ahead.", say("stairs", "center")) // level change
        assertEquals("2 flights of stairs ahead.", say("stairs", "center", 2))
        assertEquals("pole on your left.", say("pole", "left")) // path obstacle
        assertEquals("3 traffic cones ahead.", say("traffic cone", "center", 3))
        assertEquals("crosswalk ahead.", say("crosswalk", "center")) // wayfinding
        assertEquals("tactile paving on your right.", say("tactile paving", "right"))
        assertEquals("bus stop on your right.", say("bus stop", "right"))
        assertEquals("elevator ahead.", say("elevator", "center")) // indoor
        assertEquals("2 tables on your left.", say("table", "left", 2))
    }

    @Test
    @Config(qualifiers = "pt-rBR")
    fun portugueseWordsForTheNewClasses() {
        context.getSharedPreferences("app_language", Context.MODE_PRIVATE).edit()
            .putString("selected_language", "PORTUGUESE_BRAZIL").apply()
        assertEquals("faixa de pedestres à sua frente.",
            WalkingAidSceneFormatter.format(context, ExploreObjectGroup("crosswalk", "center", 1)))
        assertEquals("2 postes à sua frente.", WalkingAidSceneFormatter.format(context, ExploreObjectGroup("pole", "center", 2)))
    }

    @Test
    @Config(qualifiers = "en")
    fun fixedObstaclesAheadAreNamedNotSaidToApproach() {
        // The box of a pole grows as the wearer walks towards it: "Pole ahead.", not "pole approaching".
        val pole = DetectedObject("pole", 0.8f, NormalizedBox(0.45f, 0.1f, 0.52f, 0.95f), "center", approaching = true, trackId = 1)
        val decision = WalkingAidWarningEngine.evaluate(DetectionResult(listOf(pole)), null, "", 1_000_000, 1_000_000)
        assertTrue(decision.shouldWarn)
        assertEquals("obstacle", decision.kind)
        assertEquals("Pole ahead.", WalkingAidSceneFormatter.warning(context, decision))

        val stairs = DetectedObject("stairs", 0.8f, NormalizedBox(0.2f, 0.5f, 0.8f, 1f), "center", trackId = 2)
        val stairsDecision = WalkingAidWarningEngine.evaluate(DetectionResult(listOf(stairs)), null, "", 1_010_000, 1_010_000)
        assertEquals("Stairs ahead.", WalkingAidSceneFormatter.warning(context, stairsDecision))

        // A car coming at the wearer keeps the urgent wording.
        val car = DetectedObject("car", 0.8f, NormalizedBox(0.3f, 0.3f, 0.7f, 0.9f), "center", approaching = true, trackId = 3,
            timeToCollisionSeconds = 2f)
        val carDecision = WalkingAidWarningEngine.evaluate(DetectionResult(listOf(car)), null, "", 1_020_000, 1_020_000)
        assertEquals("approaching", carDecision.kind)

        // Street furniture that does not block the path is not a warning.
        val tree = DetectedObject("tree", 0.8f, NormalizedBox(0.3f, 0.0f, 0.7f, 0.9f), "center", trackId = 4)
        assertFalse(WalkingAidWarningEngine.evaluate(DetectionResult(listOf(tree)), null, "", 1_030_000, 1_030_000).shouldWarn)
    }

    @Test
    fun exploreSaysStreetFurnitureOnlyWhenItIsInTheWay() {
        val engine = WalkingAidExploreEngine()
        fun frame(vararg objects: DetectedObject) = DetectionResult(objects.toList())
        val farPole = DetectedObject("pole", 0.9f, NormalizedBox(0.05f, 0.2f, 0.1f, 0.5f), "left", trackId = 1)
        val streetLight = DetectedObject("street light", 0.9f, NormalizedBox(0.6f, 0.0f, 0.9f, 0.6f), "right", trackId = 2)
        val stairs = DetectedObject("stairs", 0.9f, NormalizedBox(0.4f, 0.6f, 0.6f, 0.8f), "center", trackId = 3)
        val chair = DetectedObject("chair", 0.9f, NormalizedBox(0.4f, 0.3f, 0.6f, 0.6f), "center", trackId = 4)
        engine.update(frame(farPole, streetLight, stairs, chair), 1_000, 1_000)
        engine.update(frame(farPole, streetLight, stairs, chair), 1_700, 1_700)
        val said = generateSequence { engine.nextAnnouncement(1_700)?.also(engine::complete) }.map { it.group.label }.toList()
        // Stairs before furniture; a far pole and street lights are not said.
        assertEquals(listOf("stairs", "chair"), said)

        val closePole = DetectedObject("pole", 0.9f, NormalizedBox(0.45f, 0.05f, 0.55f, 0.9f), "center", trackId = 5)
        engine.update(frame(closePole), 2_000, 2_000)
        engine.update(frame(closePole), 2_700, 2_700)
        assertEquals(ExploreObjectGroup("pole", "center", 1), engine.nextAnnouncement(2_700)?.group)
    }

    @Test
    fun yoloxIsOfferedOnceToInstallsThatOnlyHaveYolo11n() {
        val yolox = WalkingAidModelInstaller.installedFile(context, WalkingAidModelCatalog.defaultDetector)
        val yolo11 = WalkingAidModelInstaller.installedFile(context, WalkingAidModelCatalog.legacyDetector)
        try {
            // Fresh install: nothing to upgrade (the settings card offers YOLOX), and nothing runs yet.
            assertFalse(WalkingAidDetectorUpgrade.needed(context))
            assertNull(WalkingAidModelInstaller.activeDetector(context))
            // 2.5.x install with YOLO11n only: it keeps running YOLO11n and is offered YOLOX.
            yolo11.writeBytes(ByteArray(2048))
            assertEquals(WalkingAidModelCatalog.legacyDetector, WalkingAidModelInstaller.activeDetector(context))
            assertTrue(WalkingAidDetectorUpgrade.needed(context))
            // Downloaded: YOLOX runs, YOLO11n's file stays where it is, no more offer.
            yolox.writeBytes(ByteArray(2048))
            assertEquals(WalkingAidModelCatalog.defaultDetector, WalkingAidModelInstaller.activeDetector(context))
            assertFalse(WalkingAidDetectorUpgrade.needed(context))
            // Declined ("Not now" or back): never offered again for this model.
            yolox.delete()
            WalkingAidModelOffers.decline(context, WalkingAidModelCatalog.defaultDetector.id)
            assertFalse(WalkingAidDetectorUpgrade.needed(context))
        } finally {
            yolox.delete()
            yolo11.delete()
        }
    }

    @Test
    fun builtInNpuBuildsCoverTheDeviceTestedSocs() {
        val sm8650 = WalkingAidYoloxModels.npuArtifactFor(LiteRtNpuSupport.Vendor.QUALCOMM, "sm8650")!!
        assertEquals("yolox_s_walking_416_w8a16_Qualcomm_SM8650.tflite", sm8650.localName)
        assertTrue(sm8650.url.endsWith("/qualcomm/SM8650/yolox_s_walking_416_w8a16_Qualcomm_SM8650_apply_plugin.tflite"))
        assertEquals(NpuDType.INT16, sm8650.inputs.single().dtype)
        assertEquals(listOf(4, WalkingAidYoloxModels.CLASSES.size), sm8650.outputs.map { it.shape.last() })
        val mt6989 = WalkingAidYoloxModels.npuArtifactFor(LiteRtNpuSupport.Vendor.MEDIATEK, "MT6989")!!
        assertEquals(NpuDType.INT16, mt6989.inputs.single().dtype)
        val g5 = WalkingAidYoloxModels.npuArtifactFor(LiteRtNpuSupport.Vendor.GOOGLE_TENSOR, "Tensor_G5")!!
        assertEquals("yolox_s_walking_416_fp32_Google_Tensor_G5.tflite", g5.localName)
        assertEquals(listOf(NpuDType.FLOAT32, NpuDType.FLOAT32), g5.outputs.map { it.dtype })
        // Compile-only builds are not in the built-in list (they reach phones through the HF manifest once tested).
        assertNull(WalkingAidYoloxModels.npuArtifactFor(LiteRtNpuSupport.Vendor.MEDIATEK, "MT6991"))
        assertNull(WalkingAidYoloxModels.npuArtifactFor(LiteRtNpuSupport.Vendor.SAMSUNG, "E9965"))
        assertNull(WalkingAidYoloxModels.npuArtifactFor(LiteRtNpuSupport.Vendor.QUALCOMM, "SM8350"))
    }

    /** Without an NPU build, automatic tries the GPU (then the CPU), whatever processor the chat models use. */
    @Test fun automaticProcessorTriesNpuThenGpu() {
        assertEquals(LocalComputeBackend.NPU_EXPERIMENTAL, LiteRtVisionBackend.automaticBackend(npuInstalled = true))
        assertEquals(LocalComputeBackend.GPU, LiteRtVisionBackend.automaticBackend(npuInstalled = false))
    }
}
