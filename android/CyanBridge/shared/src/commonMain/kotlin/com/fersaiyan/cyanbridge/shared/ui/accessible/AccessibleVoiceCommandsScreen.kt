package com.fersaiyan.cyanbridge.shared.ui.accessible

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcut
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutBook
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutRules
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutTexts
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutType
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.ui.SystemBackHandler
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Voice commands in accessible mode: the user's commands (what each asks, its photo switch, Delete with a
 * confirmation), New command (a form, for people who prefer typing to the voice setup), the photo words, and the
 * phrases that work without setup. How commands work is in Help ([AccessibleHelpScreen]).
 */
@Composable
fun AccessibleVoiceCommandsScreen(book: VoiceShortcutBook, onBack: () -> Unit, onHelp: () -> Unit) {
    var adding by rememberSaveable { mutableStateOf(false) }
    // Shown once at the top after a save or a delete, and announced.
    var notice by remember { mutableStateOf<CommandNotice?>(null) }
    if (adding) {
        SystemBackHandler { adding = false }
        NewVoiceCommandForm(
            book,
            onSaved = { trigger ->
                notice = CommandNotice(trigger, deleted = false)
                adding = false
            },
            onCancel = { adding = false },
        )
        return
    }
    // Commands are also made and deleted by voice while the app runs: read the stored list when the screen opens.
    LaunchedEffect(book) { book.reload() }
    val entries by book.entries.collectAsState()
    var confirmDelete by remember { mutableStateOf<VoiceShortcut?>(null) }
    val delete = { shortcut: VoiceShortcut ->
        book.remove(shortcut)
        notice = CommandNotice(shortcut.trigger, deleted = true)
        confirmDelete = null
    }

    AccessibleScreen(title = stringResource(Res.string.a11y_commands_title), onBack = onBack) {
        notice?.let {
            val text = stringResource(if (it.deleted) Res.string.a11y_commands_deleted else Res.string.a11y_commands_saved, "“${it.trigger}”")
            InfoCard(text, modifier = Modifier.announceChanges(text), testTag = "a11y_commands_notice")
        }
        InfoCard(stringResource(Res.string.a11y_commands_intro))

        SectionHeading(stringResource(Res.string.a11y_commands_yours))
        val commands = entries.filter { it.type == VoiceShortcutType.COMMAND }
        if (commands.isEmpty()) InfoCard(stringResource(Res.string.a11y_commands_none), testTag = "a11y_commands_none")
        commands.forEach { command ->
            val prompt = command.prompt ?: stringResource(Res.string.a11y_commands_describe)
            InfoCard(
                title = "“${command.trigger}”",
                body = stringResource(
                    if (command.photo) Res.string.a11y_commands_with_photo else Res.string.a11y_commands_without_photo,
                    prompt,
                ),
                testTag = "a11y_command_${command.trigger}",
            )
            SwitchCard(
                title = stringResource(Res.string.a11y_commands_photo_switch, command.trigger),
                body = null,
                checked = command.photo,
                onCheckedChange = { book.setPhoto(command, it) },
                testTag = "a11y_command_photo_${command.trigger}",
            )
            DeleteButtons(command, confirming = confirmDelete == command, onAsk = { confirmDelete = command }, onCancel = { confirmDelete = null }) {
                delete(command)
            }
        }
        BigButton(
            stringResource(Res.string.a11y_commands_new),
            onClick = {
                notice = null
                adding = true
            },
            testTag = "a11y_commands_new",
        )

        val keywords = entries.filter { it.type == VoiceShortcutType.PHOTO_KEYWORD }
        if (keywords.isNotEmpty()) {
            SectionHeading(stringResource(Res.string.a11y_commands_photo_words))
            keywords.forEach { keyword ->
                InfoCard("“${keyword.trigger}”", testTag = "a11y_photo_word_${keyword.trigger}")
                DeleteButtons(keyword, confirming = confirmDelete == keyword, onAsk = { confirmDelete = keyword }, onCancel = { confirmDelete = null }) {
                    delete(keyword)
                }
            }
        }

        SectionHeading(stringResource(Res.string.a11y_commands_builtin))
        BUILT_IN.forEach { (phrase, does) ->
            InfoCard(title = stringResource(phrase), body = stringResource(does))
        }

        BigButton(
            stringResource(Res.string.a11y_commands_help),
            onClick = onHelp,
            primary = false,
            testTag = "a11y_commands_help",
        )
    }
}

