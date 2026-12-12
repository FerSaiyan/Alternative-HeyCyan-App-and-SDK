package com.fersaiyan.cyanbridge.shared.ui.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fersaiyan.cyanbridge.shared.chat.ChatAttachmentsUiState
import com.fersaiyan.cyanbridge.shared.chat.ChatComposerPrimaryAction
import com.fersaiyan.cyanbridge.shared.chat.ChatComposerUiState
import com.fersaiyan.cyanbridge.shared.chat.ChatMessage
import com.fersaiyan.cyanbridge.shared.chat.ChatModelInfo
import com.fersaiyan.cyanbridge.shared.chat.ChatRepository
import com.fersaiyan.cyanbridge.shared.chat.ChatRole
import com.fersaiyan.cyanbridge.shared.chat.ChatThreadEvent
import com.fersaiyan.cyanbridge.shared.chat.ChatThreadStateReducer
import com.fersaiyan.cyanbridge.shared.chat.ChatThreadUiState
import com.fersaiyan.cyanbridge.shared.chat.ChatTitles
import com.fersaiyan.cyanbridge.shared.chat.DailySummaryProgressUiState
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelUnavailableException
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.ui.UiMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.getString

/** What a chat screen was opened with (Android: the Activity extras). */
data class ChatThreadArgs(
    val chatId: String? = null,
    /** Creates a thread with this title when [chatId] is null. */
    val createThreadTitle: String? = null,
    val prefill: String? = null,
    val dailyReview: Boolean = false,
    val dailyReviewDate: String? = null,
    val dailyReviewLookbackDays: Int? = null,
)

data class DailyReviewConfig(val date: String?, val lookbackDays: Int)

data class ChatReplyRequest(
    val chatId: String,
    val prompt: String,
    val imagePaths: List<String>,
    val audioPath: String?,
    /** Set in a daily review chat. */
    val review: DailyReviewConfig?,
)

/** Streaming callbacks for local models, called on the main thread. */
interface ChatReplyStream {
    fun onStatus(status: String)
    fun onToken(token: String)
    fun onMaxTokensReached() {}
}

/** Reply generation, appearance and platform details behind the chat screen. */
interface ChatThreadBackend {
    fun modelInfo(): ChatModelInfo

    /** User and assistant bubble colors (ARGB); null keeps the theme color. */
    fun bubbleColors(): Pair<Int?, Int?>
    suspend fun wallpaper(): ImageBitmap?

    /** The assistant reply to the newest user message of [ChatReplyRequest.chatId]. */
    suspend fun reply(request: ChatReplyRequest, stream: ChatReplyStream?): String

    /**
     * A cloud model's title for a new cloud chat, asked with [prompt]. Only a success is used as the title;
     * signed out, offline, no plan or any relay failure is a failure (never error text as a success), and the
     * chat is then titled with its cropped first question. Local model chats never call this.
     */
    suspend fun cloudTitle(prompt: String): Result<String> = Result.failure(UnsupportedOperationException("No cloud titles"))

    suspend fun cancelGeneration()

    /** Runs after a normal reply of [chatId] was stored (Android: memory extraction). */
    suspend fun onReplyStored(chatId: String, prompt: String, reply: String) {}
    fun relayUnavailableHint(text: String): String? = null

    /** The question sent when only media is attached. */
    val mediaPrompt: String get() = "Please analyze the attached media."

    fun formatUserMessage(text: String, imagePaths: List<String>, audioPath: String?): String {
        val suffix = buildString {
            if (imagePaths.isNotEmpty()) append("\n[Attached ${imagePaths.size} image(s)]")
            if (audioPath != null) append("\n[Attached voice note]")
        }
        return (text + suffix).trim()
    }

    /** Daily facts review chats; null where the platform has none. */
    val dailyReview: DailyReviewBackend? get() = null
}

