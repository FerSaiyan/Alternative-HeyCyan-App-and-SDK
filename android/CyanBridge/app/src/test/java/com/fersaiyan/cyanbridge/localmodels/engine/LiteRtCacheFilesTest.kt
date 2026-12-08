package com.fersaiyan.cyanbridge.localmodels.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.localmodels.device.ModelLoadStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** LiteRT-LM caches moved from cacheDir (cleared by Android) to noBackupFilesDir (owner 2026-12-07). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = android.app.Application::class)
class LiteRtCacheFilesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    // Names LiteRT-LM 0.20 wrote on Device Run (and its GPU serialization naming).
    private val e2bCaches = listOf(
        "gemma-4-E2B-it.litertlm_1796626338_2588147712.xnnpack_cache",
        "gemma-4-E2B-it.litertlm_1796626338_2588147712.vision_encoder.xnnpack_cache",
        "gemma-4-E2B-it.litertlm_1796626338_2588147712.audio_adapter.xnnpack_cache",
        "gemma-4-E2B-it.litertlm_1796626338_2588147712_mldrift_program_cache.bin",
        "gemma-4-E2B-it.litertlm_1796626338_2588147712_mldrift_weight_cache.bin",
        "gemma-4-E2B-it.litertlm.vision_encoder_1796626338_2588147712_mldrift_program_cache.bin",
    )
    private val otherFiles = listOf("question_photo.jpg", "recording.wav", "gemma-4-E2B-it.litertlm", "notes.litertlm.txt.bak", "gemma-4-E2B-it.litertlm.part")

    @Test fun recognisesLiteRtCacheNamesOnly() {
        e2bCaches.forEach { assertTrue(it, LiteRtCacheFiles.isCacheFile(it)) }
        assertTrue(LiteRtCacheFiles.isCacheFile(LiteRtCacheFiles.AUDIO_PRIME_FILE))
        assertFalse(LiteRtCacheFiles.isCacheFile("question_photo.jpg"))
        assertFalse(LiteRtCacheFiles.isCacheFile("recording.wav"))
        // The model file itself is never a cache file.
        assertFalse(LiteRtCacheFiles.isCacheFile("gemma-4-E2B-it.litertlm"))
        assertEquals("gemma-4-E2B-it.litertlm", LiteRtCacheFiles.modelPrefix(e2bCaches[0]))
        assertTrue(LiteRtCacheFiles.belongsTo(e2bCaches[3], "gemma-4-E2B-it.litertlm"))
        assertFalse(LiteRtCacheFiles.belongsTo(e2bCaches[3], "gemma-4-E4B-it.litertlm"))
        assertNull(LiteRtCacheFiles.modelPrefix("plain.txt"))
    }

    @Test fun firstUseDeletesTheOldCopiesOnceAndNothingElse() {
        val cache = context.cacheDir.apply { mkdirs() }
        (e2bCaches + LiteRtCacheFiles.AUDIO_PRIME_FILE + otherFiles).forEach { File(cache, it).writeText("x") }
        val benchmarkDir = File(cache, "local-model-benchmark/conversation-mtp-off").apply { mkdirs() }
        File(benchmarkDir, e2bCaches[0]).writeText("x")

        val dir = LiteRtCacheFiles.dir(context)
        assertEquals(File(context.noBackupFilesDir, LiteRtCacheFiles.DIR_NAME), dir)
        assertTrue(dir.isDirectory)
        e2bCaches.forEach { assertFalse(it, File(cache, it).exists()) }
        otherFiles.forEach { assertTrue(it, File(cache, it).exists()) }
        assertTrue("subdirectories are left alone", File(benchmarkDir, e2bCaches[0]).exists())

        // Once: a cache file written to cacheDir later (an old build) is not looked for again on every load.
        File(cache, e2bCaches[0]).writeText("x")
        LiteRtCacheFiles.dir(context)
        assertTrue(File(cache, e2bCaches[0]).exists())
    }

    @Test fun storageGateSeesTheNewLocationAndDeletionCoversIt() {
        val dir = LiteRtCacheFiles.dir(context)
        e2bCaches.forEach { File(dir, it).writeText("x") }
        File(dir, "gemma-4-E4B-it.litertlm_1_2.xnnpack_cache").writeText("x")
        assertTrue(ModelLoadStorage.cachePresent(dir.list()!!.toList(), "gemma-4-E2B-it.litertlm"))

        // A load that writes a GPU weight cache needs that file too (Mali; Adreno with the weight cache on).
        assertTrue(ModelLoadStorage.cachePresent(listOf(e2bCaches[0]), "gemma-4-E2B-it.litertlm"))
        assertFalse(ModelLoadStorage.cachePresent(listOf(e2bCaches[0]), "gemma-4-E2B-it.litertlm", gpuWeightCache = true))
        assertTrue(ModelLoadStorage.cachePresent(listOf(e2bCaches[4]), "gemma-4-E2B-it.litertlm", gpuWeightCache = true))
        assertEquals((2_588_147_712L * 0.80).toLong(), ModelLoadStorage.cacheBytes(2_588_147_712L, gpuWeightCache = true))
        assertEquals(ModelLoadStorage.Decision.LOAD_WITHOUT_CACHE,
            ModelLoadStorage.decide(freeBytes = 2_000_000_000L, modelBytes = 2_588_147_712L, writesCache = true, cachePresent = false, gpuWeightCache = true))
        assertEquals(ModelLoadStorage.Decision.LOAD,
            ModelLoadStorage.decide(freeBytes = 2_000_000_000L, modelBytes = 2_588_147_712L, writesCache = true, cachePresent = false))

        // Model deletion removes that model's caches only.
        assertEquals(e2bCaches.size, LiteRtCacheFiles.deleteFor(context, "gemma-4-E2B-it.litertlm"))
        assertFalse(ModelLoadStorage.cachePresent(dir.list()!!.toList(), "gemma-4-E2B-it.litertlm"))
        assertTrue(File(dir, "gemma-4-E4B-it.litertlm_1_2.xnnpack_cache").exists())

        // "Clear local data" removes every cache.
        File(dir, LiteRtCacheFiles.AUDIO_PRIME_FILE).writeText("x")
        assertEquals(2, LiteRtCacheFiles.deleteAll(context))
        assertTrue(dir.list()!!.all { it == ".moved_from_cache_dir" })
    }
}
