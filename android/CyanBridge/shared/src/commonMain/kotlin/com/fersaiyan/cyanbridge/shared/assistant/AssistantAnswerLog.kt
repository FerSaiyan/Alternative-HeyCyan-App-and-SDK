package com.fersaiyan.cyanbridge.shared.assistant

import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** One AI answer the glasses spoke; [question] is null when the platform did not keep it. */
@Serializable
data class AssistantAnswer(
    val answer: String,
    val question: String? = null,
    val aboutPhoto: Boolean = false,
    val timestamp: Long,
)

/**
 * The latest AI answers, newest first, for accessible mode's "Last answer" and "All answers".
 * Android records them where an answer is spoken (AssistantSpeaker), iOS where it saves the
 * "Glasses" chat. Stored on the device only ([AppPrefs.AnswerHistory]).
 */
object AssistantAnswerLog {
    const val MAX_ANSWERS = 30

    /** The same answer recorded again this soon (shown, then spoken) is one answer. */
    const val DUPLICATE_WINDOW_MS = 60_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val store: PlatformPreferences by lazy { AppPrefs.AnswerHistory.store() }
    private val state by lazy { MutableStateFlow(decode(store[AppPrefs.AnswerHistory.answersJson])) }

    val answers: StateFlow<List<AssistantAnswer>> get() = state.asStateFlow()

    fun record(answer: String, question: String? = null, aboutPhoto: Boolean = false) {
        val entry = AssistantAnswer(
            answer = answer.trim(),
            question = question?.trim()?.takeIf { it.isNotEmpty() },
            aboutPhoto = aboutPhoto,
            timestamp = platformCurrentTimeMillis(),
        )
        if (entry.answer.isEmpty()) return
        state.update { current -> withAnswer(current, entry) }
        store[AppPrefs.AnswerHistory.answersJson] = encode(state.value)
    }

    fun clear() {
        state.value = emptyList()
        store[AppPrefs.AnswerHistory.answersJson] = "[]"
    }

    /** [entry] first; a repeat of the newest answer within [DUPLICATE_WINDOW_MS] only fills in what it lacked. */
    fun withAnswer(current: List<AssistantAnswer>, entry: AssistantAnswer, max: Int = MAX_ANSWERS): List<AssistantAnswer> {
        val newest = current.firstOrNull()
        if (newest != null && newest.answer == entry.answer && entry.timestamp - newest.timestamp in 0..DUPLICATE_WINDOW_MS) {
            val merged = newest.copy(
                question = newest.question ?: entry.question,
                aboutPhoto = newest.aboutPhoto || entry.aboutPhoto,
            )
            return listOf(merged) + current.drop(1)
        }
        return (listOf(entry) + current).take(max)
    }

    fun encode(answers: List<AssistantAnswer>): String = json.encodeToString(answers)

    fun decode(raw: String?): List<AssistantAnswer> =
        raw?.let { runCatching { json.decodeFromString<List<AssistantAnswer>>(it) }.getOrNull() }.orEmpty()
}

private val MARKDOWN_MARKS = Regex("[*_`#]+")

/** Drops Markdown marks that a screen reader would read out ("star star"). */
fun spokenText(text: String): String = text.replace(MARKDOWN_MARKS, "").trim()
