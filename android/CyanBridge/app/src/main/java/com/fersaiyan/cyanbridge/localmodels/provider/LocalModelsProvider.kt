package com.fersaiyan.cyanbridge.localmodels.provider

import android.content.Context
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.engine.DecideOnceRequest
import com.fersaiyan.cyanbridge.localmodels.engine.SessionTurn
import com.fersaiyan.cyanbridge.localmodels.engine.SessionUnavailableException
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelUnavailableException
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtModelProbe
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.session.LocalModelLoadDetails
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelRuntime
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelProjectorStore
import com.fersaiyan.cyanbridge.localmodels.templates.PromptMessage
import com.fersaiyan.cyanbridge.localmodels.templates.PromptTemplateRegistry
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.remote.RemoteOpenAiClient
import com.fersaiyan.cyanbridge.localmodels.remote.RemoteOpenAiPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class LocalModelRequestPriority {
    HIGH,
    LOW,
}

/**
 * LiteRT-LM media requests: one user turn with the attachments, plus every system instruction
 * as the conversation's system turn. Inlining the instructions after the attachments made
 * Gemma 4 answer as if no recording/image had been attached. An empty user message means the
 * attachments are the whole user turn.
 */
internal data class MultimodalPrompt(val systemInstruction: String, val userRequest: String)

/**
 * Message role for per-request text that must not sit in the system turn (the current time): LiteRT media turns
 * put it at the start of the user turn so the system turn can be served from the prefill cache; every other path
 * treats it as one more system message.
 */
const val TURN_CONTEXT_ROLE = "turn_context"

/**
 * Message role for the photo note of a photo question decided with route tags (GenerationConfig.photoNote): a LiteRT
 * media turn places it with the photo, so the system turn stays the spoken questions' one; elsewhere it is one more
 * system message.
 */
const val PHOTO_NOTE_ROLE = "photo_note"

internal fun buildMultimodalPrompt(
    configuredSystemPrompt: String,
    messages: List<PromptMessage>,
): MultimodalPrompt {
    val systemInstructions = buildList {
        configuredSystemPrompt.trim().takeIf { it.isNotBlank() }?.let(::add)
        messages
            .filter { it.role.equals("system", ignoreCase = true) }
            .map { it.content.trim() }
            .filter { it.isNotBlank() }
            .forEach(::add)
    }.distinct()
    val userRequest = messages.lastOrNull { it.role.equals("user", ignoreCase = true) }
        ?.content
        ?: messages.lastOrNull()?.content.orEmpty()

    return MultimodalPrompt(systemInstructions.joinToString("\n\n"), userRequest)
}

class LocalModelsProvider {
    companion object {
        const val STATUS_MAX_TOKENS_REACHED = "__MAX_TOKENS_REACHED__"

        /**
         * True when a spoken question can go to a local model as audio instead of through on-device
         * STT, matching streamChat's choice of audio model: a LiteRT package with an audio encoder
         * (0.16 cannot report modalities, so its packages count), or a Gemma 3n/4 GGUF with a
         * projector. Text-only models (e.g. Qwen GGUFs) and remote servers keep STT.
         */
        fun hasLocalAudioModel(context: Context): Boolean {
            if (RemoteOpenAiPrefs.isActive(context)) return false
            return LocalModelStorageRepository.listInstalled(context).any { model ->
                when (LocalModelSettingsRepository.getForModel(context, model.id).modelRuntime) {
                    LocalModelRuntime.LITERT ->
                        runCatching { LiteRtModelProbe.mediaSupport(model.absolutePath) }.getOrNull()?.audio != false
                    LocalModelRuntime.LLAMA_CPP -> LocalModelProjectorStore.get(context, model) != null &&
                        GEMMA_AUDIO_FAMILY.containsMatchIn("${model.catalogId.orEmpty()} ${model.fileName}")
                    else -> false
                }
            }
        }

        private val GEMMA_AUDIO_FAMILY = Regex("gemma[-_]?(4|3n)", RegexOption.IGNORE_CASE)
    }

