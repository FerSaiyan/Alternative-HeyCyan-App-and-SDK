package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ai.ChatAiService
import com.fersaiyan.cyanbridge.shared.ai.ChatMessage
import com.fersaiyan.cyanbridge.shared.ai.ChatResponse
import com.fersaiyan.cyanbridge.shared.ai.ImageAiService
import com.fersaiyan.cyanbridge.shared.ai.OpenAiCompatible
import com.fersaiyan.cyanbridge.shared.ai.RelayClient
import com.fersaiyan.cyanbridge.shared.ai.RelayMedia
import com.fersaiyan.cyanbridge.shared.ai.RelayTranscribeUnavailable
import com.fersaiyan.cyanbridge.shared.ai.VoiceAiService
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelUnavailableException
import com.fersaiyan.cyanbridge.shared.localmodels.RemoteInferenceUiState
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.RemoteOpenAi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSFileManager
import platform.Foundation.NSLocale
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Speech.SFSpeechRecognizer
import platform.Speech.SFSpeechRecognizerAuthorizationStatus
import platform.Speech.SFSpeechURLRecognitionRequest
import kotlin.coroutines.resume
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.getString

/**
 * Remote OpenAI-compatible server behind the "Local" AI provider (Android:
 * RemoteOpenAiPrefs): Ollama, LM Studio, llama.cpp server, vLLM, OpenRouter...
 * The API key lives in the Keychain. When enabled it takes priority over
 * on-device models, matching Android's remote toggle.
 */
object IosRemoteModelSettings {
    private const val KEYCHAIN_API_KEY = "remote_openai_api_key"

    val enabled: Boolean get() = RemoteOpenAi.enabled.get()
    val baseUrl: String get() = RemoteOpenAi.baseUrl.get().trim()
    val model: String get() = RemoteOpenAi.model.get().trim()
    val apiKey: String
        get() = IosSecurityRegistry.bridge?.keychainGet(KEYCHAIN_API_KEY)?.toKotlinBytes()?.decodeToString().orEmpty()

    /** True when chats should go to the configured server. */
    val isActive: Boolean get() = enabled && baseUrl.isNotBlank() && model.isNotBlank()

    fun savedDraft(status: String = "") = RemoteInferenceUiState(
        enabled = enabled,
        baseUrl = baseUrl,
        modelName = model,
        apiKey = apiKey,
        status = status,
    )

    /** Saves the draft and returns the status line to show. */
    suspend fun save(draft: RemoteInferenceUiState): String {
        val problem = IosRemoteOpenAiClient.validate(draft.baseUrl, draft.apiKey)
            ?: if (draft.enabled && draft.modelName.isBlank()) getString(Res.string.i18n_ios_models_remote_model_missing) else null
        if (problem != null && (draft.enabled || draft.baseUrl.isNotBlank())) return problem
        RemoteOpenAi.enabled.set(draft.enabled)
        RemoteOpenAi.baseUrl.set(draft.baseUrl.trim())
        RemoteOpenAi.model.set(draft.modelName.trim())
        IosSecurityRegistry.bridge?.let { bridge ->
            if (draft.apiKey.isBlank()) {
                bridge.keychainDelete(KEYCHAIN_API_KEY)
            } else {
                bridge.keychainSet(KEYCHAIN_API_KEY, draft.apiKey.encodeToByteArray().toNSData())
            }
        }
        PlatformLogger.i(TAG, "Remote model server saved (enabled=${draft.enabled}, model=${draft.modelName.trim()})")
        return getString(if (draft.enabled) Res.string.i18n_ios_models_remote_saved else Res.string.i18n_ios_models_remote_saved_disabled)
    }

    private const val TAG = "IosRemoteModel"
}

/** Minimal OpenAI chat-completions client (Android: RemoteOpenAiClient). */
internal object IosRemoteOpenAiClient {
    private val httpClient = PlatformHttpClient()

    /** Returns a user-facing problem with the URL/key pair, or null when it is usable. */
    suspend fun validate(baseUrl: String, apiKey: String): String? {
        val clean = baseUrl.trim().trimEnd('/')
        if (clean.isEmpty()) return getString(Res.string.i18n_ios_models_remote_url_missing)
        val scheme = clean.substringBefore("://", "").lowercase()
        if (scheme != "http" && scheme != "https") return getString(Res.string.i18n_ios_models_remote_url_scheme)
        val host = clean.substringAfter("://").substringBefore('/').substringBefore(':')
        if (host.isBlank()) return getString(Res.string.i18n_ios_models_remote_url_host)
        if ('?' in clean || '#' in clean) return getString(Res.string.i18n_ios_models_remote_url_query)
        if (apiKey.isNotBlank() && scheme == "http" && !isPrivateHost(host)) {
            return getString(Res.string.i18n_ios_models_remote_plain_http)
        }
        return null
    }

