package com.fersaiyan.cyanbridge.ai.router

import android.content.Context
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs as AutomationPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionServerPrefs
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.shared.ai.AiProviderReplies
import com.fersaiyan.cyanbridge.shared.ai.AiProviderRouting
import com.fersaiyan.cyanbridge.shared.ai.CliRelayBackend
import com.fersaiyan.cyanbridge.shared.ai.FreeCloudFollowup
import com.fersaiyan.cyanbridge.shared.ai.RelayTranscript
import com.fersaiyan.cyanbridge.shared.ai.RelayTurn
import com.fersaiyan.cyanbridge.shared.ai.RelayClient
import com.fersaiyan.cyanbridge.shared.ai.RelayMedia
import com.fersaiyan.cyanbridge.shared.ai.RelaySettings
import com.fersaiyan.cyanbridge.shared.ai.RelayTicket
import com.fersaiyan.cyanbridge.shared.ai.VoiceQueryDetails
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.ui.localization.AppLanguagePreferences
import java.io.File
import java.util.Locale

/** Relay settings read from the app's preferences on every request. */
private class AndroidRelaySettings(private val context: Context) : RelaySettings {
    override val baseUrl: String get() = AiProviderPrefs.getRelayBaseUrl(context)
    override val backend: CliRelayBackend get() = AiProviderPrefs.getRelayBackend(context)
    override val systemPrompt: String get() = ProSubscriptionAiPrefs.getSystemPrompt(context)

    override val headers: Map<String, String>
        get() = buildMap {
            // Send app language so relay can return localized quota/subscription messages.
            runCatching {
                val lang = runCatching { AppLanguagePreferences.selected(context).languageTag }.getOrDefault("")
                val tag = lang.ifBlank {
                    runCatching { ImageQuestionPreferences.get(context).appLanguageTag }.getOrDefault("")
                }.ifBlank { Locale.getDefault().toLanguageTag() }
                if (tag.isNotBlank()) put("Accept-Language", tag)
            }
            val serverToken = ProSubscriptionServerPrefs.getApiToken(context)
            if (serverToken.isNotBlank()) put("Authorization", "Bearer $serverToken")
        }

    /** Replies stream (spoken answers start with their first sentence); older servers answer with JSON. */
    override val streamReplies: Boolean get() = true

    /** The ticket [RelayPrepare] fetched while the question was being recorded, if still valid. */
    override fun takeReplyHeaders(): Map<String, String> =
        RelayPrepare.takeTicket()?.let { mapOf(RelayPrepare.TICKET_HEADER to it) } ?: emptyMap()

    /** A reply's chained ticket goes where [RelayPrepare] keeps its own, for the next reply request. */
    override fun offerReplyTicket(ticket: RelayTicket) = RelayPrepare.offerTicket(ticket.value, ticket.expiresAtMs)

    /** Free cloud: a continued turn sends the last free answer's follow-up token, so the relay doesn't count it. */
    override fun followUpHeaders(continued: Boolean): Map<String, String> =
        FreeCloudFollowup.headers(continued, System.currentTimeMillis())

    override fun offerFollowUpToken(token: RelayTicket) = FreeCloudFollowup.offer(token)
}

/**
 * The relay client ([RelayClient]) with the app's settings, files and HTTP transport. Replies are
 * asked as streams; `onDelta` gets each chunk as it arrives and every call still returns the
 * whole reply.
 */
object CliRelayClient {
    private fun relay(context: Context) = RelayClient(
        settings = AndroidRelaySettings(context),
        transport = UrlConnectionHttpTransport,
    )

    suspend fun healthCheck(context: Context): Result<String> = relay(context).healthCheck()

    suspend fun chat(
        context: Context,
        chatId: String,
        prompt: String,
        messages: List<Map<String, String>>,
        modelOverride: String? = null,
        onDelta: ((String) -> Unit)? = null,
    ): Result<String> = relay(context).chat(chatId, prompt, messages, modelOverride, onDelta)

