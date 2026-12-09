package com.fersaiyan.cyanbridge.shared.uitest.dialogs

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.platform.IosDialogs
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The iOS popups are the shared Material 3 dialogs (no UIKit alerts); one at a time, answers returned in order. */
@OptIn(ExperimentalTestApi::class)
class IosDialogsUiTest {
    @Test
    fun confirmReturnsTheChosenButtonAndQueuedDialogsFollow() = runComposeUiTest {
        val first = CompletableDeferred<Boolean>()
        val second = CompletableDeferred<Int?>()
        setContent { IosUiTestTheme { IosDialogs.Host() } }
        // Unconfined: the answer arrives inside the click, without waiting for the main queue.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        scope.launch { first.complete(IosDialogs.confirm("Delete model?", "It can be downloaded again.", "Delete", "Cancel")) }
        scope.launch { second.complete(IosDialogs.list("Language", listOf("English", "Deutsch"), "Cancel")) }

        try {
            onNodeWithText("Delete model?").assertExists()
            // The list waits for the first dialog.
            onAllNodesWithText("Deutsch").assertCountEquals(0)
            onNodeWithText("Delete").performClick()
            waitForIdle()
            runOnIdle { assertTrue(first.isCompleted && first.getCompleted()) }

            onNodeWithText("Deutsch").performClick()
            waitForIdle()
            runOnIdle {
                assertEquals(1, second.getCompleted())
                assertFalse(IosDialogs.isShowing)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelAnswersFalse() = runComposeUiTest {
        val answer = CompletableDeferred<Boolean>()
        setContent { IosUiTestTheme { IosDialogs.Host() } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        scope.launch { answer.complete(IosDialogs.confirm("Unsaved changes", "Leave without saving?", "Discard", "Keep editing")) }
        try {
            onNodeWithText("Keep editing").performClick()
            waitForIdle()
            runOnIdle { assertFalse(answer.getCompleted()) }
        } finally {
            scope.cancel()
        }
    }

    /** The vault passphrase prompt (was a UIKit alert with a text field). */
    @Test
    fun textInputReturnsTheTrimmedText() = runComposeUiTest {
        val answer = CompletableDeferred<String?>()
        setContent { IosUiTestTheme { IosDialogs.Host() } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        scope.launch { answer.complete(IosDialogs.textInput("Unlock vault", null, "Passphrase", secure = true, confirmTitle = "OK", cancelTitle = "Cancel")) }
        try {
            onNode(hasSetTextAction()).performTextInput("  secret ")
            onNodeWithText("OK").performClick()
            waitForIdle()
            runOnIdle { assertEquals("secret", answer.getCompleted()) }
        } finally {
            scope.cancel()
        }
    }
}
