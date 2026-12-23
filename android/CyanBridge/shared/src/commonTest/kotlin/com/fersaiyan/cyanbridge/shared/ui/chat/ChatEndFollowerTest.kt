package com.fersaiyan.cyanbridge.shared.ui.chat

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChatEndFollowerTest {
    private fun view(item: Int, offset: Int, atEnd: Boolean, viewport: Int = 600) = ChatListView(ChatListPosition(item, offset), atEnd, viewport)

    @Test
    fun aPhotoThatLoadsLaterDoesNotHideTheAnswer() {
        val follower = ChatEndFollower()
        assertFalse(follower.shouldScroll(view(0, 0, atEnd = true)), "photo not loaded yet: everything fits")
        assertTrue(follower.shouldScroll(view(0, 0, atEnd = false)))
        follower.scrolledTo(ChatListPosition(0, 120))
        // The bubble grows over several frames.
        assertTrue(follower.shouldScroll(view(0, 120, atEnd = false)))
        follower.scrolledTo(ChatListPosition(0, 300))
        assertFalse(follower.shouldScroll(view(0, 300, atEnd = true)))
    }

    @Test
    fun aScrolledListIsLeftAlone() {
        val follower = ChatEndFollower()
        follower.shouldScroll(view(3, 40, atEnd = true))
        assertFalse(follower.shouldScroll(view(1, 0, atEnd = false)), "the person scrolled up")
        assertFalse(follower.shouldScroll(view(1, 0, atEnd = false)))
        // Back at the end by hand: followed again.
        assertFalse(follower.shouldScroll(view(3, 40, atEnd = true)))
        assertTrue(follower.shouldScroll(view(3, 40, atEnd = false)))
    }

    @Test
    fun theKeyboardIsNotNewContent() {
        val follower = ChatEndFollower()
        follower.shouldScroll(view(2, 0, atEnd = true))
        assertFalse(follower.shouldScroll(view(2, 0, atEnd = false, viewport = 300)))
    }
}