    /**
     * Loads the currently selected local model without starting generation. Glasses voice/image
     * flows call this as soon as their foreground session begins so model initialization overlaps
     * image transfer, the listening cue, and the user's question instead of sitting on the critical
     * path after those steps finish.
     *
     * Returns null when the request would not use a local model (remote backend, no selection, or a
     * remote-only runtime). It deliberately does not run a warm-up generation because that could
     * occupy the generation mutex when the real user request arrives.
     */
    suspend fun prepareSelectedModel(
        context: Context,
        onStatus: ((String) -> Unit)? = null,
    ): LocalModelLoadDetails? {
        return withContext(Dispatchers.IO) {
            if (RemoteOpenAiPrefs.isActive(context)) return@withContext null

            LocalModelStorageRepository.cleanupMissingModels(context)
            val selected = LocalModelStorageRepository.resolveSelectedModel(context) ?: return@withContext null
            val catalogEntry = LocalModelCatalogRepository.findById(selected.catalogId)
            val settings = LocalModelSettingsRepository.getForModel(context, selected.id)
            if (settings.modelRuntime == LocalModelRuntime.REMOTE_OPENAI) return@withContext null

            onStatus?.invoke("Preparing ${selected.displayName}...")
            LocalChatSessionManager.ensureModelLoaded(
                context = context,
                model = selected,
                catalogEntry = catalogEntry,
                settings = settings,
            )
        }
    }

