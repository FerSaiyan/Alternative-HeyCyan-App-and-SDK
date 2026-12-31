package com.fersaiyan.cyanbridge.shared.display

import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** What the wearer wants to see on display glasses. */
val DisplaySettings = AppPrefs.GlassesDisplay

/** A captions or translator plugin on the glasses, from [open] to [close]. Any thread. */
class GlassesCaptions(private val name: String, private val display: GlassesDisplay) {
    private val lock = SynchronizedObject()
    private var session: DisplaySession? = null
    private var text = LiveText()

    fun open() = synchronized(lock) {
        if (session != null) return@synchronized
        text = LiveText()
        session = display.open(name)
    }

    /** What is heard so far of the current sentence. */
    fun partial(heard: String) = synchronized(lock) {
        if (heard.isNotBlank()) session?.update(text.partial(heard))
    }

    /** A finished sentence: [shown] is its translation when [targetLanguage] is set, otherwise what was heard. */
    fun final(shown: String, heard: String = shown, sourceLanguage: String = "", targetLanguage: String? = null) = synchronized(lock) {
        val open = session ?: return@synchronized
        if (shown.isBlank()) return@synchronized
        val caption = text.final(shown)
        open.update(if (targetLanguage == null) caption else caption.translated(heard.takeIf { it != shown }.orEmpty(), sourceLanguage, targetLanguage))
    }

    fun close() = synchronized(lock) {
        session?.close()
        session = null
    }
}

/** Subtitles of a Gemini Live conversation: what the wearer said, and Gemini's reply below it as it is spoken. Any thread. */
class LiveSubtitles(private val display: GlassesDisplay, private val enabled: () -> Boolean = { DisplaySettings.showLiveSubtitles.get() }) {
    private val lock = SynchronizedObject()
    private var session: DisplaySession? = null
    private var user = ""
    private var model = ""
    private var modelSpoke = false

    /** The next words of the transcript of the wearer ([input]) or of Gemini. */
    fun onText(input: Boolean, text: String) = synchronized(lock) {
        if (text.isEmpty()) return@synchronized
        if (input) {
            // The wearer speaks again: a new turn.
            if (modelSpoke) user = ""
            if (modelSpoke) model = ""
            modelSpoke = false
            user = (user + text).takeLast(KEEP_CHARS)
        } else {
            modelSpoke = true
            model = (model + text).takeLast(KEEP_CHARS)
        }
        if (!enabled()) return@synchronized
        val open = session ?: display.open("gemini_live").also { session = it }
        val question = user.trim().takeIf { it.isNotEmpty() }?.let { "› $it" }
        val content = if (modelSpoke) DisplayContent.Caption(model.trim(), final = false, earlier = listOfNotNull(question))
        else DisplayContent.Caption(question.orEmpty(), final = false)
        open.update(content, stayMs = QUIET_MS)
    }

    fun close() = synchronized(lock) {
        session?.close()
        session = null
        user = ""
        model = ""
        modelSpoke = false
    }

    private companion object {
        const val KEEP_CHARS = 600

        /** Subtitles go away this long after the last word. */
        const val QUIET_MS = 15_000L
    }
}
