package com.fersaiyan.cyanbridge.shared.ui.accessible

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import kotlinx.cinterop.BetaInteropApi
import platform.Foundation.NSAttributedString
import platform.Foundation.create
import platform.UIKit.UIAccessibilityAnnouncementNotification
import platform.UIKit.UIAccessibilityIsVoiceOverRunning
import platform.UIKit.UIAccessibilityPostNotification
import platform.UIKit.UIAccessibilitySpeechAttributeQueueAnnouncement

/** The first value is read with the screen; only later changes are announced. */
@OptIn(BetaInteropApi::class)
@Composable
actual fun Modifier.announceChanges(text: String): Modifier {
    val first = remember { arrayOf<String?>(null) }
    LaunchedEffect(text) {
        val previous = first[0]
        first[0] = text
        if (previous == null || previous == text || !UIAccessibilityIsVoiceOverRunning()) return@LaunchedEffect
        // Queued, so it waits for VoiceOver to finish the current element instead of cutting it off.
        UIAccessibilityPostNotification(
            UIAccessibilityAnnouncementNotification,
            NSAttributedString.create(string = text, attributes = mapOf<Any?, Any?>(UIAccessibilitySpeechAttributeQueueAnnouncement to true)),
        )
    }
    return this
}
