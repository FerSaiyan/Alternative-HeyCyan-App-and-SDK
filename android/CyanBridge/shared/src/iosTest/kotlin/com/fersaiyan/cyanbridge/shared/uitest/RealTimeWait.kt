package com.fersaiyan.cyanbridge.shared.uitest

import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.printToString
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import platform.Foundation.timeIntervalSince1970

/**
 * Waits up to [timeoutMs] of wall-clock time for [condition], letting the main run loop work between checks.
 * Shared dialogs load their texts from Compose resources (real file reads) before they appear, which the test
 * clock's waitUntil does not wait for.
 */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.waitUntilReal(description: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
    val deadline = NSDate().timeIntervalSince1970 + timeoutMs / 1000.0
    while (true) {
        waitForIdle()
        if (condition()) return
        if (NSDate().timeIntervalSince1970 > deadline) {
            val tree = runCatching { onAllNodes(isRoot()).printToString() }.getOrDefault("")
            throw ComposeTimeoutException("Timed out waiting for $description\n$tree")
        }
        NSRunLoop.currentRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.05))
        mainClock.advanceTimeBy(50)
    }
}
