package com.fersaiyan.cyanbridge.localmodels.session

import com.fersaiyan.cyanbridge.localmodels.engine.EngineLoadConfig
import com.fersaiyan.cyanbridge.localmodels.engine.EngineLoadResult
import com.fersaiyan.cyanbridge.localmodels.engine.GenerationConfig
import com.fersaiyan.cyanbridge.localmodels.engine.GenerationResult
import com.fersaiyan.cyanbridge.localmodels.engine.LocalInferenceEngine
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hasLoadedModel() stayed true after unload(): unload keeps the engine object, and the old check only asked for one. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = android.app.Application::class)
class LocalChatSessionLoadedStateTest {
    private class FakeEngine : LocalInferenceEngine {
        var loaded = true
        override suspend fun loadModel(modelPath: String, config: EngineLoadConfig): EngineLoadResult {
            loaded = true
            return EngineLoadResult(LocalComputeBackend.CPU, 0)
        }
        override suspend fun unloadModel() { loaded = false }
        override suspend fun generate(config: GenerationConfig, onToken: (String) -> Unit) = GenerationResult("", 0)
        override suspend fun cancelGeneration() = Unit
        override suspend fun tokenizeCount(text: String) = 0
        override fun isModelLoaded() = loaded
        override fun loadedModelPath(): String? = null
    }

    @After fun tearDown() = runBlocking { LocalChatSessionManager.installLoadedEngineForTest(null, null) }

    @Test fun falseAfterUnloadAlthoughTheEngineObjectStays() = runBlocking {
        val engine = FakeEngine()
        LocalChatSessionManager.installLoadedEngineForTest(engine, "gemma")
        assertTrue(LocalChatSessionManager.hasLoadedModel())
        LocalChatSessionManager.unload()
        assertFalse(engine.loaded)
        assertFalse(LocalChatSessionManager.hasLoadedModel())
    }

    @Test fun falseWhenTheEngineHoldsNoModel() = runBlocking {
        val engine = FakeEngine().apply { loaded = false }
        // e.g. a failed load into a fresh engine object
        LocalChatSessionManager.installLoadedEngineForTest(engine, "gemma")
        assertFalse(LocalChatSessionManager.hasLoadedModel())
        LocalChatSessionManager.installLoadedEngineForTest(null, null)
        assertFalse(LocalChatSessionManager.hasLoadedModel())
    }
}
