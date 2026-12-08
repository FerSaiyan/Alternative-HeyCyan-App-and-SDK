package com.fersaiyan.cyanbridge.localmodels

import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModels
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService
import com.fersaiyan.cyanbridge.localmodels.device.DeviceSnapshot
import com.fersaiyan.cyanbridge.localmodels.device.ModelLoadStorage
import com.fersaiyan.cyanbridge.localmodels.session.GpuInferenceFallback
import com.fersaiyan.cyanbridge.localmodels.settings.LocalBackendDefaults
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalGenerationSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.cancellation.CancellationException

/** Owner decisions 2026-12-07: Gemma 4 E2B on 4 GB phones (CPU), the load-time storage gate, SM8450's speaker model. */
class LowRamModelDefaultsTest {
    private val gb = 1_000_000_000L
    private val mb = 1024L * 1024L

    @Test
    fun liteRtModelsDefaultToTheCpuBelowEightGigabytes() {
        val e2b = LocalModelCatalogRepository.findById("gemma4-e2b-it-litert")
        // Phones report 3.75-3.9 GB; the rounded tier is what counts.
        assertEquals(4.0, DeviceSnapshot("arm64-v8a", listOf("arm64-v8a"), 3_810_000_000L, 0L, 8).ramTierGb, 0.0)
        assertEquals(LocalComputeBackend.CPU, LocalGenerationSettings.defaultsFor(e2b, ramGb = 4.0).computeBackend)
        assertEquals(LocalComputeBackend.CPU, LocalGenerationSettings.defaultsFor(e2b, ramGb = 3.0).computeBackend)
        assertEquals(LocalComputeBackend.CPU, LocalGenerationSettings.defaultsFor(e2b, ramGb = 6.0).computeBackend)
        assertEquals(LocalComputeBackend.GPU, LocalGenerationSettings.defaultsFor(e2b, ramGb = 8.0).computeBackend)
        // The one threshold (owner, 2026-12-07: CPU at 6 GB too).
        assertEquals(8.0, LocalBackendDefaults.GPU_DEFAULT_MIN_RAM_GB, 0.0)
        assertEquals(LocalComputeBackend.GPU, LocalGenerationSettings.defaultsFor(e2b, ramGb = 12.0).computeBackend)
        assertEquals("unknown RAM", LocalComputeBackend.GPU, LocalGenerationSettings.defaultsFor(e2b).computeBackend)
        // GGUF stays on the CPU and NPU packages on the NPU, whatever the RAM.
        assertEquals(LocalComputeBackend.CPU, LocalGenerationSettings.defaultsFor(LocalModelCatalogRepository.findById("qwen3.5-0.8b-q4"), ramGb = 12.0).computeBackend)
        assertEquals(LocalComputeBackend.NPU_EXPERIMENTAL, LocalGenerationSettings.defaultsFor(LocalModelCatalogRepository.findById("gemma4-e2b-it-npu"), ramGb = 4.0).computeBackend)
    }

    @Test
    fun aBackendTheUserPickedIsKeptAndADefaultFollowsTheCurrentOne() {
        val d = LocalBackendDefaults
        assertEquals(LocalComputeBackend.GPU, d.resolve(LocalComputeBackend.GPU, explicit = true, default = LocalComputeBackend.CPU))
        assertEquals(LocalComputeBackend.CPU, d.resolve(LocalComputeBackend.GPU, explicit = false, default = LocalComputeBackend.CPU))
        assertEquals(LocalComputeBackend.CPU, d.resolve(null, explicit = true, default = LocalComputeBackend.CPU))
    }

    @Test
    fun gemmaE2bIsAllowedAndRecommendedFromTheFourGigabyteTier() {
        val e2b = LocalModelCatalogRepository.findById("gemma4-e2b-it-litert")!!
        val snapshot = DeviceSnapshot("arm64-v8a", listOf("arm64-v8a"), 3_810_000_000L, 40L * gb, 8)
        assertTrue(DeviceCapabilityService.assess(snapshot, e2b, requireDownloadHeadroom = true).supported)
        assertEquals("gemma4-e2b-it-litert", LocalModelCatalogRepository.recommendedStarterForRam(4.0)?.id)
    }

    @Test
    fun loadingNeedsOnlyWhatTheLoadWritesNotTheDownloadMinimum() {
        val e2b = LocalModelCatalogRepository.findById("gemma4-e2b-it-litert")!!
        // 4.4 GB free after the download (the 2026-12-05 emulator case): loads; the download check still wants more.
        val after = DeviceSnapshot("x86_64", listOf("x86_64"), 8L * gb, (4.4 * 1024 * mb).toLong(), 8)
        assertTrue(DeviceCapabilityService.assess(after, e2b, requireDownloadHeadroom = false, forLoad = true).supported)
        assertFalse(DeviceCapabilityService.assess(after, e2b, requireDownloadHeadroom = false).supported)
        val nearlyFull = after.copy(freeStorageBytes = 100 * mb)
        val blocked = DeviceCapabilityService.assess(nearlyFull, e2b, requireDownloadHeadroom = false, forLoad = true)
        assertFalse(blocked.supported)
        assertTrue(blocked.blockers.any { it.contains("free storage", ignoreCase = true) })
    }