    suspend fun streamChat(
        context: Context,
        messages: List<Map<String, String>>,
        onStatus: ((String) -> Unit)? = null,
        onToken: ((String) -> Unit)? = null,
        imagePaths: List<String> = emptyList(),
        audioPath: String? = null,
        requestPriority: LocalModelRequestPriority = LocalModelRequestPriority.HIGH,
        maxTokens: Int? = null,
        /** Prototype decide-once turn; honoured only by LiteRT-LM (see DecideOnceRequest). */
        decideOnce: DecideOnceRequest? = null,
        /** Multi-turn conversation kept open in LiteRT-LM (see SessionTurn); other runtimes have none. */
        session: SessionTurn? = null,
    ): String {
        return withContext(Dispatchers.IO) {
            // Check if remote OpenAI server is enabled.
            if (RemoteOpenAiPrefs.isActive(context)) {
                if (session?.continueExisting == true) throw SessionUnavailableException("Remote servers keep no session")
                return@withContext streamChatRemote(
                    context = context,
                    messages = messages.map { m ->
                        if (m["role"] == TURN_CONTEXT_ROLE || m["role"] == PHOTO_NOTE_ROLE) m + ("role" to "system") else m
                    },
                    onStatus = onStatus,
                    onToken = onToken,
                    imagePaths = imagePaths,
                    audioPath = audioPath,
                    maxTokens = maxTokens,
                )
            }

            LocalModelStorageRepository.cleanupMissingModels(context)
            val hasMediaAttachments = imagePaths.isNotEmpty() || !audioPath.isNullOrBlank()
            val preferred = LocalModelStorageRepository.resolveSelectedModel(context)
            val selected = (if (hasMediaAttachments) {
                val candidates = LocalModelStorageRepository.listInstalled(context)
                // A LiteRT package must carry the encoder the request needs: the v3 NPU builds are text-only, and
                // sending them a photo or a recording failed ("Vision executor should not be null", 2.5.0).
                fun litertCan(model: com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel): Boolean {
                    val media = runCatching { LiteRtModelProbe.mediaSupport(model.absolutePath) }.getOrNull() ?: return true
                    return (imagePaths.isEmpty() || media.vision) && (audioPath.isNullOrBlank() || media.audio)
                }
                fun mediaReady(model: com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel): Boolean {
                    val runtime = LocalModelSettingsRepository.getForModel(context, model.id).modelRuntime
                    return (runtime == LocalModelRuntime.LITERT && litertCan(model)) ||
                        (runtime == LocalModelRuntime.LLAMA_CPP && LocalModelProjectorStore.get(context, model) != null)
                }
                // Failed STT prefers a local LiteRT audio package. A GGUF with a projector can
                // consume the same audio when no LiteRT package is installed (native caps checked).
                if (!audioPath.isNullOrBlank()) {
                    preferred?.takeIf { LocalModelSettingsRepository.getForModel(context, it.id).modelRuntime == LocalModelRuntime.LITERT && litertCan(it) }
                        ?: candidates.firstOrNull { LocalModelSettingsRepository.getForModel(context, it.id).modelRuntime == LocalModelRuntime.LITERT && litertCan(it) }
                        ?: preferred?.takeIf(::mediaReady) ?: candidates.firstOrNull(::mediaReady)
                } else preferred?.takeIf(::mediaReady) ?: candidates.firstOrNull(::mediaReady)
            } else preferred)
                ?: throw LocalModelUnavailableException(
                    if (hasMediaAttachments && preferred != null) {
                        "${preferred.displayName} can't take ${if (imagePaths.isNotEmpty()) "photos" else "recordings"}. " +
                            "Download Gemma 4 E2B (GPU) in Configure Local Models for photo and voice questions."
                    } else {
                        "No local model is installed. Open Configure Local Models to download or import a GGUF model first."
                    },
                )

            val catalogEntry = LocalModelCatalogRepository.findById(selected.catalogId)
            val settings = LocalModelSettingsRepository.getForModel(context, selected.id)
            val templateId = settings.templateOverrideId
                ?: selected.promptTemplateId
                ?: catalogEntry?.promptTemplateId
                ?: PromptTemplateRegistry.inferForFileName(selected.fileName)
                ?: "generic_chatml"

            val systemPrompt = buildString {
                val settingsSystem = settings.systemPromptOverride.trim()
                if (settingsSystem.isNotBlank()) {
                    append(settingsSystem)
                }
            }

            val litertMediaTurn = hasMediaAttachments && settings.modelRuntime == LocalModelRuntime.LITERT
            val chatMessages = messages
                .mapNotNull { m ->
                    // Turn context is a system message everywhere except a LiteRT media turn (see TURN_CONTEXT_ROLE).
                    val role = m["role"]?.trim().orEmpty()
                        .let { if ((it == TURN_CONTEXT_ROLE || it == PHOTO_NOTE_ROLE) && !litertMediaTurn) "system" else it }
                    val content = m["content"]?.trim().orEmpty()
                    // A media request's user turn may be the attachment alone (a spoken question as bare audio).
                    val keepEmpty = hasMediaAttachments && role.equals("user", ignoreCase = true)
                    if (role.isBlank() || (content.isBlank() && !keepEmpty)) null else PromptMessage(role = role, content = content)
                }

            // LiteRT takes one user prompt alongside image/audio attachments; system instructions
            // go to its system turn instead of being dropped.
            val turnContext = chatMessages.filter { it.role == TURN_CONTEXT_ROLE }.joinToString("\n") { it.content }
                .takeIf { litertMediaTurn && it.isNotBlank() }
            val photoNote = chatMessages.filter { it.role == PHOTO_NOTE_ROLE }.joinToString("\n") { it.content }
                .takeIf { litertMediaTurn && imagePaths.isNotEmpty() && it.isNotBlank() }
            val litertMedia = if (litertMediaTurn) {
                buildMultimodalPrompt(systemPrompt, chatMessages.filterNot { it.role == TURN_CONTEXT_ROLE || it.role == PHOTO_NOTE_ROLE })
            } else null
            val effectivePrompt = if (session?.continueExisting == true) {
                // The open conversation already has the system turn and earlier turns: send only this one.
                chatMessages.lastOrNull { it.role.equals("user", ignoreCase = true) }?.content.orEmpty()
            } else if (litertMedia != null) {
                litertMedia.userRequest
            } else if (hasMediaAttachments) {
                val lastUser = chatMessages.indexOfLast { it.role.equals("user", true) }
                require(lastUser >= 0) { "Media request needs a user message" }
                val withMedia = chatMessages.mapIndexed { index, message ->
                    if (index == lastUser) message.copy(content = "<cyanbridge_media>\n${message.content}") else message
                }
                PromptTemplateRegistry.renderPrompt(templateId, systemPrompt, withMedia)
            } else {
                // For text-only, use the full template-rendered prompt
                PromptTemplateRegistry.renderPrompt(
                    templateId = templateId,
                    systemPrompt = systemPrompt,
                    messages = chatMessages,
                )
            }

            onStatus?.invoke("Loading ${selected.displayName}...")
            val loadDetails = LocalChatSessionManager.ensureModelLoaded(
                context = context,
                model = selected,
                catalogEntry = catalogEntry,
                settings = settings,
            )
            onStatus?.invoke(generationStatus(loadDetails.activeBackend))
            if (!loadDetails.fallbackReason.isNullOrBlank()) {
                if (loadDetails.activeBackend == LocalComputeBackend.CPU) {
                    onStatus?.invoke("GPU unavailable, using CPU")
                } else {
                    onStatus?.invoke("GPU active (audio/vision backend disabled)")
                }
            }

            val firstReply = LocalChatSessionManager.streamGenerate(
                settings = settings,
                prompt = effectivePrompt,
                onToken = { token -> onToken?.invoke(token) },
                imagePaths = imagePaths,
                audioPath = audioPath,
                requestPriority = requestPriority,
                maxTokensOverride = maxTokens,
                systemInstruction = litertMedia?.systemInstruction,
                decideOnce = decideOnce,
                session = session,
                turnContext = turnContext,
                photoNote = photoNote,
            )

            val firstCapped = LocalChatSessionManager.consumeLastGenerationCappedFlag()
            if (firstCapped) {
                onStatus?.invoke(STATUS_MAX_TOKENS_REACHED)
            }

            // Reloading would drop the session; its caller handles an empty reply.
            if (firstReply.isNotBlank() || session != null) {
                return@withContext firstReply
            }

            onStatus?.invoke("Loading model and retrying...")
            runCatching { LocalChatSessionManager.unload() }

            onStatus?.invoke("Reloading ${selected.displayName}...")
            val reloadDetails = LocalChatSessionManager.ensureModelLoaded(
                context = context,
                model = selected,
                catalogEntry = catalogEntry,
                settings = settings,
            )
            onStatus?.invoke(generationStatus(reloadDetails.activeBackend))
            if (!reloadDetails.fallbackReason.isNullOrBlank()) {
                if (reloadDetails.activeBackend == LocalComputeBackend.CPU) {
                    onStatus?.invoke("GPU unavailable, using CPU")
                } else {
                    onStatus?.invoke("GPU active (audio/vision backend disabled)")
                }
            }

            val retryReply = LocalChatSessionManager.streamGenerate(
                settings = settings,
                prompt = effectivePrompt,
                onToken = { token -> onToken?.invoke(token) },
                imagePaths = imagePaths,
                audioPath = audioPath,
                requestPriority = requestPriority,
                maxTokensOverride = maxTokens,
                systemInstruction = litertMedia?.systemInstruction,
                decideOnce = decideOnce,
                turnContext = turnContext,
                photoNote = photoNote,
            )

            val retryCapped = LocalChatSessionManager.consumeLastGenerationCappedFlag()
            if (retryCapped) {
                onStatus?.invoke(STATUS_MAX_TOKENS_REACHED)
            }

            if (retryReply.isNotBlank()) {
                retryReply
            } else {
                "I couldn't generate a reply yet. The local model was reloaded, please try once more."
            }
        }
    }

