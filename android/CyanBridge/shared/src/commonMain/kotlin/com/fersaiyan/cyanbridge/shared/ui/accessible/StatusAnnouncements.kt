package com.fersaiyan.cyanbridge.shared.ui.accessible

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Makes the screen reader say [text] whenever it changes (connecting, connected, search finished),
 * without moving the focus. Android marks the element as a polite live region, which TalkBack reads
 * on change (announceForAccessibility is deprecated); iOS posts a queued VoiceOver announcement.
 * Only for short status lines: never for a spoken AI answer, so two voices never talk at once.
 */
@Composable
expect fun Modifier.announceChanges(text: String): Modifier
