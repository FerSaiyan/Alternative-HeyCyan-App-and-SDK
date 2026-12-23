package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.accessibility.AccessibleMode
import com.fersaiyan.cyanbridge.shared.glasses.DashboardNoticeFilter
import com.fersaiyan.cyanbridge.shared.glasses.dashboardNoticeText
import com.fersaiyan.cyanbridge.shared.ui.accessible.announceNow
import com.fersaiyan.cyanbridge.shared.ui.accessible.assistantNotice
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString

/**
 * Shows what the glasses code reports in the dashboard's status line (`agentLastError`), which the dashboard itself
 * does not draw: a short notice (Android: a toast), or in accessible mode a card on its home, announced by VoiceOver.
 */
internal class IosDashboardNotices(
    private val scope: CoroutineScope,
    /** The notice for accessible mode's home; null clears it. */
    private val showCard: (String?) -> Unit,
) {
    private val filter = DashboardNoticeFilter()

    /** Above zero while the app acts on its own (a reconnect nobody asked for): its failures stay in the log. */
    private var quiet = 0

    /** The assistant's running commentary goes to the same line; only its failures are notices. */
    private var fromAssistant = false

    fun onUserAction() {
        filter.onUserAction()
        showCard(null)
    }

    suspend fun <T> quietly(block: suspend () -> T): T {
        quiet++
        try {
            return block()
        } finally {
            quiet--
        }
    }

    fun asAssistant(write: () -> Unit) {
        fromAssistant = true
        try {
            write()
        } finally {
            fromAssistant = false
        }
    }

    /** The status line became [line]. Main thread. */
    fun onStatusLine(line: String) {
        val assistantFailure = if (fromAssistant) assistantNotice(line)?.message ?: return else null
        if (!filter.shouldShow(line)) return
        val text = assistantFailure ?: dashboardNoticeText(line)
        if (quiet > 0 || IosBackgroundExecution.isInBackground) {
            PlatformLogger.i(TAG, "Not shown: ${if (fromAssistant) text?.key else line}")
            return
        }
        val accessible = AccessibleMode.isOn
        // Accessible mode shows and says the assistant's failures itself (AccessibleHome, IosAppController.speakNotice).
        if (accessible && assistantFailure != null) return
        scope.launch {
            val shown = text?.let { getString(it) } ?: line.trim()
            if (accessible) {
                showCard(shown)
                announceNow(shown)
            } else {
                // VoiceOver reads the notice by itself (it is a live region).
                AppDialogs.toast(shown, long = shown.length > 60)
            }
        }
    }

    private companion object {
        const val TAG = "IosDashboardNotices"
    }
}