/** The daily facts review protocol run inside a chat (Android). */
interface DailyReviewBackend {
    fun retentionDays(): Int
    fun savedConfig(chatId: String): DailyReviewConfig?
    fun save(chatId: String, date: String, lookbackDays: Int)

    /** The model's opening message for the review. */
    suspend fun kickoff(chatId: String, review: DailyReviewConfig, stream: ChatReplyStream?): String

    /** Applies the model's [raw] answer to the queue and stores the assistant messages. */
    suspend fun handleReply(chatId: String, review: DailyReviewConfig, userPrompt: String, raw: String)
    suspend fun queueStatus(date: String): String
}

/** Microphone capture of a voice note attached to the next message. */
interface ChatVoiceRecorder {
    /** False when the host has to ask for microphone permission first. */
    fun hasPermission(): Boolean

    /** Starts capturing; false when the microphone could not be opened. */
    suspend fun start(): Boolean

    /** Stops capturing; returns the recorded file when [keep] is set and audio was captured. */
    suspend fun stop(keep: Boolean): String?

    /** Stops and discards a running capture (the screen is gone). */
    fun release()
}

sealed interface ChatThreadEffect {
    data class Message(val message: UiMessage) : ChatThreadEffect
    data object PromptLocalModelSetup : ChatThreadEffect

    /** The installed local models can't run this request (e.g. a recording sent to a text-only model). */
    data class LocalModelNeedsSetup(val message: String) : ChatThreadEffect
    data object RequestMicrophonePermission : ChatThreadEffect

    /** A local model failed; the host may offer to send logs. */
    data class LocalGenerationFailed(val error: Throwable, val imageCount: Int, val hasAudio: Boolean) : ChatThreadEffect
}

