package com.fersaiyan.cyanbridge.ai.questions

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.plugins.PluginVoiceCommands
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import com.fersaiyan.cyanbridge.ai.decision.LocalDecisionEngine
import com.fersaiyan.cyanbridge.ai.decision.SingleTokenDecisionEngine
import com.fersaiyan.cyanbridge.ai.image.GlassesQuestionTestHooks
import com.fersaiyan.cyanbridge.ai.router.AgentInferenceRouter
import com.fersaiyan.cyanbridge.ai.router.AssistantRequestRouter
import com.fersaiyan.cyanbridge.ai.router.CliRelayClient
import com.fersaiyan.cyanbridge.ai.router.RelayErrorLocalizer
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionDefaults
import com.fersaiyan.cyanbridge.localagent.LocalAgentController
import com.fersaiyan.cyanbridge.localagent.context.LocalAgentContextBuilder
import com.fersaiyan.cyanbridge.localagent.context.SpokenMemoryContext
import com.fersaiyan.cyanbridge.localagent.dailyfacts.DailyFactsStorage
import com.fersaiyan.cyanbridge.localagent.memory.LocalAgentMemorySearch
import com.fersaiyan.cyanbridge.localagent.memory.LocalAgentMemoryStore
import com.fersaiyan.cyanbridge.localagent.memory.RagProfile
import com.fersaiyan.cyanbridge.localagent.userfacts.CandidateUserFactsStorage
import com.fersaiyan.cyanbridge.localmodels.engine.DecideOnceRequest
import com.fersaiyan.cyanbridge.localmodels.engine.SessionTurn
import com.fersaiyan.cyanbridge.localmodels.engine.SessionUnavailableException
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.localmodels.provider.PHOTO_NOTE_ROLE
import com.fersaiyan.cyanbridge.localmodels.provider.TURN_CONTEXT_ROLE
import com.fersaiyan.cyanbridge.localmodels.remote.RemoteOpenAiPrefs
import com.fersaiyan.cyanbridge.localmodels.session.DecideOnceUnsupportedException
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.memoryvault.MemoryPolicyService
import com.fersaiyan.cyanbridge.shared.ai.RelayStreamException
import com.fersaiyan.cyanbridge.shared.ai.RelayTurn
import com.fersaiyan.cyanbridge.shared.assistant.AssistantMemorySelection
import com.fersaiyan.cyanbridge.shared.assistant.AssistantSystemPrompt
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Glasses questions sent to the chosen provider (Pro relay, local models or the Tasker relay), with
 * the memory-aware system turn ([AssistantSystemPrompt]) and the Classic transcript router.
 */
