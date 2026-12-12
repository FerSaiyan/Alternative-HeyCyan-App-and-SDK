package com.fersaiyan.cyanbridge.hil

import android.content.Context
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.ai.router.AgentInferenceRouter
import com.fersaiyan.cyanbridge.ai.router.AiAssistantRouter
import com.fersaiyan.cyanbridge.ai.router.AiProviderPrefs
import com.fersaiyan.cyanbridge.ai.router.AiProviderType
import com.fersaiyan.cyanbridge.localagent.LocalAgentObservation
import com.fersaiyan.cyanbridge.localagent.LocalAgentUiControlProtocol
import com.fersaiyan.cyanbridge.localagent.userfacts.ChatMemoryExtractor
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.plugins.meetingsparknotes.MeetingSummarizer
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Plugin prompts on the LiteRT text path with a real system turn and messages (2026-12-07 change; before, the catalog
 * template was rendered by hand into one user message): meeting notes, a daily summary, chat memory facts, two Local
 * Agent planner steps in one kept conversation and a two-turn kept chat. Records each reply and its timing; a human
 * judges sanity. Args: ps_model (pushed .litertlm), ps_sha, ps_out.
 */
@RunWith(AndroidJUnit4::class)
class PluginPromptSanityTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    @Test fun pluginPrompts() = runBlocking<Unit> {
        val external = checkNotNull(context.getExternalFilesDir(null)) // creates the app's external files folder
        val out = File(args.getString("ps_out") ?: File(external, "ps-results").path).apply { mkdirs() }
        val results = File(out, "plugin_prompts.jsonl")
        fun emit(vararg f: Pair<String, Any?>) = results.appendText(JSONObject(f.toMap()).toString() + "\n")
        val path = args.getString("ps_model")?.let { src ->
            val dst = File(context.getExternalFilesDir(null), File(src).name)
            if (!dst.isFile) InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("cp $src ${dst.absolutePath}").close()
            while (!dst.isFile || dst.length() < File(src).length()) SystemClock.sleep(500)
            dst
        }
        assumeTrue("Requires ps_model", path != null)
        val entry = LocalModelCatalogRepository.findById("gemma4-e2b-it-litert")!!
        val model = LocalModelStorageRepository.registerCatalogModel(context, entry, path!!, args.getString("ps_sha"))
        LocalModelStorageRepository.setSelectedModelId(context, model.id)
        com.fersaiyan.cyanbridge.agent.LocalAgentPrefs.setProviderType(context, AgentProviderType.LOCAL_AGENT)
        AiProviderPrefs.setProvider(context, AiProviderType.LOCAL_MODELS)
        val load = runCatching { LocalModelsProvider().prepareSelectedModel(context) }
        emit("case" to "load", "backend" to load.getOrNull()?.activeBackend?.toString(), "error" to load.exceptionOrNull()?.toString())

        suspend fun case(name: String, block: suspend () -> String) {
            val t = SystemClock.elapsedRealtime()
            val r = runCatching { block() }
            emit("case" to name, "ms" to SystemClock.elapsedRealtime() - t, "reply" to r.getOrNull(), "error" to r.exceptionOrNull()?.toString())
        }

        val transcript = """
            Ana: Okay, let's start. The app release is planned for Friday.
            Bruno: The photo questions are still slow on mid-range phones, about fifteen seconds.
            Ana: Then we keep the old behaviour there and test fewer image tokens next week.
            Bruno: I will run the device tests on Monday and send the numbers.
            Ana: Great. Carla, can you update the store listing?
            Carla: Yes, by Thursday.
        """.trimIndent()
        case("meeting_notes") {
            val reply = LocalModelsProvider().streamChat(context, listOf(mapOf("role" to "user", "content" to
                MeetingSummarizer.finalPrompt(transcript, fromPartNotes = false, options = MeetingSummarizer.Options()))),
                requestPriority = LocalModelRequestPriority.LOW, maxTokens = 900)
            val parsed = MeetingSummarizer.parse(reply)
            "TITLE=${parsed.title}\n${parsed.markdown}"
        }
        case("daily_summary") {
            AiAssistantRouter.textReply(context, "Write a short summary of my day in three bullet points from these notes:\n" +
                "- 09:10 Standup with the app team about the Friday release\n- 12:30 Lunch with Carla at the Italian place\n" +
                "- 15:00 Ran phone tests for photo questions\n- 19:00 Gym, 45 minutes")
        }
        case("chat_memory_facts") {
            ChatMemoryExtractor.extract(context, listOf("My sister Laura lives in Lisbon and I visit her every December." to
                "That sounds lovely! December in Lisbon is mild."), "2026-12-07").getOrThrow().toString()
        }
        val observation = LocalAgentObservation(System.currentTimeMillis(), "com.google.android.youtube",
            "YouTube home. Search button. Video: 'Lo-fi beats to relax'. Video: 'Cooking pasta in 10 minutes'. Shorts. Subscriptions.", null)
        for (step in 0..1) case("planner_step_$step") {
            val prompt = LocalAgentUiControlProtocol.buildPrompt(LocalAgentUiControlProtocol.StepContext(
                goal = "Play a lo-fi music video on YouTube", observation = observation, stepIndex = step, maxSteps = 8,
                previousActionResult = if (step == 1) "Tapped Search" else null))
            val raw = AgentInferenceRouter.completeUiPlanning(context, "local-agent-ui-sanity", prompt.system, prompt.user, null, false,
                AgentProviderType.LOCAL_AGENT).content
            val parsed = runCatching { LocalAgentUiControlProtocol.parseDecision(raw) }
            "parsed=${parsed.isSuccess} ${parsed.getOrNull()?.action ?: parsed.exceptionOrNull()?.message?.take(120)}\nRAW=$raw"
        }
        val history = mutableListOf<Map<String, String>>()
        for ((i, q) in listOf("My dog is called Pixel. Suggest one name for a cat.", "What is my dog called?").withIndex()) case("chat_turn_$i") {
            history += mapOf("role" to "user", "content" to q)
            val reply = AiAssistantRouter.chatReplyStreaming(context, "sanity", q, history.toList(), emptyList(), null, null)
            history += mapOf("role" to "assistant", "content" to reply)
            reply
        }
        runCatching { LocalChatSessionManager.unload() }
    }
}