    suspend fun healthCheck(baseUrl: String, apiKey: String): String {
        validate(baseUrl, apiKey)?.let { return it }
        return runCatching {
            val response = httpClient.get(OpenAiCompatible.modelsUrl(baseUrl), authHeaders(apiKey))
            OpenAiCompatible.healthSummary(response.statusCode, response.body)
        }.getOrElse { getString(Res.string.i18n_ios_models_remote_unreachable, it.message.toString()) }
    }

    /** Same request and reply handling as Android's RemoteOpenAiClient (see [OpenAiCompatible]). */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun chat(messages: List<ChatMessage>, image: ByteArray? = null, imageMimeType: String = "image/jpeg"): String {
        val baseUrl = IosRemoteModelSettings.baseUrl
        val apiKey = IosRemoteModelSettings.apiKey
        validate(baseUrl, apiKey)?.let { error(it) }
        val payload = OpenAiCompatible.buildChatCompletionPayload(
            model = IosRemoteModelSettings.model,
            messages = messages.map { mapOf("role" to it.role, "content" to it.content) },
            maxTokens = 2048,
            temperature = 0.7,
            images = listOfNotNull(image?.let { bytes -> { OpenAiCompatible.EncodedAttachment(Base64.encode(bytes), imageMimeType) } }),
        )
        val url = OpenAiCompatible.chatCompletionsUrl(baseUrl)
        PlatformLogger.i(TAG, "chat -> $url model=${IosRemoteModelSettings.model} image=${image != null}")
        val response = httpClient.post(
            url,
            payload.toString(),
            authHeaders(apiKey) + ("Content-Type" to "application/json; charset=utf-8"),
        )
        check(response.isSuccessful) { "Remote server HTTP ${response.statusCode}: ${response.body.take(500)}" }
        return OpenAiCompatible.parseChatCompletion(response.body)
    }

    private fun authHeaders(apiKey: String): Map<String, String> =
        if (apiKey.isBlank()) emptyMap() else mapOf("Authorization" to "Bearer ${apiKey.trim()}")

    private fun isPrivateHost(host: String): Boolean {
        val h = host.lowercase()
        if (h == "localhost" || h.endsWith(".local") || !h.contains('.')) return true
        val octets = h.split('.').mapNotNull { it.toIntOrNull() }
        if (octets.size != 4) return false
        return octets[0] == 10 || octets[0] == 127 ||
            (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 100 && octets[1] in 64..127)
    }

    private const val TAG = "IosRemoteOpenAi"
}

/** Speech-to-text on the iPhone for recorded audio files (no relay account needed). */
@OptIn(ExperimentalForeignApi::class)
internal object IosOnDeviceTranscriber {
    /** Each request gets its own file: a question's words may be recognized while another recording is. */
    private var requests = 0

    /**
     * [onDeviceOnly]: never the server recognizer (a language without an on-device model gives ""), for words that are
     * only context (the on-device model's conversation).
     */
    suspend fun transcribe(audio: ByteArray, mimeType: String, onDeviceOnly: Boolean = false): String {
        if (audio.isEmpty() || !requestAuthorization()) return ""
        val extension = when {
            mimeType.contains("wav", ignoreCase = true) -> "wav"
            mimeType.contains("aac", ignoreCase = true) -> "aac"
            else -> "m4a"
        }
        // The app language, as the question recognizer (IosVoiceQuestion) and Android's on-device transcriber.
        val language = platformLanguageTag()
        val recognizer = SFSpeechRecognizer(locale = NSLocale(localeIdentifier = language))
        if (!recognizer.isAvailable()) return ""
        if (onDeviceOnly && !recognizer.supportsOnDeviceRecognition) return ""
        val path = "${NSTemporaryDirectory()}cyanbridge-transcribe-${++requests}.$extension"
        if (!IosMediaPlatform.writeFile(path, audio)) return ""
        val request = SFSpeechURLRecognitionRequest(uRL = NSURL.fileURLWithPath(path))
        if (recognizer.supportsOnDeviceRecognition) request.requiresOnDeviceRecognition = true
        val text = withTimeoutOrNull(120_000L) {
            suspendCancellableCoroutine { continuation ->
                val task = recognizer.recognitionTaskWithRequest(request) { result, error ->
                    if (!continuation.isActive) return@recognitionTaskWithRequest
                    when {
                        result?.isFinal() == true -> continuation.resume(result.bestTranscription.formattedString)
                        error != null -> {
                            PlatformLogger.w(TAG, "On-device transcription failed: ${error.localizedDescription}")
                            continuation.resume(result?.bestTranscription?.formattedString.orEmpty())
                        }
                    }
                }
                continuation.invokeOnCancellation { task.cancel() }
            }
        }.orEmpty()
        NSFileManager.defaultManager.removeItemAtPath(path, null)
        return text.trim()
    }