    /**
     * Dedicated speech-to-text ([RelayClient.transcribe]); throws [RelayTranscribeUnavailable] when the relay has none.
     * The relay infers the audio type from the file name ([audioMedia] may re-encode WAV to M4A on metered networks).
     */
    suspend fun transcribe(
        context: Context,
        audioPath: String,
        language: String?,
        timestamps: Boolean,
        fallbackModel: String? = null,
        /** The speech-to-text model (ProTranscriptionModels id); null: the relay's default. */
        model: String? = null,
    ): RelayTranscript = relay(context).transcribe(
        audio = audioMedia(context, audioPath),
        mimeType = null,
        language = language,
        timestamps = timestamps,
        fallbackModel = fallbackModel,
        model = model,
    )

    suspend fun voiceQuery(
        context: Context,
        prompt: String,
        backendOverride: CliRelayBackend? = null,
        modelOverride: String? = null,
        onDelta: ((String) -> Unit)? = null,
    ): Result<String> = relay(context).voiceQuery(prompt, backendOverride, modelOverride, onDelta)

    suspend fun voiceQueryDetailed(
        context: Context,
        prompt: String,
        backendOverride: CliRelayBackend? = null,
        modelOverride: String? = null,
    ): Result<VoiceQueryDetails> = relay(context).voiceQueryDetailed(prompt, backendOverride, modelOverride)

    suspend fun imageQuery(
        context: Context,
        imagePath: String,
        prompt: String? = null,
        backendOverride: CliRelayBackend? = null,
        modelOverride: String? = null,
        /** A spoken question recorded with the photo: sent as audio in the same request (spokenQuestion). */
        audioPath: String? = null,
        spokenQuestion: Boolean = false,
        /** Appended by the relay to the user's system prompt (glasses spoken-question instructions). */
        systemContext: String? = null,
        turnNote: String? = null,
        history: List<RelayTurn> = emptyList(),
        onDelta: ((String) -> Unit)? = null,
    ): Result<String> = relay(context).imageQuery(
        image = imageMedia(imagePath),
        prompt = prompt,
        backendOverride = backendOverride,
        modelOverride = modelOverride,
        audio = audioPath?.let { audioMedia(context, it) },
        spokenQuestion = spokenQuestion,
        systemContext = systemContext,
        turnNote = turnNote,
        history = history,
        onDelta = onDelta,
    )

    suspend fun audioQuery(
        context: Context,
        audioPath: String,
        prompt: String? = null,
        modelOverride: String? = null,
        /** The recording is the whole question: the relay sends it without a text part. */
        spokenQuestion: Boolean = false,
        /** Appended by the relay to the user's system prompt (glasses spoken-question instructions). */
        systemContext: String? = null,
        turnNote: String? = null,
        history: List<RelayTurn> = emptyList(),
        onDelta: ((String) -> Unit)? = null,
    ): Result<String> =
        relay(context).audioQuery(audioMedia(context, audioPath), prompt, modelOverride, spokenQuestion, systemContext, turnNote, history, onDelta)

    internal suspend fun chatWithMedia(
        context: Context,
        chatId: String,
        userPrompt: String,
        messages: List<Map<String, String>>,
        imagePaths: List<String>,
        audioPath: String?,
        textModel: String?,
        mediaModel: String?,
    ): Result<String> = relay(context).chatWithMedia(
        chatId = chatId,
        userPrompt = userPrompt,
        messages = messages,
        images = imagePaths.map(::imageMedia),
        audio = audioPath?.takeIf { it.isNotBlank() }?.let { audioMedia(context, it) },
        textModel = textModel,
        mediaModel = mediaModel,
    )

    private fun imageMedia(imagePath: String): RelayMedia {
        val file = File(imagePath)
        return RelayMedia(file.name) {
            require(file.exists()) { "Image file not found: $imagePath" }
            require(file.length() > 1000) { "Image file too small (${file.length()} bytes), likely corrupted" }
            file.readBytes()
        }
    }

    /**
     * A recorded question as uploaded. On mobile data (a metered network) a WAV recording goes as
     * AAC in M4A, about 7x smaller: the upload saving outweighs the ~0.1 s encode there. On Wi-Fi,
     * if encoding fails, or for other files, the file goes as it is.
     */
    private fun audioMedia(context: Context, audioPath: String): RelayMedia {
        val file = File(audioPath)
        require(file.exists()) { "Audio file not found: $audioPath" }
        require(file.length() > 44L) { "Audio file is empty or corrupted" }
        val metered = runCatching {
            (context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).isActiveNetworkMetered
        }.getOrDefault(false)
        val compressed = if (metered && file.extension.equals("wav", ignoreCase = true)) QuestionAudioEncoder.toM4a(file) else null
        if (compressed != null) {
            return RelayMedia("${file.nameWithoutExtension}.m4a") { compressed }
        }
        return RelayMedia(file.name) { file.readBytes() }
    }
}