    @Test
    fun weightCachesAreWrittenOnlyWhenTheyFitElseTheModelLoadsWithoutThem() {
        val s = ModelLoadStorage
        val e2b = 2_580_000_000L
        assertEquals(ModelLoadStorage.Decision.LOAD, s.decide(4_400L * mb, e2b, writesCache = true, cachePresent = false))
        assertEquals(ModelLoadStorage.Decision.LOAD_WITHOUT_CACHE, s.decide(800L * mb, e2b, writesCache = true, cachePresent = false))
        assertEquals(ModelLoadStorage.Decision.LOAD, s.decide(800L * mb, e2b, writesCache = true, cachePresent = true))
        assertEquals(ModelLoadStorage.Decision.LOAD, s.decide(800L * mb, e2b, writesCache = false, cachePresent = false))
        assertEquals(ModelLoadStorage.Decision.NOT_ENOUGH, s.decide(150L * mb, e2b, writesCache = true, cachePresent = true))
        // E2B's first CPU load wrote 788 + 217 + 91 MB.
        assertTrue(s.cacheBytes(e2b) >= (788L + 217 + 91) * mb)
        assertTrue(s.cachePresent(listOf("gemma-4-E2B-it.litertlm_text.xnnpack_cache"), "gemma-4-E2B-it.litertlm"))
        assertFalse(s.cachePresent(listOf("other.xnnpack_cache", "gemma-4-E2B-it.tmp"), "gemma-4-E2B-it.litertlm"))
    }

    @Test
    fun aGpuLoadWhoseFirstAnswerFailsMovesToTheCpuForThisBuild() {
        val f = GpuInferenceFallback
        assertTrue(f.shouldRetryOnCpu(liteRt = true, activeBackend = LocalComputeBackend.GPU, answeredSinceLoad = false, error = IllegalStateException("Failed to invoke the compiled model")))
        assertFalse(f.shouldRetryOnCpu(true, LocalComputeBackend.GPU, answeredSinceLoad = true, error = IllegalStateException()))
        assertFalse(f.shouldRetryOnCpu(true, LocalComputeBackend.CPU, false, IllegalStateException()))
        assertFalse(f.shouldRetryOnCpu(false, LocalComputeBackend.GPU, false, IllegalStateException()))
        assertFalse(f.shouldRetryOnCpu(true, LocalComputeBackend.GPU, false, CancellationException("stopped")))

        val stored = f.mark(f.mark("old@41", "gemma4-e2b-it-litert", 43), "qwen3.5-0.8b-litert", 43)
        assertTrue(f.isMarked(stored, "gemma4-e2b-it-litert", 43))
        assertTrue(f.isMarked(stored, "qwen3.5-0.8b-litert", 43))
        assertFalse("a new build tries the GPU again", f.isMarked(stored, "gemma4-e2b-it-litert", 44))
        assertFalse(stored.contains("old@41"))
        assertEquals(LocalComputeBackend.CPU, f.backendFor(LocalComputeBackend.GPU, marked = true))
        assertEquals(LocalComputeBackend.GPU, f.backendFor(LocalComputeBackend.GPU, marked = false))
        assertEquals(LocalComputeBackend.NPU_EXPERIMENTAL, f.backendFor(LocalComputeBackend.NPU_EXPERIMENTAL, marked = true))
    }

    @Test
    fun sm8450AndSa8295UseTheConv1RebuildOfTheNpuSpeakerModel() {
        for (soc in listOf("SM8450", "SA8295")) {
            val artifact = NpuArtifacts.find(NpuArtifacts.Model.WESPEAKER, LiteRtNpuSupport.Vendor.QUALCOMM, soc)!!
            // A new file name: phones with the old (slow) file download this one instead of reusing it.
            assertEquals("wespeaker_2s_fp32_c1conv_Qualcomm_$soc.tflite", artifact.localName)
            assertEquals(14_034_496L, artifact.bytes)
            assertTrue(artifact.url.endsWith("/qualcomm/$soc/wespeaker_2s_fp32_c1conv_Qualcomm_${soc}_apply_plugin.tflite"))
            // Same embedding variant as before and as the other Snapdragon builds, so the NPU template id is kept.
            assertEquals("wespeaker-npu-kaldifbanknpu", artifact.variant)
        }
        assertEquals(SpeakerModels.NPU_ID, SpeakerModels.GPU.id)
    }
}