    /**
     * Routes the request to a remote OpenAI-compatible server (Ollama, llama.cpp, vLLM, etc.).
     */
    private suspend fun streamChatRemote(
        context: Context,
        messages: List<Map<String, String>>,
        onStatus: ((String) -> Unit)?,
        onToken: ((String) -> Unit)?,
        imagePaths: List<String>,
        audioPath: String?,
        maxTokens: Int?,
    ): String {
        val model = RemoteOpenAiPrefs.getModel(context)
        val baseUrl = RemoteOpenAiPrefs.getBaseUrl(context)
        onStatus?.invoke("Remote: $model @ ${baseUrl.substringBefore("/v1")}")

        return try {
            RemoteOpenAiClient.chatCompletionStreaming(
                context = context,
                messages = messages,
                maxTokens = maxTokens ?: 2048,
                onToken = onToken,
                imagePaths = imagePaths,
                audioPath = audioPath,
            )
        } catch (e: Exception) {
            onStatus?.invoke("Remote error: ${e.message}")
            throw e
        }
    }

    suspend fun cancelGeneration() {
        LocalChatSessionManager.cancelActiveGeneration()
    }

    /**
     * Photo questions: prefill the part that arrived first ([imagePath] or [audioPath]) under the system turn
     * [streamChat] will build from [systemMessage] for the LiteRT photo + recording request. Loads the selected
     * model if needed; false when the selected model is not LiteRT or nothing could be prepared.
     */
    suspend fun preparePhotoQuestion(
        context: Context,
        systemMessage: String,
        imagePath: String?,
        audioPath: String?,
        turnContext: String?,
        /** The photo note of a photo question decided with route tags (see [PHOTO_NOTE_ROLE]); null otherwise. */
        photoNote: String? = null,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (RemoteOpenAiPrefs.isActive(context)) return@withContext false
            val selected = LocalModelStorageRepository.resolveSelectedModel(context) ?: return@withContext false
            val settings = LocalModelSettingsRepository.getForModel(context, selected.id)
            if (settings.modelRuntime != LocalModelRuntime.LITERT) return@withContext false
            // streamChat sends the question to a model with both encoders; a text-only selection is not it.
            val media = runCatching { LiteRtModelProbe.mediaSupport(selected.absolutePath) }.getOrNull()
            if (media != null && !(media.vision && media.audio)) return@withContext false
            LocalChatSessionManager.ensureModelLoaded(
                context = context,
                model = selected,
                catalogEntry = LocalModelCatalogRepository.findById(selected.catalogId),
                settings = settings,
            )
            // The same system turn streamChat builds for a LiteRT media request.
            val system = buildMultimodalPrompt(
                settings.systemPromptOverride.trim(),
                listOf(PromptMessage(role = "System", content = systemMessage.trim()), PromptMessage(role = "User", content = "")),
            ).systemInstruction
            LocalChatSessionManager.prepareFirstPart(settings, system, imagePath, audioPath, turnContext, photoNote)
        }

