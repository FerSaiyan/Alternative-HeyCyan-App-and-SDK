package com.fersaiyan.cyanbridge.shared.uitest.accessible

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.assistant.InMemoryVoiceShortcutStorage
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutBook
import com.fersaiyan.cyanbridge.shared.ui.accessible.AccessibleVoiceCommandsScreen
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Accessible mode ▸ Voice commands: see the commands, switch a command's photo, delete with a confirmation, add one. */
@OptIn(ExperimentalTestApi::class)
class AccessibleVoiceCommandsUiTest {
    private fun book() = VoiceShortcutBook(InMemoryVoiceShortcutStorage(), languageTag = { "pt-BR" })

    @Test
    fun listsCommandsAndSwitchesTheirPhoto() = runComposeUiTest {
        val book = book().apply { addCommand("texto", "Transcreva o texto na foto", photo = false) }
        setContent { IosUiTestTheme { AccessibleVoiceCommandsScreen(book, onBack = {}, onHelp = {}) } }

        onNodeWithTag("a11y_command_texto").assertExists()
        onNodeWithTag("a11y_command_photo_texto").assertIsOff().performClick()
        waitForIdle()
        assertEquals(true, book.commands().single().photo)
        onNodeWithTag("a11y_command_photo_texto").assertIsOn()
    }

    @Test
    fun deleteAsksOnceMore() = runComposeUiTest {
        val book = book().apply { addCommand("leitura", "ler texto", photo = true) }
        setContent { IosUiTestTheme { AccessibleVoiceCommandsScreen(book, onBack = {}, onHelp = {}) } }

        onNodeWithTag("a11y_delete_leitura").performScrollTo().performClick()
        assertEquals(1, book.commands().size, "one tap only asks")
        onNodeWithTag("a11y_delete_cancel").performScrollTo().performClick()
        onNodeWithTag("a11y_delete_leitura").performScrollTo().performClick()
        onNodeWithTag("a11y_delete_confirm_leitura").performScrollTo().performClick()
        waitForIdle()
        assertTrue(book.commands().isEmpty())
        onNodeWithTag("a11y_commands_notice").assertExists()
        onNodeWithTag("a11y_commands_none").assertExists()
    }

    @Test
    fun newCommandGuessesThePhotoAndChecksTheWord() = runComposeUiTest {
        val book = book()
        setContent { IosUiTestTheme { AccessibleVoiceCommandsScreen(book, onBack = {}, onHelp = {}) } }

        onNodeWithTag("a11y_commands_new").performScrollTo().performClick()
        // A word that starts like a question is refused, in the words the voice setup uses.
        onNodeWithTag("a11y_command_word").performTextInput("qual cor")
        onNodeWithTag("a11y_command_prompt").performTextInput("Leia o texto da foto")
        onNodeWithTag("a11y_command_photo").assertIsOn()
        onNodeWithTag("a11y_command_save").performScrollTo().performClick()
        onNodeWithTag("a11y_command_problem").assertExists()
        assertTrue(book.commands().isEmpty())
    }

    @Test
    fun newCommandIsSaved() = runComposeUiTest {
        val book = book()
        setContent { IosUiTestTheme { AccessibleVoiceCommandsScreen(book, onBack = {}, onHelp = {}) } }

        onNodeWithTag("a11y_commands_new").performScrollTo().performClick()
        onNodeWithTag("a11y_command_word").performTextInput("piada")
        onNodeWithTag("a11y_command_prompt").performTextInput("Conte uma piada curta")
        onNodeWithTag("a11y_command_photo").assertIsOff()
        onNodeWithTag("a11y_command_save").performScrollTo().performClick()
        waitForIdle()
        val saved = book.commands().single()
        assertEquals("piada" to false, saved.trigger to saved.photo)
        onNodeWithTag("a11y_command_piada").assertExists()
        onNodeWithTag("a11y_commands_notice").assertExists()
    }
}
