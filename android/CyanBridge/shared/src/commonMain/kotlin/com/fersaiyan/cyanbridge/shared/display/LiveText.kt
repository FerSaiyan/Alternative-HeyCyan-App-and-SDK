package com.fersaiyan.cyanbridge.shared.display

/** Collects sentences as they are heard into running [DisplayContent.Caption]s. Used from one thread at a time. */
class LiveText(private val keep: Int = 6) {
    private val finished = ArrayDeque<String>()
    private var sentence = 0

    /** The sentence being heard, as far as it is known. */
    fun partial(text: String) = DisplayContent.Caption(text.trim(), final = false, earlier = finished.toList(), sentence = sentence)

    /** The sentence is over; the next one starts below it. */
    fun final(text: String): DisplayContent.Caption {
        val caption = DisplayContent.Caption(text.trim(), final = true, earlier = finished.toList(), sentence = sentence)
        finished.addLast(caption.current)
        while (finished.size > keep) finished.removeFirst()
        sentence++
        return caption
    }
}

fun DisplayContent.Caption.translated(source: String, sourceLanguage: String, targetLanguage: String) =
    DisplayContent.Translation(current, source, final, earlier, sentence, sourceLanguage, targetLanguage)
