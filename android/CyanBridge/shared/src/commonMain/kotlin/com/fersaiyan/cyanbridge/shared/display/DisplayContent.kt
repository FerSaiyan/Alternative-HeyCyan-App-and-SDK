package com.fersaiyan.cyanbridge.shared.display

/**
 * What a feature wants to say on the glasses, by meaning rather than by layout: the renderer of the connected glasses
 * shows it on their own screen for it when they have one (a native notification, a translation screen), and as text
 * pages ([DisplayScreens]) when they do not.
 */
sealed interface DisplayContent {
    /** An assistant answer; [question] is what it answers, for glasses that show both. */
    data class Answer(val text: String, val question: String? = null) : DisplayContent

    /**
     * Running captions: [current] is the sentence being heard, which still changes while [final] is false, and
     * [earlier] the sentences before it, oldest first. [sentence] counts the sentences of the session.
     */
    data class Caption(
        val current: String,
        val final: Boolean = true,
        val earlier: List<String> = emptyList(),
        val sentence: Int = 0,
    ) : DisplayContent

    /** As [Caption], translated: [source] is the sentence in its own language, blank when not known. */
    data class Translation(
        val current: String,
        val source: String = "",
        val final: Boolean = true,
        val earlier: List<String> = emptyList(),
        val sentence: Int = 0,
        val sourceLanguage: String = "",
        val targetLanguage: String = "",
    ) : DisplayContent

    /** A phone notification. */
    data class Notification(
        val appName: String,
        val title: String,
        val body: String,
        val packageName: String = "",
    ) : DisplayContent

    /** A short note with a title: a reminder, saved meeting notes. */
    data class Card(val title: String, val body: String) : DisplayContent

    /** A few words that tell what is going on. */
    data class Status(val text: String) : DisplayContent

    /** Text its author laid out line by line (a miniapp's screen); it is shown as it is. */
    data class Layout(val text: String) : DisplayContent

    /** Where to go next. [distance] and [remaining] are written out for the wearer ("120 m"); the numbers are for glasses that draw their own. */
    data class Navigation(
        val turn: Turn,
        val instruction: String,
        val distance: String = "",
        val remaining: String = "",
        val distanceMeters: Int = 0,
        val remainingMeters: Int = 0,
        val remainingSeconds: Int = 0,
        val progressPercent: Int = 0,
    ) : DisplayContent {
        enum class Turn(val arrow: String) {
            STRAIGHT("↑"), LEFT("←"), RIGHT("→"), SLIGHT_LEFT("↖"), SLIGHT_RIGHT("↗"), U_TURN("↓"), ARRIVED("•"),
        }
    }

    /** A question with answers to pick on the glasses; [DisplayInput.Choose] says which one. */
    data class Choice(val prompt: String, val options: List<Option>) : DisplayContent {
        data class Option(val id: String, val label: String)
    }

    /**
     * A long text the wearer reads aloud, from [offset] (characters into [text]) on. It never turns its own pages: whoever
     * shows it moves [offset], by hand or by following the reader's voice.
     */
    data class Script(val title: String, val text: String, val offset: Int = 0) : DisplayContent
}

/** What the wearer did, whichever button, swipe or wristband press the glasses have for it. */
sealed interface DisplayInput {
    data object Next : DisplayInput
    data object Back : DisplayInput
    data object Select : DisplayInput
    data object Dismiss : DisplayInput

    /** Ask the assistant. */
    data object Ask : DisplayInput

    /** The option of a [DisplayContent.Choice] with this id. */
    data class Choose(val id: String) : DisplayInput
}

/** Which content is on the glasses when several features want them: the highest, and of the same the newest. */
enum class DisplayPriority {
    /** Shown while nothing else is. */
    BACKGROUND,

    /** What the wearer turned on and keeps looking at: captions, a miniapp, directions. */
    ACTIVITY,

    /** What the wearer just asked for: an answer. */
    ANSWER,

    /** Short and now: a notification, a reminder. */
    ALERT,
}
