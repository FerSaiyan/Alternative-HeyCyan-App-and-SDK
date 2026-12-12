package com.fersaiyan.cyanbridge.localagent.userfacts

import android.app.Application
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.localmodels.engine.EngineLoadConfig
import com.fersaiyan.cyanbridge.localmodels.engine.EngineLoadResult
import com.fersaiyan.cyanbridge.localmodels.engine.GenerationConfig
import com.fersaiyan.cyanbridge.localmodels.engine.GenerationResult
import com.fersaiyan.cyanbridge.localmodels.engine.LocalInferenceEngine
import com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyTimeouts
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.session.LocalGenerationPreemptedException
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalGenerationSettings
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelPerformanceProfile
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelRuntime
import com.fersaiyan.cyanbridge.shared.ai.BackgroundTextSkipped
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/** Local chat memory extraction waits until the model has been idle after its last reply (owner 2026-12-11). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = Application::class)
class DeferredChatMemoryTest {
    /** A generation runs until it is cancelled. */
    private class HoldingEngine : LocalInferenceEngine {
        @Volatile var running = false
        private val cancelled = CompletableDeferred<Unit>()
        override suspend fun loadModel(modelPath: String, config: EngineLoadConfig) = EngineLoadResult(LocalComputeBackend.CPU, 0)
        override suspend fun unloadModel() = Unit
        override suspend fun generate(config: GenerationConfig, onToken: (String) -> Unit): GenerationResult {
            running = true
            cancelled.await()
            running = false
            throw IllegalStateException("Task cancelled")
        }
        override suspend fun cancelGeneration() { cancelled.complete(Unit) }
        override suspend fun tokenizeCount(text: String) = 0
        override fun isModelLoaded() = true
        override fun loadedModelPath(): String? = "/test/m"
    }

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val idle = ResidencyTimeouts.BACKGROUND_JOB_IDLE_MS
    private val settings = LocalGenerationSettings(
        profile = LocalModelPerformanceProfile.BALANCED, temperature = 0.7, topP = 0.9, topK = 40, maxTokens = 64,
        repetitionPenalty = 1.0, contextSize = 4096, seed = 0, systemPromptOverride = "", templateOverrideId = null,
        experimentalStructuredJson = false, computeBackend = LocalComputeBackend.CPU, cpuThreads = 4, gpuLayers = 0,
        modelRuntime = LocalModelRuntime.LITERT,
    )
    private lateinit var engine: HoldingEngine

    @Before fun setUp() = runBlocking {
        // Past the "question under way" window of questions other tests asked on the shared session.
        ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
        engine = HoldingEngine()
        LocalChatSessionManager.installLoadedEngineForTest(engine, "m")
        ChatMemoryQueue.add(context, "chat-1", "2026-12-11", "I moved to Porto last week", "Nice!")
    }

    @After fun tearDown() = runBlocking {
        LocalChatSessionManager.installLoadedEngineForTest(null, null)
        ChatMemoryQueue.load(context).forEach { ChatMemoryQueue.remove(context, it) }
    }

    @Test fun waitsWhileAReplyRunsAndStartsTheTimerWhenTheUserStopsIt() = runBlocking(Dispatchers.Default) {
        val reply = async {
            runCatching {
                LocalChatSessionManager.streamGenerate(settings = settings, prompt = "chat", onToken = {},
                    requestPriority = LocalModelRequestPriority.HIGH, owner = LocalGenerationOwner.CHAT)
            }
        }
        withTimeout(5_000) { while (!engine.running) delay(5) }
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        // A reply is being generated: no timer, and the queue does not run.
        assertEquals(idle, DeferredChatMemory.msUntilDue())
        assertEquals(DeferredChatMemory.DrainResult.WAITING, DeferredChatMemory.drain(context, allowLoad = false) { error("ran during a reply") })

        ShadowSystemClock.advanceBy(Duration.ofMinutes(3))
        LocalChatSessionManager.cancelActiveGeneration(LocalGenerationOwner.CHAT) // the user's stop button
        assertTrue(reply.await().isFailure)
        val stoppedAt = SystemClock.elapsedRealtime()
        assertEquals(stoppedAt, LocalChatSessionManager.lastUseElapsedMs)
        assertEquals(idle, DeferredChatMemory.msUntilDue(stoppedAt))
        assertEquals(60_000L, DeferredChatMemory.msUntilDue(stoppedAt + idle - 60_000L))
        assertEquals(0L, DeferredChatMemory.msUntilDue(stoppedAt + idle))
    }

    @Test fun runsOnceIdleAndKeepsTheTurnsWhenAUserRequestStopsIt() = runBlocking {
        // Stopped by a user request: the batch stays queued.
        assertEquals(
            DeferredChatMemory.DrainResult.YIELDED,
            DeferredChatMemory.drain(context, allowLoad = false) { Result.failure(LocalGenerationPreemptedException()) },
        )
        assertEquals(1, ChatMemoryQueue.load(context).single().turns.size)
        // The local model is not ready: it waits (local turns never go to the cloud).
        assertEquals(
            DeferredChatMemory.DrainResult.WAITING,
            DeferredChatMemory.drain(context, allowLoad = false) { Result.failure(BackgroundTextSkipped("not ready")) },
        )
        assertEquals(1, ChatMemoryQueue.load(context).size)

        // Idle and free: the batch runs (one request for the chat's turns) and leaves the queue.
        ChatMemoryQueue.add(context, "chat-1", "2026-12-11", "My cat is called Miso", "Cute name.")
        val batches = mutableListOf<ChatMemoryQueue.Batch>()
        val result = DeferredChatMemory.drain(context, allowLoad = false) { batches += it; Result.success(ChatMemoryExtractor.Extracted()) }
        assertEquals(DeferredChatMemory.DrainResult.DONE, result)
        assertEquals(listOf("I moved to Porto last week", "My cat is called Miso"), batches.single().turns.map { it.user })
        assertTrue(ChatMemoryQueue.isEmpty(context))
    }

    @Test fun waitsForTheNextLoadWhenNoModelIsLoaded() = runBlocking {
        LocalChatSessionManager.installLoadedEngineForTest(null, null)
        assertNull(DeferredChatMemory.msUntilDue())
        assertEquals(DeferredChatMemory.DrainResult.WAITING, DeferredChatMemory.drain(context, allowLoad = false) { error("loaded a model") })
        assertEquals(1, ChatMemoryQueue.load(context).size)
    }
}