class ChatThreadViewModel(
    private val repository: ChatRepository,
    private val backend: ChatThreadBackend,
    private val recorder: ChatVoiceRecorder,
    private val now: () -> Long = ::platformCurrentTimeMillis,
) : ViewModel() {
    var state by mutableStateOf(ChatThreadUiState())
        private set
    var composer by mutableStateOf(ChatComposerUiState())
        private set
    var modelBadge by mutableStateOf<String?>(null)
        private set
    var dailySummaryProgress by mutableStateOf<DailySummaryProgressUiState?>(null)
        private set
    var dailyReviewQueueStatus by mutableStateOf<String?>(null)
        private set
    var userBubbleColor by mutableStateOf<Int?>(null)
        private set
    var assistantBubbleColor by mutableStateOf<Int?>(null)
        private set
    var wallpaper by mutableStateOf<ImageBitmap?>(null)
        private set
    var isThinking by mutableStateOf(false)
        private set
    var chatId by mutableStateOf<String?>(null)
        private set
    var appearanceMenuVisible by mutableStateOf(false)
    var isRecording by mutableStateOf(false)
        private set
    private var pendingImages by mutableStateOf<List<String>>(emptyList())
    private var pendingAudio by mutableStateOf<String?>(null)

    val modelInfo: ChatModelInfo get() = backend.modelInfo()

    val visibleMessages: List<ChatMessage>
        get() = ChatThreadStateReducer.visibleMessages(state.messages, chatId.orEmpty(), state.streamingAssistantText, now())

    val attachments: ChatAttachmentsUiState
        get() {
            val imageCount = pendingImages.size
            val hasAudio = pendingAudio != null
            val label = if (imageCount == 0 && !hasAudio && !isRecording) {
                null
            } else {
                buildString {
                    if (imageCount > 0) append("$imageCount image(s)")
                    if (hasAudio) {
                        if (isNotBlank()) append(" · ")
                        append("voice note")
                    }
                    if (isRecording) {
                        if (isNotBlank()) append(" · ")
                        append("recording voice note")
                    }
                    append(" attached")
                }
            }
            return ChatAttachmentsUiState(label = label, isRecording = isRecording)
        }

    private val effectChannel = Channel<ChatThreadEffect>(Channel.BUFFERED)
    val effects = effectChannel.receiveAsFlow()

    private val review = backend.dailyReview
    private var isReview = false
    private var reviewDate: String? = null
    private var reviewLookbackDays = 1
    private val reviewConfig get() = DailyReviewConfig(reviewDate, reviewLookbackDays)

    private val threadMutex = Mutex()
    private val messageWriteMutex = Mutex()
    private var opened = false
    private var refreshRequestId = 0L
    private var pendingRequests = 0
    private var localGenerationRunning = false
    private var recordingTimeout: Job? = null
    private var dailySummaryProgressJob: Job? = null

    /** Opens the screen's thread once; later calls (a recreated host) keep the current state. */
    fun openOnce(args: ChatThreadArgs) {
        if (opened) return
        open(args, kickoff = true)
    }

    /** Switches to the thread in [args]; with [kickoff] an empty daily review chat starts the review. */
    fun open(args: ChatThreadArgs, kickoff: Boolean) {
        opened = true
        isReview = args.dailyReview
        reviewDate = args.dailyReviewDate
        val retention = review?.retentionDays() ?: 1
        reviewLookbackDays = (args.dailyReviewLookbackDays ?: retention).coerceIn(1, retention.coerceAtLeast(1))
        chatId = args.chatId
        reduce(ChatThreadEvent.Loaded(thread = null, messages = emptyList()))
        dailyReviewQueueStatus = null
        args.prefill?.takeIf { it.isNotBlank() }?.let(::updateComposerText)
        refreshModelBadge("Ready")
        updateComposer()
        refreshAppearance()
        viewModelScope.launch {
            if (chatId == null) {
                args.createThreadTitle?.takeIf { it.isNotBlank() }
                    ?.let { title -> chatId = repository.createThread(title, now()).id }
            }
            restoreReviewConfig()
            registerReviewThread()
            if (chatId?.let { repository.getThread(it) } == null) chatId = null
            refreshMessages()
            refreshQueueStatus()
            val cid = chatId
            if (kickoff && isReview && cid != null && repository.listMessages(cid).isEmpty()) kickoffReview(cid)
        }
    }

    fun onResume() {
        refreshAppearance()
        refreshModelBadge("Ready")
        updateComposer()
        refreshMessages()
        refreshQueueStatus()
    }

    /** The provider or model changed (e.g. picked from the appearance menu). */
    fun refreshModel() {
        refreshModelBadge("Ready")
        updateComposer()
    }

    fun refreshAppearance() {
        val (user, assistant) = backend.bubbleColors()
        userBubbleColor = user
        assistantBubbleColor = assistant
        viewModelScope.launch { wallpaper = backend.wallpaper() }
    }

    fun updateComposerText(value: String) = reduce(ChatThreadEvent.ComposerTextChanged(value))

    fun addImageAttachment(path: String) {
        pendingImages = pendingImages + path
    }

    fun clearAttachments() {
        pendingImages = emptyList()
        pendingAudio = null
    }

    /** Shows the daily summary worker's progress; [bulletTotal] 0 hides it. */
    fun showDailySummaryProgress(bulletTotal: Int, bulletDone: Int = 0, stage: String? = null, etaMs: Long = 0L) {
        dailySummaryProgressJob?.cancel()
        if (bulletTotal <= 0) {
            dailySummaryProgress = null
            return
        }
        val done = bulletDone.coerceIn(0, bulletTotal)
        val etaSeconds = (etaMs.coerceAtLeast(0L) / 1000L).coerceAtLeast(0L)
        val etaText = if (etaSeconds >= 60L) "~${etaSeconds / 60L}m ${etaSeconds % 60L}s" else "~${etaSeconds}s"
        val percent = ((done.toDouble() / bulletTotal.toDouble()) * 100.0).toInt().coerceIn(0, 100)
        dailySummaryProgressJob = viewModelScope.launch {
            val stageText = stage?.trim().orEmpty().ifBlank { getString(Res.string.i18n_chat_summary_queued) }
            dailySummaryProgress = DailySummaryProgressUiState(
                label = getString(Res.string.i18n_chat_summary_progress, done, bulletTotal, stageText, etaText),
                progress = percent / 100f,
            )
        }
    }

    fun onPrimaryAction() {
        if (localGenerationRunning) {
            viewModelScope.launch { backend.cancelGeneration() }
            return
        }
        val hasMedia = pendingImages.isNotEmpty() || pendingAudio != null
        val model = backend.modelInfo()
        if (model.localModelMissing && !hasMedia) {
            effectChannel.trySend(ChatThreadEffect.PromptLocalModelSetup)
            return
        }
        val text = state.composerText.trim()
        viewModelScope.launch {
            if (isRecording) stopRecording(keep = true)
            if (text.isNotEmpty() || hasMedia) {
                send(text)
                updateComposerText("")
            }
        }
    }

    fun onRecordAudio() {
        when {
            isRecording -> viewModelScope.launch { stopRecording(keep = true) }
            recorder.hasPermission() -> startRecording()
            else -> effectChannel.trySend(ChatThreadEffect.RequestMicrophonePermission)
        }
    }

    /** Starts a voice note once microphone permission is granted. */
    fun startRecording() {
        if (isRecording) return
        if (!recorder.hasPermission()) {
            effectChannel.trySend(ChatThreadEffect.RequestMicrophonePermission)
            return
        }
        viewModelScope.launch {
            if (!recorder.start()) return@launch notify(getString(Res.string.i18n_chat_unable_start_recording))
            isRecording = true
            notify("Recording... up to 30 seconds")
            recordingTimeout = viewModelScope.launch {
                delay(MAX_VOICE_NOTE_MILLIS)
                stopRecording(keep = true)
            }
        }
    }

    private suspend fun stopRecording(keep: Boolean) {
        recordingTimeout?.cancel()
        recordingTimeout = null
        if (!isRecording) return
        isRecording = false
        val path = recorder.stop(keep)
        if (!keep) return
        if (path != null) {
            pendingAudio = path
            notify("Voice note attached")
        } else {
            notify(getString(Res.string.i18n_chat_unable_attach_voice_note))
        }
    }

    private fun send(text: String) {
        val images = pendingImages
        val audio = pendingAudio
        val prompt = text.ifBlank { if (images.isNotEmpty() || audio != null) backend.mediaPrompt else "" }
        if (prompt.isBlank()) return
        clearAttachments()
        viewModelScope.launch {
            val (cid, isFirstMessage) = messageWriteMutex.withLock {
                val cid = ensureChatThread()
                val isFirst = repository.listMessages(cid).isEmpty()
                repository.addMessage(cid, ChatRole.USER, backend.formatUserMessage(prompt, images, audio), now())
                cid to isFirst
            }
            refreshMessages()
            val request = ChatReplyRequest(cid, prompt, images, audio, reviewConfig.takeIf { isReview })
            // Only typed text names the chat: a photo or voice note alone is sent with the media prompt.
            startGeneration(request, titleQuestion = if (isFirstMessage) text else null)
        }
    }

    private suspend fun ensureChatThread(): String = threadMutex.withLock {
        chatId?.let { return@withLock it }
        val created = repository.createThread(title = null, nowMs = now())
        chatId = created.id
        registerReviewThread()
        reduce(ChatThreadEvent.ThreadChanged(created))
        created.id
    }

    /** With [titleQuestion] (the first message's text) the chat is titled once the reply is stored. */
    private fun startGeneration(request: ChatReplyRequest, titleQuestion: String?) {
        viewModelScope.launch {
            requestStarted()
            val useLocalStreaming = backend.modelInfo().usesLocalModels
            var maxTokensReached = false
            if (useLocalStreaming) beginLocalGeneration()
            try {
                val stream = if (useLocalStreaming) {
                    tokenStream(onMaxTokens = {
                        maxTokensReached = true
                        viewModelScope.launch { notify(getString(Res.string.i18n_chat_reply_capped)) }
                    })
                } else {
                    null
                }
                val reply = backend.reply(request, stream)
                showRelayHint(reply)

                if (request.review != null) {
                    review?.handleReply(request.chatId, request.review, request.prompt, reply)
                    refreshQueueStatus()
                } else {
                    val streamed = state.streamingAssistantText.orEmpty().trim()
                    val finalReply = when {
                        useLocalStreaming && streamed.isNotBlank() -> streamed
                        reply.isNotBlank() -> reply
                        streamed.isNotBlank() -> streamed
                        useLocalStreaming -> getString(Res.string.i18n_chat_no_reply_yet)
                        else -> getString(Res.string.i18n_chat_no_reply)
                    }
                    val stored = if (maxTokensReached && finalReply.isNotBlank()) {
                        finalReply.trimEnd() + "\n\n" + getString(Res.string.i18n_chat_stopped_max_tokens)
                    } else {
                        finalReply
                    }
                    repository.addMessage(request.chatId, ChatRole.ASSISTANT, stored, now())
                    reduce(ChatThreadEvent.GenerationFinished())
                    if (titleQuestion != null) generateTitle(request.chatId, titleQuestion)
                    viewModelScope.launch { backend.onReplyStored(request.chatId, request.prompt, stored) }
                }
                refreshMessages()
            } catch (_: CancellationException) {
                val partial = state.streamingAssistantText.orEmpty().trim()
                if (partial.isNotBlank()) {
                    withContext(NonCancellable) { repository.addMessage(request.chatId, ChatRole.ASSISTANT, partial, now()) }
                    reduce(ChatThreadEvent.GenerationFinished())
                    refreshMessages()
                }
                notify("Generation stopped")
            } catch (t: Throwable) {
                val unavailable = LocalModelUnavailableException.findIn(t)
                if (unavailable != null) {
                    // A setup step (no model, or none takes this attachment), not a crash: no log-report prompt.
                    PlatformLogger.w(TAG, "Local model unavailable: ${unavailable.message}")
                    effectChannel.send(ChatThreadEffect.LocalModelNeedsSetup(unavailable.message ?: getString(Res.string.i18n_chat_configure_local_models_first)))
                } else {
                    PlatformLogger.e(TAG, "Assistant generation failed", t)
                    if (useLocalStreaming) {
                        effectChannel.send(ChatThreadEffect.LocalGenerationFailed(t, request.imagePaths.size, request.audioPath != null))
                    }
                    showRelayHint(t.message)
                    notify(t.message ?: getString(Res.string.i18n_chat_failed_response))
                }
            } finally {
                endGeneration()
            }
        }
    }

    private fun kickoffReview(cid: String) {
        val review = review ?: return
        val config = reviewConfig
        viewModelScope.launch {
            requestStarted()
            val useLocalStreaming = backend.modelInfo().usesLocalModels
            if (useLocalStreaming) beginLocalGeneration()
            try {
                val reply = review.kickoff(cid, config, if (useLocalStreaming) tokenStream(onMaxTokens = null) else null)
                showRelayHint(reply)
                review.handleReply(cid, config, "Start daily facts review", reply)
                refreshQueueStatus()
                refreshMessages()
            } catch (t: Throwable) {
                showRelayHint(t.message)
                notify(t.message ?: getString(Res.string.i18n_chat_failed_review))
            } finally {
                endGeneration()
            }
        }
    }

    private fun beginLocalGeneration() {
        localGenerationRunning = true
        reduce(ChatThreadEvent.GenerationStarted())
        updateComposer()
        refreshModelBadge("Loading")
        refreshMessages()
    }

    private fun endGeneration() {
        localGenerationRunning = false
        reduce(ChatThreadEvent.GenerationFinished())
        updateComposer()
        refreshModelBadge("Ready")
        refreshMessages()
        requestFinished()
    }

    /** Streams tokens into the pending bubble; without [onMaxTokens] every status goes to the badge. */
    private fun tokenStream(onMaxTokens: (() -> Unit)?) = object : ChatReplyStream {
        override fun onStatus(status: String) = refreshModelBadge(status)

        override fun onToken(token: String) =
            reduce(ChatThreadEvent.StreamUpdated(state.streamingAssistantText.orEmpty() + token))

        override fun onMaxTokensReached() = onMaxTokens?.invoke() ?: Unit
    }

    private fun generateTitle(chatId: String, question: String) {
        requestStarted()
        viewModelScope.launch {
            try {
                if (repository.updateThreadTitle(chatId, threadTitle(question), now())) refreshMessages()
            } finally {
                requestFinished()
            }
        }
    }

    /**
     * A local model chat (or one started without text) is titled with its cropped question: free, instant and
     * offline. A cloud chat asks the cloud and falls back to the cropped question on any failure.
     */
    private suspend fun threadTitle(question: String): String {
        if (question.isBlank() || backend.modelInfo().usesLocalModels) return ChatTitles.fromQuestion(question)
        val cloud = try {
            backend.cloudTitle(titlePrompt(question))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }
        cloud.exceptionOrNull()?.let { PlatformLogger.i(TAG, "No cloud title (${it::class.simpleName}); using the question") }
        return sanitizeThreadTitle(cloud.getOrNull(), question)
    }

    private fun requestStarted() {
        pendingRequests += 1
        isThinking = pendingRequests > 0
    }

    private fun requestFinished() {
        pendingRequests = (pendingRequests - 1).coerceAtLeast(0)
        isThinking = pendingRequests > 0
    }

    private fun refreshModelBadge(status: String) {
        modelBadge = backend.modelInfo().badge(status)
    }

    private fun updateComposer() {
        composer = when {
            localGenerationRunning -> ChatComposerUiState(
                isTextInputEnabled = false,
                isMediaEnabled = false,
                primaryAction = ChatComposerPrimaryAction.STOP_GENERATION,
            )
            backend.modelInfo().localModelMissing -> ChatComposerUiState(
                hint = "Install/select a local model to start chatting",
                isTextInputEnabled = true,
                isMediaEnabled = false,
                primaryAction = ChatComposerPrimaryAction.CONFIGURE_LOCAL_MODEL,
            )
            // Media stays actionable so unsupported providers can explain their requirement.
            else -> ChatComposerUiState(isTextInputEnabled = true, isMediaEnabled = true)
        }
    }

    private suspend fun restoreReviewConfig() {
        val cid = chatId ?: return
        if (!isReview) {
            review?.savedConfig(cid)?.let { stored ->
                isReview = true
                reviewDate = stored.date
                reviewLookbackDays = stored.lookbackDays.coerceAtLeast(1)
                return
            }
        }
        if (isReview && reviewDate.isNullOrBlank()) {
            val title = repository.getThread(cid)?.title.orEmpty()
            Regex("Daily review \\((\\d{4}-\\d{2}-\\d{2})\\)").find(title)?.groupValues?.getOrNull(1)
                ?.takeIf { it.isNotBlank() }
                ?.let { reviewDate = it }
        }
    }

    private fun registerReviewThread() {
        if (!isReview) return
        val cid = chatId ?: return
        val date = reviewDate?.trim().orEmpty()
        if (date.isBlank()) return
        review?.save(cid, date, reviewLookbackDays)
    }

    fun refreshMessages() {
        val cid = chatId
        val requestId = ++refreshRequestId
        if (cid == null) {
            reduce(ChatThreadEvent.Loaded(thread = null, messages = emptyList()))
            dailyReviewQueueStatus = null
            return
        }
        viewModelScope.launch {
            val thread = repository.getThread(cid)
            val stored = repository.listMessages(cid)
            if (requestId != refreshRequestId || cid != chatId) return@launch
            val firstQuestion = { stored.firstOrNull { it.role == ChatRole.USER }?.content }
            reduce(ChatThreadEvent.ThreadChanged(thread?.let { it.copy(title = ChatTitles.forDisplay(it.title, firstQuestion)) }))
            reduce(
                ChatThreadEvent.MessagesChanged(
                    stored.filterNot { it.role == ChatRole.ASSISTANT && it.content.startsWith(DAILY_REVIEW_DEBUG_PREFIX) },
                ),
            )
        }
    }

    private fun refreshQueueStatus() {
        val review = review
        val date = reviewDate?.trim().orEmpty()
        if (!isReview || review == null || date.isBlank()) {
            dailyReviewQueueStatus = null
            return
        }
        val expectedChatId = chatId
        viewModelScope.launch {
            val text = review.queueStatus(date)
            if (isReview && expectedChatId == chatId && date == reviewDate?.trim()) dailyReviewQueueStatus = text
        }
    }

    private fun showRelayHint(text: String?) {
        backend.relayUnavailableHint(text.orEmpty())?.let { notify(it, long = true) }
    }

    private fun reduce(event: ChatThreadEvent) {
        state = ChatThreadStateReducer.reduce(state, event)
    }

    private fun notify(text: String, long: Boolean = false) {
        effectChannel.trySend(ChatThreadEffect.Message(UiMessage(text, long)))
    }

    override fun onCleared() {
        recordingTimeout?.cancel()
        if (isRecording) recorder.release()
    }

    companion object {
        private const val TAG = "ChatThreadActivity"
        private const val MAX_VOICE_NOTE_MILLIS = 30_000L

        /** Prefix of the hidden protocol messages a daily review stores for debugging. */
        const val DAILY_REVIEW_DEBUG_PREFIX = "[DEBUG_DAILY_REVIEW]"

        private fun titlePrompt(firstUserPrompt: String) = buildString {
            appendLine("Generate a concise chat title from the user request.")
            appendLine("Rules:")
            appendLine("- Return only the title text")
            appendLine("- 2 to 6 words")
            appendLine("- No quotation marks")
            appendLine("- No punctuation at the end")
            appendLine()
            appendLine("User request:")
            appendLine(firstUserPrompt.trim())
        }

        /**
         * First line of the cloud's suggestion, cleaned to at most six words; [fallbackPrompt] cropped
         * ([ChatTitles.fromQuestion]) when the suggestion is blank, a demo reply or an error text.
         */
        fun sanitizeThreadTitle(candidate: String?, fallbackPrompt: String): String {
            val raw = candidate
                ?.lineSequence()
                ?.map { it.trim() }
                ?.firstOrNull { it.isNotBlank() }
                .orEmpty()
                .removePrefix("\"")
                .removeSuffix("\"")
                .removePrefix("'")
                .removeSuffix("'")
                .removePrefix("Title:")
                .removePrefix("title:")
                .trim()
            val normalized = raw.replace(Regex("\\s+"), " ").replace(Regex("[\\r\\n\\t]"), " ").trim()
            val looksLikeDemo = normalized.startsWith("Demo mode reply:", ignoreCase = true)
            if (normalized.isBlank() || looksLikeDemo || ChatTitles.looksLikeError(normalized)) {
                return ChatTitles.fromQuestion(fallbackPrompt)
            }
            val words = normalized.trimEnd('.', '!', '?', ':', ';', ',')
                .split(Regex("\\s+"))
                .filter { it.isNotBlank() }
                .take(6)
            return words.joinToString(" ").trim().take(ChatTitles.MAX_LENGTH).ifBlank { ChatTitles.fromQuestion(fallbackPrompt) }
        }
    }
}
