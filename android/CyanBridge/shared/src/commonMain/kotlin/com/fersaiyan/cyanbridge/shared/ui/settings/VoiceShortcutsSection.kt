package com.fersaiyan.cyanbridge.shared.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcut
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutBook
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutTexts
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutType
import com.fersaiyan.cyanbridge.shared.ui.components.ExpandableSectionCard

/**
 * Settings ▸ Voice shortcuts (iOS): the photo keywords and voice commands made by voice, each with Remove, and how to
 * make one. Texts follow the app language (pt, en, es; English otherwise).
 */
@Composable
internal fun VoiceShortcutsSection(book: VoiceShortcutBook) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    // The list changes by voice while the app runs; Settings re-reads the stored copy when it opens.
    LaunchedEffect(book) { book.reload() }
    val entries by book.entries.collectAsState()
    val texts = VoiceShortcutTexts(book.languageTag())
    ExpandableSectionCard(
        title = texts.settingsTitle,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        subtitle = texts.settingsHint,
        headerTestTag = "settings_voice_shortcuts",
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val keywords = entries.filter { it.type == VoiceShortcutType.PHOTO_KEYWORD }
            val commands = entries.filter { it.type == VoiceShortcutType.COMMAND }
            if (entries.isEmpty()) {
                Text(texts.settingsNone, style = MaterialTheme.typography.bodyMedium)
            }
            if (keywords.isNotEmpty()) {
                Text(texts.settingsPhotoKeywords, style = MaterialTheme.typography.titleSmall)
                keywords.forEach { ShortcutRow(it, texts, book) }
            }
            if (commands.isNotEmpty()) {
                if (keywords.isNotEmpty()) HorizontalDivider()
                Text(texts.settingsCommands, style = MaterialTheme.typography.titleSmall)
                commands.forEach { ShortcutRow(it, texts, book) }
            }
        }
    }
}

@Composable
private fun ShortcutRow(shortcut: VoiceShortcut, texts: VoiceShortcutTexts, book: VoiceShortcutBook) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voice_shortcut_${shortcut.trigger}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (shortcut.photo || shortcut.type == VoiceShortcutType.PHOTO_KEYWORD) {
            Icon(
                Icons.Outlined.PhotoCamera,
                contentDescription = null,
                modifier = Modifier.size(20.dp).padding(end = 4.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text("“${shortcut.trigger}”", style = MaterialTheme.typography.bodyMedium)
            if (shortcut.type == VoiceShortcutType.COMMAND) {
                Text(
                    "→ " + (shortcut.prompt ?: texts.settingsDescribePhoto),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (shortcut.type == VoiceShortcutType.COMMAND) {
            // The photo of a command can be turned on or off here (a spoken setup may have guessed wrong).
            Switch(
                checked = shortcut.photo,
                onCheckedChange = { book.setPhoto(shortcut, it) },
                modifier = Modifier
                    .testTag("voice_shortcut_photo_${shortcut.trigger}")
                    .semantics { contentDescription = texts.settingsPhotoSwitch(shortcut.trigger) },
            )
        }
        TextButton(
            onClick = { book.remove(shortcut) },
            modifier = Modifier.heightIn(min = 48.dp),
            shapes = ButtonDefaults.shapes(),
        ) {
            Text(texts.settingsRemove, color = MaterialTheme.colorScheme.error)
        }
    }
}
