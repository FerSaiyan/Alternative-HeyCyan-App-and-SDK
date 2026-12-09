package com.fersaiyan.cyanbridge.shared.uitest.dialogs

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogHost
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The iOS popups (pairing warnings, local models, low battery, the guide's offer) are the shared Material 3 dialogs of
 * [AppDialogs], drawn by the one [AppDialogHost] (no UIKit alerts). A later dialog opens over an earlier one.
 */
@OptIn(ExperimentalTestApi::class)
class AppDialogsUiTest {
    @BeforeTest
    fun clean() = AppDialogs.reset()

    @AfterTest
    fun cleanUp() = AppDialogs.reset()

    @Test
    fun confirmReturnsTheChosenButtonAndALaterDialogOpensOverIt() = runComposeUiTest {
        val first = CompletableDeferred<Boolean>()
        val second = CompletableDeferred<Int?>()
        setContent { IosUiTestTheme { AppDialogHost() } }
        // Unconfined: the answer arrives inside the click, without waiting for the main queue.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        scope.launch { first.complete(AppDialogs.confirm("Delete model?", "It can be downloaded again.", "Delete", "Cancel")) }
        scope.launch { second.complete(AppDialogs.list("Language", listOf("English", "Deutsch"), "Cancel")) }

        try {
            onNodeWithText("Deutsch").performClick()
            waitForIdle()
            runOnIdle { assertEquals(1, second.getCompleted()) }

            onNodeWithText("Delete model?").assertExists()
            onNodeWithText("Delete").performClick()
            waitForIdle()
            runOnIdle {
                assertTrue(first.getCompleted())
                assertFalse(AppDialogs.isShowing)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelAnswersFalse() = runComposeUiTest {
        val answer = CompletableDeferred<Boolean>()
        setContent { IosUiTestTheme { AppDialogHost() } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        scope.launch { answer.complete(AppDialogs.confirm("Unsaved changes", "Leave without saving?", "Discard", "Keep editing")) }
        try {
            onNodeWithText("Keep editing").performClick()
            waitForIdle()
            runOnIdle { assertFalse(answer.getCompleted()) }
        } finally {
            scope.cancel()
        }
    }

    /** The pairing warnings: connect as the detected family, keep the chosen one, or cancel. */
    @Test
    fun choose3AnswersEachButton() = runComposeUiTest {
        setContent { IosUiTestTheme { AppDialogHost() } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            listOf("Connect as EyeVue" to 0, "Keep HeyCyan" to 1, "Cancel" to null).forEach { (button, expected) ->
                val answer = CompletableDeferred<Int?>()
                scope.launch {
                    answer.complete(
                        AppDialogs.choose3("These glasses use the EyeVue protocol", null, "Connect as EyeVue", "Keep HeyCyan", "Cancel"),
                    )
                }
                onNodeWithText(button).performClick()
                waitForIdle()
                runOnIdle {
                    if (expected == null) assertNull(answer.getCompleted()) else assertEquals(expected, answer.getCompleted())
                    assertFalse(AppDialogs.isShowing)
                }
            }
        } finally {
            scope.cancel()
        }
    }

    /** The vault passphrase prompt (was a UIKit alert with a text field). */
    @Test
    fun textInputReturnsTheTypedText() = runComposeUiTest {
        val answer = CompletableDeferred<String?>()
        setContent { IosUiTestTheme { AppDialogHost() } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        scope.launch { answer.complete(AppDialogs.textInput("Unlock vault", "Passphrase", "OK", "Cancel", secure = true)) }
        try {
            onNode(hasSetTextAction()).performTextInput("secret")
            onNodeWithText("OK").performClick()
            waitForIdle()
            runOnIdle { assertEquals("secret", answer.getCompleted()) }
        } finally {
            scope.cancel()
        }
    }
}