/** Delete asks once more: a double tap by mistake must not lose a command. */
@Composable
private fun DeleteButtons(shortcut: VoiceShortcut, confirming: Boolean, onAsk: () -> Unit, onCancel: () -> Unit, onDelete: () -> Unit) {
    if (!confirming) {
        BigButton(
            stringResource(Res.string.a11y_commands_delete, shortcut.trigger),
            onClick = onAsk,
            primary = false,
            testTag = "a11y_delete_${shortcut.trigger}",
        )
        return
    }
    BigButton(
        stringResource(Res.string.a11y_commands_delete_confirm, shortcut.trigger),
        onClick = onDelete,
        testTag = "a11y_delete_confirm_${shortcut.trigger}",
    )
    BigButton(stringResource(Res.string.a11y_commands_cancel), onClick = onCancel, primary = false, testTag = "a11y_delete_cancel")
}

/**
 * New command by typing: the word, what it asks, and whether it takes a photo. The photo switch follows the text
 * ([VoiceShortcutRules.needsPhoto], as the voice setup does) until the user changes it. The word is checked like a
 * spoken one; a problem is shown (and announced) in the same words the voice setup says.
 */
@Composable
private fun NewVoiceCommandForm(book: VoiceShortcutBook, onSaved: (trigger: String) -> Unit, onCancel: () -> Unit) {
    var word by rememberSaveable { mutableStateOf("") }
    var prompt by rememberSaveable { mutableStateOf("") }
    var photoChoice by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val photo = photoChoice ?: VoiceShortcutRules.needsPhoto(word, prompt.ifBlank { null }, book.photoKeywords())
    val texts = VoiceShortcutTexts(book.languageTag())
    val promptMissing = stringResource(Res.string.a11y_commands_prompt_missing)

    AccessibleScreen(title = stringResource(Res.string.a11y_commands_new), onBack = onCancel) {
        problem?.let { InfoCard(it, modifier = Modifier.announceChanges(it), testTag = "a11y_command_problem") }
        FormField(word, { word = it; problem = null }, Res.string.a11y_commands_word, "a11y_command_word", ImeAction.Next)
        FormField(prompt, { prompt = it; problem = null }, Res.string.a11y_commands_prompt, "a11y_command_prompt", ImeAction.Done)
        SwitchCard(
            title = stringResource(Res.string.a11y_commands_photo),
            body = null,
            checked = photo,
            onCheckedChange = { photoChoice = it },
            testTag = "a11y_command_photo",
        )
        BigButton(
            stringResource(Res.string.a11y_commands_save),
            onClick = {
                val check = VoiceShortcutRules.check(word)
                val question = prompt.trim().take(VoiceShortcutRules.MAX_PROMPT_CHARS)
                problem = when {
                    check !is VoiceShortcutRules.Check.Ok -> texts.invalid(check)
                    question.isEmpty() -> promptMissing
                    book.addCommand(check.trigger, question, photo) == VoiceShortcutBook.Saved.Full -> texts.full
                    else -> {
                        onSaved(check.trigger)
                        null
                    }
                }
            },
            testTag = "a11y_command_save",
        )
        BigButton(stringResource(Res.string.a11y_commands_cancel), onClick = onCancel, primary = false, testTag = "a11y_command_cancel")
    }
}

@Composable
private fun FormField(value: String, onChange: (String) -> Unit, label: StringResource, tag: String, ime: ImeAction) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label), style = MaterialTheme.typography.titleMedium) },
        textStyle = MaterialTheme.typography.titleLarge,
        singleLine = ime == ImeAction.Next,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ime),
        modifier = Modifier.fillMaxWidth().testTag(tag),
    )
}

private class CommandNotice(val trigger: String, val deleted: Boolean)

/** What works without any setup, in the order people need it. */
private val BUILT_IN: List<Pair<StringResource, StringResource>> = listOf(
    Res.string.a11y_builtin_photo to Res.string.a11y_builtin_photo_does,
    Res.string.a11y_builtin_live to Res.string.a11y_builtin_live_does,
    Res.string.a11y_builtin_follow_ups to Res.string.a11y_builtin_follow_ups_does,
    Res.string.a11y_builtin_time to Res.string.a11y_builtin_time_does,
    Res.string.a11y_builtin_list to Res.string.a11y_builtin_list_does,
    Res.string.a11y_builtin_setup to Res.string.a11y_builtin_setup_does,
    Res.string.a11y_builtin_photo_word to Res.string.a11y_builtin_photo_word_does,
    Res.string.a11y_builtin_delete to Res.string.a11y_builtin_delete_does,
)
