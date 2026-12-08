package com.fersaiyan.cyanbridge.agent

import android.content.Context
import com.fersaiyan.cyanbridge.localmodels.settings.LocalGenerationSettings
import com.fersaiyan.cyanbridge.shared.billing.ProLiveModelChoice
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs.Ai
import com.fersaiyan.cyanbridge.shared.prefs.edit
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.remove
import com.fersaiyan.cyanbridge.shared.prefs.set

object ProSubscriptionAiPrefs {
    private const val AUDIO_MODELS_MAX_AGE_MS = 24 * 60 * 60 * 1000L
    private const val DEFAULT_MODEL = "auto"
    /** The cheap models router: its id since 2.5.2, and the id older servers list it under. */
    private val CHEAP_ROUTER_MODELS = setOf("cyanbridge/cheap", "openrouter/free")
    private const val LEGACY_FREE_GEMMA_MODEL = "google/gemma-4-26b-a4b-it:free"
    private const val GEMMA_MODEL = "google/gemma-4-26b-a4b-it"
    private const val MAX_SYSTEM_PROMPT_CHARS = 4000

    private fun normalizeModel(model: String?): String {
        val clean = model.orEmpty().trim()
        if (clean.isBlank()) return DEFAULT_MODEL
        val withoutMultiplier = clean
            .replace(Regex("\\s*\\(\\s*\\d+\\s*x\\s*\\)\\s*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*\\(\\s*x\\s*\\d+\\s*\\)\\s*$", RegexOption.IGNORE_CASE), "")
            .trim()
        val withoutDecoratedId = withoutMultiplier.substringBefore(" · ").trim()
        return withoutDecoratedId.ifBlank { DEFAULT_MODEL }.let {
            if (it.equals(LEGACY_FREE_GEMMA_MODEL, ignoreCase = true)) GEMMA_MODEL else it
        }
    }

    /**
     * The Non-live model (stored as `requests_model`): chat, glasses photo/voice questions,
     * transcription, tasks, automation, daily summary and nightly notes. Default "auto", the cheap
     * models router.
     */
    fun getRequestsModel(context: Context): String =
        normalizeModel(Ai.requestsModel[context])

    fun setRequestsModel(context: Context, model: String) {
        Ai.requestsModel[context] = normalizeModel(model)
    }

    /**
     * Glasses questions of an active Pro plan use the Non-live model; only a Live id stored as that
     * model (never offered by the picker) still opens Live. Without an active plan questions never
     * open Live by themselves (since 2.6.0): they answer locally, and Live starts only when asked for
     * (the decision model's [live] route or the dashboard's Start Gemini Live button).
     */
    fun shouldUseGeminiLiveForQuestions(isProActive: Boolean, questionsModel: String): Boolean {
        if (!isProActive) return false
        return ProLiveModelChoice.isLiveModel(normalizeModel(questionsModel))
    }

    /** Glasses photo/voice questions and transcription: the Non-live model. */
    fun getQuestionsModel(context: Context): String = getRequestsModel(context)

    /**
     * The model a glasses question asks the relay for: [getQuestionsModel], except free cloud questions (no usable
     * local model, no plan: FreeCloudRoute), which always use the cheap router, where the relay gives them.
     */
    fun questionsModelForRequest(context: Context): String =
        if (com.fersaiyan.cyanbridge.ai.router.FreeCloudRoute.active(context)) DEFAULT_MODEL else getQuestionsModel(context)

    /** Tasks, automation, daily summary and nightly notes: the Non-live model. */
    fun getTasksModel(context: Context): String = getRequestsModel(context)

    /**
     * Settings ▸ Pro ▸ "Use my memory with cloud models" (off by default): only when on do cloud requests (the Pro relay,
     * Tasker's Gemini) carry the user's memory: user facts, today's facts and summary, and memory search hits. The local
     * model always gets it.
     */
    fun isMemoryForCloudEnabled(context: Context): Boolean = Ai.memoryForCloud[context]

    fun setMemoryForCloud(context: Context, enabled: Boolean) {
        Ai.memoryForCloud[context] = enabled
    }

    /** Whether a request to [provider] may carry the user's memory. */
    fun memoryAllowedFor(context: Context, provider: com.fersaiyan.cyanbridge.shared.settings.AgentProviderType): Boolean =
        provider == com.fersaiyan.cyanbridge.shared.settings.AgentProviderType.LOCAL_AGENT || isMemoryForCloudEnabled(context)

    fun getSystemPrompt(context: Context): String {
        val stored = Ai.systemPrompt[context]
        return LocalGenerationSettings.migrateDefaultSystemPrompt(stored.orEmpty())
            .trim()
            .ifBlank { LocalGenerationSettings.DEFAULT_SYSTEM_PROMPT }
            .take(MAX_SYSTEM_PROMPT_CHARS)
    }

    fun setSystemPrompt(context: Context, prompt: String) {
        Ai.systemPrompt[context] = prompt.take(MAX_SYSTEM_PROMPT_CHARS)
    }

    fun resetSystemPrompt(context: Context) {
        Ai.systemPrompt.remove(context)
    }

    /** Relay models that accept audio input (`supports_audio` in /models), cached by fetchModelCatalog. */
    fun saveAudioCapableModels(context: Context, modelIds: Collection<String>, nowMs: Long = System.currentTimeMillis()) {
        Ai.edit(context) {
            this[Ai.audioCapableModels] = modelIds.map { normalizeModel(it).lowercase() }.toSet()
            this[Ai.audioCapableModelsAtMs] = nowMs
        }
    }

    fun audioCapableModelsStale(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs - Ai.audioCapableModelsAtMs[context] > AUDIO_MODELS_MAX_AGE_MS

    /**
     * True when the questions model can hear a recording, so glasses questions go to the relay as
     * audio. Unknown (never fetched) means false for a paid plan: on-device STT first, as before.
     *
     * Free cloud questions ([freeCloud], FreeCloudRoute) always ask the cheap router
     * ([questionsModelForRequest]), which hears audio: while the relay's list is unknown (fetched without waiting
     * at the question's start) they count it as audio-capable. Unknown used to mean "not audio" there, which sent
     * the first free cloud voice question's recording to the local model and loaded it (moto g05 2026-12-08, bug B).
     */
    fun questionsModelHearsAudio(
        context: Context,
        freeCloud: Boolean = com.fersaiyan.cyanbridge.ai.router.FreeCloudRoute.active(context),
    ): Boolean = hearsAudio(
        audioCapableModels = Ai.audioCapableModels[context],
        questionsModel = if (freeCloud) DEFAULT_MODEL else getQuestionsModel(context),
        freeCloud = freeCloud,
    )

    /** [questionsModelHearsAudio] without Android: [audioCapableModels] null = the relay's list was never fetched. */
    internal fun hearsAudio(audioCapableModels: Set<String>?, questionsModel: String, freeCloud: Boolean): Boolean {
        val model = normalizeModel(questionsModel).lowercase()
        // "auto" (the default) and both router ids are the cheap models router; it hears audio when
        // the server lists it under either id.
        val router = model == DEFAULT_MODEL || model in CHEAP_ROUTER_MODELS
        val ids = audioCapableModels ?: return freeCloud && router
        if (router) return CHEAP_ROUTER_MODELS.any { it in ids }
        return model in ids
    }
}
