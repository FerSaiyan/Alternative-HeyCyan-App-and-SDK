package com.fersaiyan.cyanbridge.shared.display

/** [DisplayContent] as text screens, for glasses without a screen of their own for it. */
object DisplayScreens {
    fun text(content: DisplayContent, selected: Int = 0): String = when (content) {
        is DisplayContent.Answer -> content.text
        is DisplayContent.Caption -> (content.earlier + content.current).joined()
        is DisplayContent.Translation -> (content.earlier + content.current).joined()
        is DisplayContent.Notification ->
            listOf(listOf(content.appName, content.title).filter { it.isNotBlank() }.joinToString(": "), content.body).joined()
        is DisplayContent.Card -> listOf(content.title, content.body).joined()
        is DisplayContent.Status -> content.text
        is DisplayContent.Layout -> content.text
        is DisplayContent.Navigation ->
            listOf("${content.turn.arrow} ${content.distance}".trim(), content.instruction, content.remaining).joined()
        is DisplayContent.Choice -> (
            listOf(content.prompt) + content.options.mapIndexed { index, option -> (if (index == selected) "> " else "  ") + option.label }
            ).joined()
        is DisplayContent.Script -> content.text.drop(content.offset.coerceAtLeast(0))
    }

    /** The pages of [content]; empty when there is nothing to show. */
    fun pages(content: DisplayContent, profile: DisplayProfile, selected: Int = 0): List<String> {
        val text = text(content, selected)
        if (text.isBlank()) return emptyList()
        return when (content) {
            is DisplayContent.Caption, is DisplayContent.Translation -> listOf(DisplayText.tail(text, profile))
            is DisplayContent.Layout -> listOf(DisplayText.cutToBytes(text, profile.maxBytes))
            is DisplayContent.Choice -> listOf(choice(content, profile, selected))
            is DisplayContent.Script -> DisplayText.pages(text, profile).take(1)
            else -> DisplayText.pages(text, profile)
        }
    }

    /** The prompt and as many options around the cursor as fit under it. */
    private fun choice(content: DisplayContent.Choice, profile: DisplayProfile, selected: Int): String {
        val options = content.options.mapIndexed { index, option ->
            (if (index == selected) "> " else "  ") + DisplayText.wrap(option.label, (profile.columns - 2).coerceAtLeast(1)).firstOrNull().orEmpty()
        }
        val prompt = DisplayText.wrap(content.prompt, profile.columns).take((profile.lines - options.size).coerceAtLeast(1))
        val room = (profile.lines - prompt.size).coerceAtLeast(1)
        val first = (selected - room + 1).coerceAtLeast(0)
        return (prompt + options.drop(first).take(room)).joinToString("\n")
    }

    private fun List<String>.joined() = filter { it.isNotBlank() }.joinToString("\n")
}
