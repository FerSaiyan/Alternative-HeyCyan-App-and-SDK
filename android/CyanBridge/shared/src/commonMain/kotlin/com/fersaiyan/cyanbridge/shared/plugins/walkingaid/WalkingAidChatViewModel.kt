package com.fersaiyan.cyanbridge.shared.plugins.walkingaid

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs.WalkingAid
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.speech.StreamingSpeechChunker
import kotlinx.coroutines.launch

/** Answers questions about the latest Walking Aid photo and reads answers aloud. */
interface WalkingAidChatPlatform {
    /** The answer; an on-device model also streams it to [onToken] while it writes. */
    suspend fun answer(question: String, imagePath: String?, onToken: (String) -> Unit = {}): String
    fun speak(text: String)
    /** Speaks [text] after what is already being spoken (the next phrase of a streamed answer). */
    fun speakNext(text: String) = speak(text)
    fun close()
}

/** The "Ask about surroundings" screen: one question at a time about the newest photo. */
class WalkingAidChatViewModel(
    private val store: PlatformPreferences,
    private val platform: WalkingAidChatPlatform,
) : ViewModel() {
    var question by mutableStateOf("")
        private set
    var response by mutableStateOf("")
        private set
    var isLoading by mutableStateOf(false)
        private set

    fun onQuestionChange(text: String) {
        question = text
    }

    fun ask(latestImagePath: String?) {
        if (question.isBlank() || isLoading) return
        isLoading = true
        val userQuestion = question.trim()
        question = ""
        viewModelScope.launch {
            val speakAloud = store[WalkingAid.ttsEnabled]
            // A streamed (on-device) answer is spoken phrase by phrase while it is written, like glasses answers.
            val chunker = StreamingSpeechChunker { phrase ->
                if (speakAloud) platform.speakNext(phrase)
            }
            var first = true
            val reply = platform.answer(userQuestion, latestImagePath) { delta ->
                if (delta.isEmpty()) return@answer
                if (first) { first = false; chunker.reset() }
                chunker.append(delta)
            }
            response = reply.trim()
            if (speakAloud && reply.isNotBlank()) {
                if (first) platform.speak(reply) else chunker.finish() // not streamed (relay): all at once
            }
            isLoading = false
        }
    }

    override fun onCleared() = platform.close()
}