    /**
     * The system turn of local spoken and photo questions changed ([systemMessage], built like [streamChat]'s): primes
     * it in the selected LiteRT model if that model is already loaded (no load just for this).
     */
    suspend fun primeSpokenSystemTurn(context: Context, systemMessage: String) =
        withContext(Dispatchers.IO) {
            if (RemoteOpenAiPrefs.isActive(context)) return@withContext
            val selected = LocalModelStorageRepository.resolveSelectedModel(context) ?: return@withContext
            val settings = LocalModelSettingsRepository.getForModel(context, selected.id)
            if (settings.modelRuntime != LocalModelRuntime.LITERT) return@withContext
            val system = buildMultimodalPrompt(
                settings.systemPromptOverride.trim(),
                listOf(PromptMessage(role = "System", content = systemMessage.trim()), PromptMessage(role = "User", content = "")),
            ).systemInstruction
            LocalChatSessionManager.primeSystemTurn(settings, system)
        }

    private fun generationStatus(backend: LocalComputeBackend): String {
        return when (backend) {
            LocalComputeBackend.NPU_EXPERIMENTAL -> "Generating (NPU)..."
            LocalComputeBackend.GPU -> "Generating (GPU)..."
            LocalComputeBackend.CPU -> "Generating (CPU)..."
        }
    }
}