internal class AssistantProviderQueries(
    /** The main screen when it exists (relay messages follow its locale), else the application. */
    private val context: () -> Context,
    private val languageTag: () -> String,
) {
    private val ctx: Context get() = context()
    private val decisionEngines = ConcurrentHashMap<AgentProviderType, LocalDecisionEngine>()

    /** Classic-only transcript router; SMART questions go to the decision model (decide-once). */
    val requestRouter = AssistantRequestRouter { providerType ->
        decisionEngines.computeIfAbsent(providerType) {
            SingleTokenDecisionEngine(
                generate = { systemPrompt, userPrompt ->
                    AgentInferenceRouter.completeDecisionToken(
                        context = ctx,
                        sessionId = "assistant-decision-${System.currentTimeMillis()}",
                        systemPrompt = systemPrompt,
                        userPrompt = userPrompt,
                        maxTokens = 8,
                        providerType = providerType,
                    )
                },
            )
        }
    }

    suspend fun query(
        userPrompt: String,
        providerType: AgentProviderType,
        ragProfile: RagProfile,
        imagePaths: List<String> = emptyList(),
        audioPath: String? = null,
        onToken: ((String) -> Unit)? = null,
        decideOnce: DecideOnceRequest? = null,
        /** Spoken-question decision turn: the reply starts with a route tag (shared SpokenDecision.kt). */
        decisionRoutes: Boolean = false,
        /** Extra system text for this turn (e.g. no web access after a [search] decision). */
        extraInstruction: String? = null,
        /** Local LiteRT turn kept in an open conversation (SessionTurn); ignored by other providers. */
        session: SessionTurn? = null,
        /** False when the caller reports the outcome itself (spoken decision turns). */
        reportReply: Boolean = true,
        /**
         * A photo question decided with route tags: the note that goes with the photo (local models; the system
         * turn stays the spoken questions' one).
         */
        photoNote: String? = null,
        /** Caps the local model's reply (a route-only decision turn); null for the model's own limit. */
        maxTokens: Int? = null,
        /** Pro relay spoken questions: earlier turns of the conversation, as text (the relay keeps none). */
        relayHistory: List<RelayTurn> = emptyList(),
    ): String {
        // Every question's model call passes here; a question the speaker check stopped never does, except an early-start
        // turn on the local model (LatencyExperiments test flag), which may start before the check and is then cancelled.
        Log.i("AIHijack", "Provider request provider=$providerType audio=${!audioPath.isNullOrBlank()} images=${imagePaths.size}")
        GlassesQuestionTestHooks.emit("provider_request", "provider=$providerType audio=${!audioPath.isNullOrBlank()}")
        val date = todayDateString()
        val languageTag = languageTag()
        val spoken = !audioPath.isNullOrBlank()
        // Local spoken questions keep the system turn identical between questions (LiteRT-LM serves it from its
        // prefill cache); the time, which changes every minute, goes into the user turn instead. Pro decision turns do
        // the same (the relay's turn_note), so their system text stays stable too.
        val timeInUserTurn = spoken && (
            providerType == AgentProviderType.LOCAL_AGENT || (providerType == AgentProviderType.PRO_SUBSCRIPTION && decisionRoutes)
            )
        // The memory core stays in the system turn: host bench 2026-12-01, today's lines in the user turn cost ~6/144 voice
        // routes (before or after the clock) for the same recall. Memory writes re-prime the cache instead
        // (SpokenSystemTurnPrimer.onMemoryChanged).
        val systemPrompt = systemPromptFor(
            userPrompt, ragProfile, spoken, decisionRoutes, extraInstruction, decideOnce, timeInUserTurn, date, languageTag,
            memoryAllowed = ProSubscriptionAiPrefs.memoryAllowedFor(ctx, providerType),
        )

        // A Walking Aid session is running: its goal is context for this turn (not the cached system turn).
        val walkingAidNote = com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidService
            .sessionContextNote(cloud = providerType != AgentProviderType.LOCAL_AGENT)
        walkingAidNote?.let { GlassesQuestionTestHooks.emit("turn_context", it) }
        val turnContext = listOfNotNull(
            ImageQuestionDefaults.currentContextInstruction().takeIf { timeInUserTurn },
            runningPluginsNote().takeIf { decisionRoutes },
            walkingAidNote,
        ).joinToString("\n").ifBlank { null }
        val messages = listOfNotNull(
            mapOf("role" to "System", "content" to systemPrompt),
            turnContext?.let { mapOf("role" to TURN_CONTEXT_ROLE, "content" to it) },
            photoNote?.takeIf { imagePaths.isNotEmpty() }?.let { mapOf("role" to PHOTO_NOTE_ROLE, "content" to it) },
            mapOf("role" to "User", "content" to userPrompt),
        )

        return when (providerType) {
            AgentProviderType.PRO_SUBSCRIPTION -> {
                val chosenQuestionsModel = ProSubscriptionAiPrefs.questionsModelForRequest(ctx).trim()
                // A spoken question goes to an audio-capable relay model as the recording itself
                // (photo first when there is one); systemPrompt carries the spoken-question instructions.
                if (!audioPath.isNullOrBlank()) {
                    val photo = imagePaths.firstOrNull()
                    // The time and the photo note go between the photo and the recording (turn_note).
                    val turnNote = listOfNotNull(
                        turnContext,
                        photoNote?.takeIf { photo != null },
                    ).joinToString("\n").ifBlank { null }
                    // The reply streams: onToken gets each chunk (finished sentences are spoken at once).
                    return relayText(if (photo != null) {
                        CliRelayClient.imageQuery(
                            context = ctx, imagePath = photo, modelOverride = chosenQuestionsModel,
                            audioPath = audioPath, spokenQuestion = true, systemContext = systemPrompt,
                            turnNote = turnNote, history = relayHistory, onDelta = onToken,
                        )
                    } else {
                        CliRelayClient.audioQuery(
                            context = ctx, audioPath = audioPath, modelOverride = chosenQuestionsModel,
                            spokenQuestion = true, systemContext = systemPrompt,
                            turnNote = turnNote, history = relayHistory, onDelta = onToken,
                        )
                    }).trim().also { reply ->
                        if (!decisionRoutes && reportReply) GlassesQuestionTestHooks.emit("reply", "provider=$providerType images=${imagePaths.size} audio=true text=$reply")
                    }
                }
                relayText(
                    CliRelayClient.chat(
                        context = ctx,
                        chatId = "glasses_${System.currentTimeMillis()}",
                        prompt = userPrompt,
                        messages = messages,
                        modelOverride = chosenQuestionsModel,
                        onDelta = onToken,
                    ),
                )
            }

            AgentProviderType.LOCAL_AGENT ->
                runCatching {
                    val modelIssue = validateSelectedLocalMediaModel()
                    if (modelIssue != null) {
                        return@runCatching modelIssue
                    }
                    LocalModelsProvider().streamChat(
                        context = ctx,
                        messages = messages,
                        imagePaths = imagePaths,
                        audioPath = audioPath,
                        onToken = onToken,
                        decideOnce = decideOnce,
                        session = session,
                        maxTokens = maxTokens,
                        // Only the decision turn has the spoken questions' system turn (the prepared one).
                        cacheSystemTurn = decisionRoutes,
                        // Glasses questions go first and stop background (LOW) generations.
                        requestPriority = com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority.QUESTION,
                        owner = com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner.QUESTION,
                    )
                }.getOrElse {
                    if (it is DecideOnceUnsupportedException || it is SessionUnavailableException) throw it
                    // The oral-lesion bench holds the model memory: say so plainly (like a model issue above).
                    if (it is com.fersaiyan.cyanbridge.localmodels.session.ModelHeldException) return@getOrElse it.message.orEmpty()
                    "Local Models error: ${it.message ?: "unknown error"}"
                }

            AgentProviderType.TASKER -> {
                CliRelayClient.chat(
                    context = ctx,
                    chatId = "glasses_${System.currentTimeMillis()}",
                    prompt = userPrompt,
                    messages = messages,
                ).getOrElse { RelayErrorLocalizer.localizedMessage(ctx, it) }
            }
        }.trim().also { reply ->
            // The decision turn reports its outcome itself (the shared SpokenQuestionFlow).
            if (!decisionRoutes && reportReply) {
                GlassesQuestionTestHooks.emit(
                    "reply",
                    "provider=$providerType images=${imagePaths.size} audio=${!audioPath.isNullOrBlank()} text=$reply",
                )
            }
        }
    }

    /**
     * A relay reply, or its localized error. A stream that failed after text arrived keeps that text
     * (it may already have been spoken); the error is only logged then.
     */
    private fun relayText(result: Result<String>): String = result.getOrElse { error ->
        val partial = (error as? RelayStreamException)?.partialText.orEmpty()
        if (partial.isNotBlank()) {
            Log.w("AIHijack", "Relay stream failed after ${partial.length} chars: ${error.message}")
            partial
        } else {
            RelayErrorLocalizer.localizedMessage(ctx, error)
        }
    }

    /**
     * LocalModelsProvider can select an installed LiteRT/compatible GGUF media model for this
     * request, without changing the user's text-model selection or calling a relay.
     */
    private fun validateSelectedLocalMediaModel(): String? {
        if (RemoteOpenAiPrefs.isActive(ctx)) return null
        LocalModelStorageRepository.resolveSelectedModel(ctx)
            ?: return "No local model selected. Install or select a local model in Settings."
        return null
    }

    private fun todayDateString(tsMs: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date(tsMs))

    /**
     * The system turn of a question; [timeInUserTurn] leaves the clock out (local spoken questions put it in the
     * user turn so the system turn stays cacheable).
     */
    private fun systemPromptFor(
        userPrompt: String,
        ragProfile: RagProfile,
        spoken: Boolean,
        decisionRoutes: Boolean,
        extraInstruction: String?,
        decideOnce: DecideOnceRequest?,
        timeInUserTurn: Boolean,
        date: String = todayDateString(),
        languageTag: String = languageTag(),
        /** False for a cloud provider unless Settings ▸ Pro allows memory with cloud models: no memory of any kind. */
        memoryAllowed: Boolean = true,
    ): String =
        AssistantSystemPrompt.build(
            memoryContext = if (memoryAllowed) memoryAwareSystemPrompt(queryText = userPrompt, date = date, ragProfile = ragProfile) else "",
            spokenQuestion = spoken,
            responseLanguageInstruction = { ImageQuestionDefaults.responseLanguageInstruction(languageTag) },
            spokenQuestionInstruction = {
                ImageQuestionDefaults.spokenQuestionInstruction(languageTag, allowQuestionEcho = decideOnce != null)
            },
            decisionRoutes = if (decisionRoutes) {
                val setup = SpokenSystemTurnPrimer.currentSetup(ctx)
                SpokenSystemTurnPrimer.noteUsed(setup)
                ImageQuestionDefaults.spokenDecisionRoutes(phoneTasks = setup.phoneTasks, plugins = setup.plugins)
            } else {
                null
            },
            extraInstruction = extraInstruction,
            spokenMemory = { if (memoryAllowed) SpokenMemoryContext.build(ctx, date) else "" },
            currentContext = { if (timeInUserTurn) "" else ImageQuestionDefaults.currentContextInstruction() },
        ).trimEnd()

    /**
     * Photo + spoken question on the local model: the photo and the recording arrive in parallel; prefill whichever
     * came first ([imagePath] or [audioPath]) under the system turn [query] will use, so the answer only has to
     * process the other one. [decisionRoutes]: the question is decided with route tags (the spoken questions' system
     * turn, plus [ImageQuestionDefaults.PHOTO_QUESTION_NOTE] with the photo); only a photo that came first is prefilled.
     */
    suspend fun prepareLocalPhotoQuestion(imagePath: String?, audioPath: String?, decisionRoutes: Boolean = false): Boolean = runCatching {
        // A decided question whose recording came first is decided on the recording alone (ImageQuestionFlow).
        if (decisionRoutes && imagePath == null) return@runCatching false
        LocalModelsProvider().preparePhotoQuestion(
            ctx,
            systemPromptFor("", RagProfile.NONE, spoken = true, decisionRoutes = decisionRoutes, extraInstruction = null, decideOnce = null, timeInUserTurn = true),
            imagePath,
            audioPath,
            // The same turn context the question will send (clock, then the running plugins).
            listOfNotNull(ImageQuestionDefaults.currentContextInstruction(), runningPluginsNote().takeIf { decisionRoutes })
                .joinToString("\n"),
            photoNote = ImageQuestionDefaults.PHOTO_QUESTION_NOTE.takeIf { decisionRoutes },
        )
    }.onFailure { Log.w("AIHijack", "Photo prefill skipped: ${it.message}") }.getOrDefault(false)

    /**
     * The decision turn offers [phone] only when the Local Agent can run phone tasks (SpokenSystemTurnPrimer re-primes
     * the cached system turn when this or a voice plugin changes).
     */
    /** "Running now: …" for the decision's user turn (ImageQuestionDefaults.runningPluginsInstruction). */
    private fun runningPluginsNote(): String? =
        runCatching { ImageQuestionDefaults.runningPluginsInstruction(PluginVoiceCommands.running(ctx)) }.getOrNull()

    fun phoneTasksAvailable(): Boolean = runCatching { LocalAgentController.unavailableReason(ctx) == null }.getOrDefault(false)

    /**
     * The decision system turn of a local spoken or photo question as [query] builds it (no clock, no memory search),
     * for priming LiteRT-LM's prefill cache ahead of the next question.
     */
    fun spokenDecisionSystemTurn(): String =
        systemPromptFor("", RagProfile.NONE, spoken = true, decisionRoutes = true, extraInstruction = null, decideOnce = null, timeInUserTurn = true)

    private fun memoryAwareSystemPrompt(queryText: String, date: String, ragProfile: RagProfile): String {
        if (ragProfile == RagProfile.NONE) return ""
        val light = ragProfile == RagProfile.LIGHT
        val extraSections = mutableListOf<LocalAgentContextBuilder.Section>()

        val retrieval = LocalAgentMemorySearch.buildRelevantMemoryBlock(
            context = ctx,
            queryText = queryText,
            date = date,
            lookbackDaysFacts = if (light) 3 else 5,
            topFacts = if (light) 2 else 4,
            topSummaryLines = if (light) 1 else 3,
            maxChars = if (light) 500 else 900,
            ragProfile = ragProfile,
        )
        if (retrieval.isNotBlank()) {
            extraSections += LocalAgentContextBuilder.Section(
                title = "Relevant memory (search hits)",
                content = retrieval,
            )
        }

        val draftFacts = runCatching { DailyFactsStorage.load(ctx, date).draft }.getOrDefault(emptyList())
        val draftRef = LocalAgentMemoryStore.memoryRefForFile(
            ctx,
            LocalAgentMemoryStore.dailyFactsFileForDate(ctx, date),
        )
        val relevantDraft = if (MemoryPolicyService.isMemoryRefSearchEligible(ctx, draftRef)) {
            AssistantMemorySelection.selectRelevant(draftFacts, queryText, maxItems = if (light) 1 else 4)
        } else {
            emptyList()
        }
        if (relevantDraft.isNotEmpty()) {
            extraSections += LocalAgentContextBuilder.Section(
                title = "Today's draft daily facts (unconfirmed)",
                content = relevantDraft.joinToString("\n") { "- $it" },
            )
        }

        val candidateFacts = runCatching { CandidateUserFactsStorage.load(ctx, date) }.getOrDefault(emptyList())
        val candidateRef = LocalAgentMemoryStore.memoryRefForFile(
            ctx,
            LocalAgentMemoryStore.userFactsCandidatesFileForDate(ctx, date),
        )
        val relevantCandidates = if (MemoryPolicyService.isMemoryRefSearchEligible(ctx, candidateRef)) {
            AssistantMemorySelection.selectRelevant(candidateFacts, queryText, maxItems = if (light) 1 else 3)
        } else {
            emptyList()
        }
        if (relevantCandidates.isNotEmpty()) {
            extraSections += LocalAgentContextBuilder.Section(
                title = "Candidate user facts (pending review)",
                content = relevantCandidates.joinToString("\n") { "- $it" },
            )
        }

        val builder = LocalAgentContextBuilder(
            maxAgentPersonaChars = if (light) 300 else MAX_AGENT_PERSONA_CHARS,
            maxUserFactsChars = if (light) 400 else MAX_USER_FACTS_CHARS,
            maxConfirmedDailyFactsChars = if (light) 350 else MAX_CONFIRMED_FACTS_CHARS,
            maxDailySummaryChars = if (light) 300 else MAX_DAILY_SUMMARY_CHARS,
            maxTotalChars = if (light) 1_800 else MAX_TOTAL_CONTEXT_CHARS,
        )

        return builder.buildSystemMessage(
            context = ctx,
            date = date,
            extraSections = extraSections,
        )
    }

    private companion object {
        const val MAX_AGENT_PERSONA_CHARS = 1200
        const val MAX_USER_FACTS_CHARS = 1400
        const val MAX_CONFIRMED_FACTS_CHARS = 1800
        const val MAX_DAILY_SUMMARY_CHARS = 2200
        const val MAX_TOTAL_CONTEXT_CHARS = 6500
    }
}