    private suspend fun requestAuthorization(): Boolean = suspendCancellableCoroutine { continuation ->
        SFSpeechRecognizer.requestAuthorization { status ->
            if (continuation.isActive) {
                continuation.resume(status == SFSpeechRecognizerAuthorizationStatus.SFSpeechRecognizerAuthorizationStatusAuthorized)
            }
        }
    }

    private const val TAG = "IosTranscriber"
}

/** Android LocalModelsProvider's message when the Local provider has no model (the chat shows it as a setup step). */
private suspend fun noLocalModel(): String = getString(Res.string.i18n_ios_models_no_local_model)

/**
 * Routing order (Android 2.6.0: GlassesAssistantRoutingPolicy + AiProviderRouter): Pro (Settings ▸ AI provider is Pro
 * and this iPhone is signed in to an active Pro account) goes straight to the relay with the account token and the
 * chosen Pro model; otherwise the Local provider: a remote server, else the on-device model, else a setup error
 * ([LocalModelUnavailableException]). Without Pro nothing goes to the free relay (it serves Gemini Live only).
 */
internal class IosRoutedChatAiService(private val relay: ChatAiService) : ChatAiService {
    override suspend fun chat(messages: List<ChatMessage>, model: String?): ChatResponse {
        if (IosProRouting.isActive) return relay.chat(messages, model ?: IosProSettingsStore.requestsModel)
        val reply = when {
            IosRemoteModelSettings.isActive -> runCatching { IosRemoteOpenAiClient.chat(messages) }
                .getOrElse { "Error: ${it.message ?: "remote server failed"}" }
            IosLocalModels.isActive -> runCatching { IosLocalModels.chat(messages) }
                .getOrElse { "Error: ${it.message ?: "on-device model failed"}" }
            // Android 2.6.0 (LocalModelsProvider): without Pro the Local provider answers, never the free relay.
            else -> throw LocalModelUnavailableException(noLocalModel())
        }
        return ChatResponse(ChatMessage("assistant", reply))
    }
}

internal class IosRoutedImageAiService(private val relay: ImageAiService) : ImageAiService {
    override suspend fun analyzeImage(imageData: ByteArray, prompt: String, mimeType: String): String {
        if (IosProRouting.isActive) return IosProRelay.analyzeImage(imageData, prompt, mimeType)
        if (!IosRemoteModelSettings.isActive) {
            if (IosLocalModels.isActive) {
                return runCatching { IosLocalModels.describeImage(imageData, prompt) }
                    .getOrElse { "Error: ${it.message ?: "on-device model failed"}" }
            }
            throw LocalModelUnavailableException(noLocalModel())
        }
        return runCatching { IosRemoteOpenAiClient.chat(listOf(ChatMessage("user", prompt)), imageData, mimeType) }
            .getOrElse { "Error: ${it.message ?: "remote server failed"}" }
    }
}

/**
 * Custom provider and Local: transcribe on the iPhone. Relay (Pro, free cloud): the account's speech-to-text, as
 * Android's RelayAudioTranscriptionProvider (the authenticated /api/pro/transcribe, then /audio-query with a transcription
 * prompt); the iPhone when both fail.
 */
internal class IosRoutedVoiceAiService : VoiceAiService {
    private val client = RelayClient(IosRelaySettings, IosHttpTransport)

