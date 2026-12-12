package com.fersaiyan.cyanbridge.localmodels.session

import com.fersaiyan.cyanbridge.localmodels.engine.EngineLoadConfig
import com.fersaiyan.cyanbridge.localmodels.engine.EngineLoadResult
import com.fersaiyan.cyanbridge.localmodels.engine.GenerationConfig
import com.fersaiyan.cyanbridge.localmodels.engine.GenerationResult
import com.fersaiyan.cyanbridge.localmodels.engine.LocalInferenceEngine
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalGenerationSettings
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelPerformanceProfile
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/**
 * Glasses questions first (owner 2026-12-07): a QUESTION request stops a running LOW generation, runs, and the LOW
 * request is retried after it, outside the question's follow-up window. HIGH work is not stopped. A queued background job
 * ([YieldToUserRequests]) is also stopped by a chat message and is not retried.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = android.app.Application::class)
class LocalChatSessionPriorityTest {
    /** Each generation runs until [release] completes or it is cancelled; the log keeps starts, ends and cancels. */
    private class SlowEngine : LocalInferenceEngine {
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var release = CompletableDeferred<Unit>()
        @Volatile private var cancelled = CompletableDeferred<Unit>()
        @Volatile var running: String? = null

        override suspend fun loadModel(modelPath: String, config: EngineLoadConfig) = EngineLoadResult(LocalComputeBackend.CPU, 0)
        override suspend fun unloadModel() = Unit
        override suspend fun generate(config: GenerationConfig, onToken: (String) -> Unit): GenerationResult {
            val name = config.prompt
            log += "start $name"
            running = name
            cancelled = CompletableDeferred()
            val finishedNormally = kotlinx.coroutines.selects.select<Boolean> {
                release.onAwait { true }
                cancelled.onAwait { false }
            }
            running = null
            if (!finishedNormally) {
                log += "cancelled $name"
                throw IllegalStateException("Task cancelled")
            }
            log += "end $name"
            onToken("reply $name")
            return GenerationResult("reply $name", 2)
        }
        override suspend fun cancelGeneration() { cancelled.complete(Unit) }
        override suspend fun tokenizeCount(text: String) = 0
        override fun isModelLoaded() = true
        override fun loadedModelPath(): String? = "/test/m"
    }

    private val settings = LocalGenerationSettings(
        profile = LocalModelPerformanceProfile.BALANCED, temperature = 0.7, topP = 0.9, topK = 40, maxTokens = 64,
        repetitionPenalty = 1.0, contextSize = 4096, seed = 0, systemPromptOverride = "", templateOverrideId = null,
        experimentalStructuredJson = false, computeBackend = LocalComputeBackend.CPU, cpuThreads = 4, gpuLayers = 0,
        modelRuntime = LocalModelRuntime.LITERT,
    )
    private lateinit var engine: SlowEngine

    @Before fun setUp() = runBlocking {
        engine = SlowEngine()
        LocalChatSessionManager.installLoadedEngineForTest(engine, "m")
        LocalChatSessionManager.questionWindowMs = 0L
    }

    @After fun tearDown() = runBlocking {
        LocalChatSessionManager.questionWindowMs = com.fersaiyan.cyanbridge.shared.assistant.SpokenConversation.CONTINUE_WITHIN_MS
        LocalChatSessionManager.installLoadedEngineForTest(null, null)
    }

    private suspend fun ask(prompt: String, priority: LocalModelRequestPriority) =
        LocalChatSessionManager.streamGenerate(settings = settings, prompt = prompt, onToken = {}, requestPriority = priority)

    private suspend fun awaitRunning(name: String) = withTimeout(5_000) { while (engine.running != name) delay(5) }

    @Test fun questionStopsRunningLowWorkWhichIsRetriedAfterIt() = runBlocking(Dispatchers.Default) {
        val low = async { ask("low", LocalModelRequestPriority.LOW) }
        awaitRunning("low")
        val question = async { ask("question", LocalModelRequestPriority.QUESTION) }
        awaitRunning("question")
        engine.release.complete(Unit) // the question finishes; then every later generation finishes at once
        assertEquals("reply question", question.await())
        assertEquals("reply low", withTimeout(5_000) { low.await() })
        assertEquals(listOf("start low", "cancelled low", "start question", "end question", "start low", "end low"), engine.log.toList())
    }

    @Test fun questionDoesNotStopHighWork() = runBlocking(Dispatchers.Default) {
        val high = async { ask("chat", LocalModelRequestPriority.HIGH) }
        awaitRunning("chat")
        val question = async { ask("question", LocalModelRequestPriority.QUESTION) }
        delay(100)
        assertEquals("chat", engine.running) // still running, not cancelled
        engine.release.complete(Unit)
        assertEquals("reply chat", high.await())
        assertEquals("reply question", question.await())
        assertEquals(listOf("start chat", "end chat", "start question", "end question"), engine.log.toList())
    }

    @Test fun aChatMessageStopsAQueuedJobWhichGivesUpAtOnce() = runBlocking(Dispatchers.Default) {
        val job = async { runCatching { kotlinx.coroutines.withContext(YieldToUserRequests) { ask("memory", LocalModelRequestPriority.LOW) } } }
        awaitRunning("memory")
        val chat = async { ask("chat", LocalModelRequestPriority.HIGH) }
        awaitRunning("chat")
        engine.release.complete(Unit)
        assertEquals("reply chat", chat.await())
        // Stopped, not run again after the chat reply: its caller requeues it.
        assertTrue(job.await().exceptionOrNull() is LocalGenerationPreemptedException)
        assertEquals(listOf("start memory", "cancelled memory", "start chat", "end chat"), engine.log.toList())
    }

    @Test fun lowWorkWaitsOutTheQuestionsFollowUpWindow() = runBlocking(Dispatchers.Default) {
        LocalChatSessionManager.questionWindowMs = 600L
        engine.release.complete(Unit)
        ask("question", LocalModelRequestPriority.QUESTION)
        val ended = System.nanoTime()
        ask("low", LocalModelRequestPriority.LOW)
        val waitedMs = (System.nanoTime() - ended) / 1_000_000
        assertTrue("LOW started ${waitedMs} ms after the question", waitedMs >= 500)
        // HIGH work does not wait for the window.
        val t = System.nanoTime()
        ask("chat", LocalModelRequestPriority.HIGH)
        assertTrue((System.nanoTime() - t) / 1_000_000 < 400)
    }

    @Test fun aStopCancelsOnlyItsOwnersGeneration() = runBlocking(Dispatchers.Default) {
        val question = async {
            runCatching {
                LocalChatSessionManager.streamGenerate(settings = settings, prompt = "question", onToken = {},
                    requestPriority = LocalModelRequestPriority.QUESTION,
                    owner = com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner.QUESTION)
            }
        }
        awaitRunning("question")
        // The chat's stop button: not the chat's generation, so the question keeps running.
        LocalChatSessionManager.cancelActiveGeneration(com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner.CHAT)
        delay(100)
        assertEquals("question", engine.running)
        // The question's own stop cancels it.
        LocalChatSessionManager.cancelActiveGeneration(com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner.QUESTION)
        assertTrue(question.await().isFailure)
        assertEquals(listOf("start question", "cancelled question"), engine.log.toList())
    }

    @Test fun lowWorkGivesUpAfterTheRetryLimit() = runBlocking(Dispatchers.Default) {
        LocalChatSessionManager.preemptRetryLimit = 0
        try {
            val low = async { runCatching { ask("low", LocalModelRequestPriority.LOW) } }
            awaitRunning("low")
            val question = async { ask("question", LocalModelRequestPriority.QUESTION) }
            awaitRunning("question")
            engine.release.complete(Unit)
            question.await()
            assertTrue(low.await().exceptionOrNull() is LocalGenerationPreemptedException)
        } finally {
            LocalChatSessionManager.preemptRetryLimit = 3
        }
    }
}