object AiAssistantRouter {
    interface ChatStreamCallbacks {
        fun onStatus(status: String) {}
        fun onToken(token: String) {}
    }

    private val localModelsProvider = LocalModelsProvider()

    suspend fun chatReplyStreaming(
        context: Context,
        chatId: String,
        userPrompt: String,
        messages: List<Map<String, String>>,
        imagePaths: List<String>,
        audioPath: String?,
        callbacks: ChatStreamCallbacks?,
    ): String {
        val effectiveProvider = if (imagePaths.isNotEmpty() || !audioPath.isNullOrBlank()) {
            MediaInferenceRoutingPolicy.resolve(context)
        } else {
            AutomationPrefs.getProviderType(context)
        }
        val providerType = AiProviderRouting.chatBackend(effectiveProvider) { AiProviderPrefs.getProvider(context) }

        return when (providerType) {
            AiProviderType.MOCK -> AiProviderReplies.mock(userPrompt)
            AiProviderType.COMPANY_BACKEND -> AiProviderReplies.COMPANY_BACKEND
            AiProviderType.CLI_RELAY -> {
                val isPro = effectiveProvider == AgentProviderType.PRO_SUBSCRIPTION
                val textModel = if (isPro) ProSubscriptionAiPrefs.getRequestsModel(context) else null
                val mediaModel = if (isPro) ProSubscriptionAiPrefs.getQuestionsModel(context) else textModel
                CliRelayClient.chatWithMedia(
                    context = context,
                    chatId = chatId,
                    userPrompt = userPrompt,
                    messages = messages,
                    imagePaths = imagePaths,
                    audioPath = audioPath,
                    textModel = textModel,
                    mediaModel = mediaModel,
                ).getOrElse { RelayErrorLocalizer.localizedMessage(context, it) }
            }

            AiProviderType.LOCAL_MODELS -> {
                localModelsProvider.streamChat(
                    context = context,
                    messages = messages,
                    onStatus = { callbacks?.onStatus(it) },
                    onToken = { callbacks?.onToken(it) },
                    imagePaths = imagePaths,
                    audioPath = audioPath,
                    // The thread stays open in the engine: the next message prefills only itself.
                    keepOpenKey = "chat_$chatId",
                    owner = com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner.CHAT,
                )
            }
        }
    }

    /**
     * Non-chat, single-shot text prompt helper.
     */
    suspend fun textReply(
        context: Context,
        prompt: String,
        /** Local models: LOW for background work (memory extraction), so glasses questions and the chat go first. */
        priority: com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority =
            com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority.HIGH,
    ): String {
        val providerType = AiProviderPrefs.getProvider(context)

        return when (providerType) {
            AiProviderType.MOCK -> AiProviderReplies.mock(prompt)
            AiProviderType.COMPANY_BACKEND -> AiProviderReplies.COMPANY_BACKEND
            AiProviderType.CLI_RELAY -> {
                val modelOverride = if (AutomationPrefs.getProviderType(context) == AgentProviderType.PRO_SUBSCRIPTION) {
                    ProSubscriptionAiPrefs.getTasksModel(context)
                } else {
                    null
                }
                val result = CliRelayClient.voiceQuery(context, prompt, modelOverride = modelOverride)
                result.getOrElse { RelayErrorLocalizer.localizedMessage(context, it) }
            }

            AiProviderType.LOCAL_MODELS -> {
                localModelsProvider.streamChat(
                    context = context,
                    messages = listOf(mapOf("role" to "User", "content" to prompt)),
                    requestPriority = priority,
                )
            }
        }
    }

    suspend fun cancelCurrentGeneration(context: Context) {
        if (AiProviderPrefs.getProvider(context) == AiProviderType.LOCAL_MODELS) {
            localModelsProvider.cancelGeneration(com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner.CHAT)
        }
    }
}
