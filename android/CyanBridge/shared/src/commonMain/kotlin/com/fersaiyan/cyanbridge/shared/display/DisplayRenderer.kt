package com.fersaiyan.cyanbridge.shared.display

/** One screen for the glasses: [text] is page [page] of [pageCount] of [content]. */
data class DisplayScreen(
    val content: DisplayContent,
    val text: String,
    val page: Int = 0,
    val pageCount: Int = 1,
    /** [DisplayContent.Choice]: the option under the cursor. */
    val selected: Int = 0,
) {
    val hasNext: Boolean get() = page + 1 < pageCount
}

/** How the glasses show a content. */
enum class DisplayHandling {
    /** As text pages that [GlassesDisplay] lays out for their [DisplayProfile]. */
    PAGES,

    /** On their own screen for it, all of it at once. */
    NATIVE,

    /** On their own screen over whatever is shown, which they bring back and close themselves. */
    OVERLAY,
}

/** The display of one family of glasses. Its functions throw when the glasses do not take a screen. */
interface DisplayRenderer {
    /** Null while glasses without a display are selected. */
    val profile: DisplayProfile?

    fun handling(content: DisplayContent): DisplayHandling = DisplayHandling.PAGES

    suspend fun show(screen: DisplayScreen)

    suspend fun clear()
}
