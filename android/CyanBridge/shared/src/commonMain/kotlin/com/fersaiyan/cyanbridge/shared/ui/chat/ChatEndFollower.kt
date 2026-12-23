package com.fersaiyan.cyanbridge.shared.ui.chat

/** Where the conversation list stands: its first visible item and how far that one is scrolled. */
internal data class ChatListPosition(val item: Int, val offset: Int)

/** What the conversation shows: [atEnd] when nothing is below the visible part, [viewport] the list's height. */
internal data class ChatListView(val position: ChatListPosition, val atEnd: Boolean, val viewport: Int)

/**
 * Keeps an open conversation at its end while its content grows: a photo is loaded after the first layout and would
 * push the answer below it out of sight. A list the person scrolled (by hand or with a screen reader) is left alone.
 */
internal class ChatEndFollower {
    private var followedAt: ChatListPosition? = null
    private var viewport = 0

    /** True when content grew below a list that stood at its end: scroll there again, then call [scrolledTo]. */
    fun shouldScroll(view: ChatListView): Boolean {
        // The keyboard opened or closed: nothing grew.
        val resized = view.viewport != viewport
        viewport = view.viewport
        val grew = !view.atEnd && !resized && view.position == followedAt
        if (!grew) followedAt = view.position.takeIf { view.atEnd }
        return grew
    }

    fun scrolledTo(position: ChatListPosition) {
        followedAt = position
    }
}