    override suspend fun transcribe(audioData: ByteArray, mimeType: String): String {
        if (IosRemoteModelSettings.isActive || IosLocalModels.isActive) {
            return IosOnDeviceTranscriber.transcribe(audioData, mimeType)
        }
        return runCatching { relayTranscribe(audioData, mimeType) }
            .onFailure { PlatformLogger.w(TAG, "Relay transcription failed (${it.message}); using the iPhone recognizer") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: IosOnDeviceTranscriber.transcribe(audioData, mimeType)
    }

    private suspend fun relayTranscribe(audioData: ByteArray, mimeType: String): String {
        val extension = when {
            mimeType.contains("wav", ignoreCase = true) -> "wav"
            mimeType.contains("aac", ignoreCase = true) -> "aac"
            else -> "m4a"
        }
        val media = RelayMedia("audio.$extension") { audioData }
        val language = platformLanguageTag()
        if (audioData.size <= RelayClient.TRANSCRIBE_MAX_BYTES && !dedicatedUnavailable) {
            try {
                return client.transcribe(media, mimeType, language, timestamps = false, fallbackModel = IosProSettingsStore.questionsModel).text.trim()
            } catch (e: RelayTranscribeUnavailable) {
                PlatformLogger.i(TAG, "Relay has no dedicated transcription (${e.message}); using audio-query")
                dedicatedUnavailable = true
            }
        }
        val prompt = "Transcribe this audio accurately. Return only the plain transcript without markdown or commentary. " +
            "Primary language hint: $language."
        return client.audioQuery(media, prompt = prompt, modelOverride = IosProSettingsStore.questionsModel).getOrThrow().trim()
    }

    private companion object {
        const val TAG = "IosVoiceAi"
        /** The relay said it has no dedicated transcription; reset when the app restarts (as Android). */
        var dedicatedUnavailable = false
    }
}

/** Pro photo questions: the relay with the account token and the chosen Questions model (Android: CliRelayClient). */
internal object IosProRelay {
    private val transport: HttpTransport = IosHttpTransport
    private val client = RelayClient(IosRelaySettings, transport)

    /**
     * A Pro chat turn; [onDelta] gets the reply as it streams in (Android 2.6.0 VoiceQuestionFlow), so the glasses start
     * speaking with the first sentence. A stream that broke off keeps the text that already arrived.
     */
    suspend fun chat(messages: List<ChatMessage>, model: String?, onDelta: ((String) -> Unit)? = null): String =
        client.chat(
            chatId = null,
            prompt = messages.lastOrNull { it.role.equals("user", ignoreCase = true) }?.content.orEmpty(),
            messages = messages.map { mapOf("role" to it.role, "content" to it.content) },
            modelOverride = model ?: IosProSettingsStore.requestsModel,
            onDelta = onDelta,
        ).getOrElse {
            val partial = (it as? com.fersaiyan.cyanbridge.shared.ai.RelayStreamException)?.partialText.orEmpty()
            if (partial.isNotBlank()) return partial.also { _ -> PlatformLogger.w("IosProRelay", "Pro chat stream failed after ${partial.length} chars: ${it.message}") }
            PlatformLogger.e("IosProRelay", "Pro chat failed", it)
            freeCloudLimitReply(it)?.let { sentence -> return sentence }
            "Error: ${it.message ?: "Pro relay failed"}"
        }

    /** A new chat's title with the Pro Requests model; failures stay failures (never "Error: …" text). */
    suspend fun title(prompt: String): Result<String> = client.chat(
        chatId = null,
        prompt = prompt,
        messages = listOf(mapOf("role" to "user", "content" to prompt)),
        modelOverride = IosProSettingsStore.requestsModel,
    )

    suspend fun analyzeImage(imageData: ByteArray, prompt: String, mimeType: String, onDelta: ((String) -> Unit)? = null): String {
        val filename = if (mimeType.equals("image/png", ignoreCase = true)) "image.png" else "image.jpg"
        return client.imageQuery(
            image = RelayMedia(filename) { imageData },
            prompt = prompt,
            // Free cloud: null = the relay's default (cheap router), never the Pro choice.
            modelOverride = if (IosFreeCloud.isActive) null else IosProSettingsStore.imageQuestionsModel,
            onDelta = onDelta,
        ).getOrElse {
            // A stream that failed after text arrived keeps that text (Android AssistantProviderQueries.relayText).
            val partial = (it as? com.fersaiyan.cyanbridge.shared.ai.RelayStreamException)?.partialText.orEmpty()
            if (partial.isNotBlank()) return partial.also { _ -> PlatformLogger.w("IosProRelay", "Pro image stream failed after ${partial.length} chars: ${it.message}") }
            PlatformLogger.e("IosProRelay", "Pro image question failed", it)
            freeCloudLimitReply(it)?.let { sentence -> return sentence }
            "Error: ${it.message ?: "Pro relay failed"}"
        }
    }

    /**
     * 402 free_cloud_daily_limit (2.6.1 free cloud): today's free questions are used up. The relay's sentence (in the
     * app language), else the app's in the app language, is the answer the glasses speak (Android RelayErrorLocalizer),
     * and the download/trial offer appears ([IosFreeCloud.onDailyLimit]); null for any other error.
     */
    private fun freeCloudLimitReply(error: Throwable): String? = IosFreeCloud.limitSentence(error.message)
}
