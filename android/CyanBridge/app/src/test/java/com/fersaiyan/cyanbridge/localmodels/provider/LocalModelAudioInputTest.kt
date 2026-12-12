package com.fersaiyan.cyanbridge.localmodels.provider

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtMediaSupport
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtMediaSupportCache
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtModelProbe
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelRuntime
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Spoken questions read a decided audio capability: no probe at question time, STT only for models that can't hear. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = android.app.Application::class)
class LocalModelAudioInputTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    /** One entry per probe: true when it ran on the main thread. */
    private val probes = CopyOnWriteArrayList<Boolean>()

    @Before fun setUp() {
        LiteRtMediaSupportCache.clearForTest()
        LocalModelAudioInput.clearForTest()
        LiteRtMediaSupportCache.probe = {
            probes += Looper.getMainLooper().isCurrentThread
            LiteRtMediaSupport(audio = true, vision = true)
        }
    }

    @After fun tearDown() {
        LiteRtMediaSupportCache.probe = { LiteRtModelProbe.mediaSupport(it) }
        LiteRtMediaSupportCache.clearForTest()
        LocalModelAudioInput.clearForTest()
    }

    @Test fun gemma4SelectedSendsAudioToTheModelWithoutAProbe() {
        install("gemma4-e2b-it-litert")
        settle()
        probes.clear()

        assertTrue(LocalModelsProvider.hasLocalAudioModel(context))
        settle()
        assertTrue("no probe at question time", probes.isEmpty())
    }

    @Test fun qwenSelectedTakesSpeechToText() {
        install("qwen3.5-0.8b-litert")
        settle()
        probes.clear()

        assertFalse(LocalModelsProvider.hasLocalAudioModel(context))
        settle()
        assertTrue(probes.isEmpty())
    }

    @Test fun importedUnknownModelIsProbedAtSelectionOffTheMainThread() {
        val file = File(LocalModelStorageRepository.modelsDir(context).apply { mkdirs() }, "my-finetune.litertlm")
            .apply { writeText("bundle") }
        val imported = LocalModelStorageRepository.registerImportedModel(context, "My fine-tune", file)
        // An imported LiteRT package runs once its runtime is set to LiteRT (Configure Local Models).
        LocalModelSettingsRepository.saveForModel(
            context,
            imported.id,
            LocalModelSettingsRepository.getForModel(context, imported.id).copy(modelRuntime = LocalModelRuntime.LITERT),
        )
        settle()

        assertEquals("probed once, at selection, off the main thread", listOf(false), probes.toList())
        assertTrue(LocalModelsProvider.hasLocalAudioModel(context))
        assertEquals("the question reads the cached result", 1, probes.size)
    }

    @Test fun catalogAndRuntimeDecide() {
        fun decide(id: String, file: String, runtime: LocalModelRuntime = LocalModelRuntime.LITERT, withoutAudio: Boolean = false) =
            LocalModelAudioInput.decide(
                entry = LocalModelCatalogRepository.findById(id),
                fileName = file,
                runtime = runtime,
                loadedWithoutAudio = withoutAudio,
                hasProjector = { true },
                probedAudio = { error("catalog models are never probed") },
            )
        assertTrue(decide("gemma4-e2b-it-litert", "gemma-4-E2B-it.litertlm"))
        assertTrue(decide("gemma4-e4b-it-litert", "gemma-4-E4B-it.litertlm"))
        assertFalse(decide("qwen3.5-2b-litert", "qwen.litertlm"))
        assertFalse(decide("qwen3.5-0.8b-q4", "qwen.gguf", LocalModelRuntime.LLAMA_CPP))
        // NPU builds: v3mm carries the audio section; the older text-only v3 and the unverified Tensor G5 build don't.
        assertTrue(decide("gemma4-e2b-it-npu", "gemma-4-E2B-it-v3mm_Qualcomm_SM8650.litertlm"))
        assertTrue(decide("gemma4-e2b-it-npu", "gemma-4-E2B-it-v3mm_MediaTek_MT6989.litertlm"))
        assertFalse(decide("gemma4-e2b-it-npu", "gemma-4-E2B-it-v3_Qualcomm_SM8650.litertlm"))
        assertFalse(decide("gemma4-e2b-it-npu", "gemma-4-E2B-it_Google_Tensor_G5.litertlm"))
        // What the runtime knows: a remote server, or an engine loaded without its audio encoder.
        assertFalse(decide("gemma4-e2b-it-litert", "gemma-4-E2B-it.litertlm", LocalModelRuntime.REMOTE_OPENAI))
        assertFalse(decide("gemma4-e2b-it-litert", "gemma-4-E2B-it.litertlm", withoutAudio = true))
    }

    private fun install(catalogId: String) {
        val entry = LocalModelCatalogRepository.findById(catalogId)!!
        val file = File(LocalModelStorageRepository.modelsDir(context).apply { mkdirs() }, entry.expectedFilename)
            .apply { writeText("bundle") }
        LocalModelStorageRepository.registerCatalogModel(context, entry, file, sha256 = "test")
    }

    /** Lets the IO prefetch started by a selection finish. */
    private fun settle() {
        val deadline = System.currentTimeMillis() + 2_000
        Thread.sleep(100)
        while (System.currentTimeMillis() < deadline && probes.isEmpty()) Thread.sleep(20)
        Thread.sleep(100)
    }
}
