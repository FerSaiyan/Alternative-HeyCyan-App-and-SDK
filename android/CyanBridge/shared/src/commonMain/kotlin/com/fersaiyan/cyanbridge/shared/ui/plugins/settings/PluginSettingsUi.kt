package com.fersaiyan.cyanbridge.shared.ui.plugins.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.ai.speaker.TranslatorPhrasePolicy.TwoWayBlocker
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.compose_back
import com.fersaiyan.cyanbridge.shared.generated.resources.compose_clear_history
import com.fersaiyan.cyanbridge.shared.generated.resources.compose_native_shortcut_add
import com.fersaiyan.cyanbridge.shared.generated.resources.compose_native_shortcut_disabled
import com.fersaiyan.cyanbridge.shared.generated.resources.compose_native_shortcut_enabled
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_keep_running_label
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_keep_running_off_hint
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_keep_running_on_hint
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_profile_hint
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_profile_setup
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voices_section
import com.fersaiyan.cyanbridge.shared.generated.resources.translator_two_way
import com.fersaiyan.cyanbridge.shared.generated.resources.translator_two_way_desc
import com.fersaiyan.cyanbridge.shared.generated.resources.translator_two_way_needs_language
import com.fersaiyan.cyanbridge.shared.generated.resources.translator_two_way_needs_profile
import com.fersaiyan.cyanbridge.shared.generated.resources.translator_two_way_needs_recognizer
import com.fersaiyan.cyanbridge.shared.plugins.PluginSessionLimits
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs
import org.jetbrains.compose.resources.stringResource

/*
 * Building blocks of the native plugin settings screens, ported from the Android app's plugins/settings/PluginSettingsUi
 * (same layout and texts), for platforms that draw them from commonMain (iOS).
 */

/** Top bar with a back arrow over a padded, scrolling column spaced 12 dp apart. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginSettingsScaffold(
    title: String,
    onBack: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrollState = rememberScrollState()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(Res.string.compose_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .consumeWindowInsets(paddingValues)
                .imePadding()
                .padding(16.dp)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
fun PluginSettingsSectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp),
    )
}

/** Full-width surface-variant card with 16 dp inner padding. */
@Composable
fun PluginSettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp), content = content)
    }
}

/** A label that fills the row, followed by a switch. */
@Composable
fun PluginSwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, enabled: Boolean = true) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

/** Filter chip whose selected container uses the primary color. */
@Composable
fun PluginFilterChip(selected: Boolean, onClick: () -> Unit, label: String, enabled: Boolean = true) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        label = { Text(label) },
        // The selected label must be readable on the primary fill (it defaulted to dark text on teal).
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primary,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
            selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary,
            selectedTrailingIconColor = MaterialTheme.colorScheme.onPrimary,
        ),
    )
}

/** Medium-weight caption above a chip row, as used for language/priority pickers. */
@Composable
fun PluginFieldLabel(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
}

/** "Custom instructions" card: a description, then a text field with a character counter. */
@Composable
fun PluginCustomInstructionsCard(
    description: String,
    label: String,
    placeholder: String,
    value: String,
    maxLength: Int,
    minLines: Int,
    maxLines: Int,
    onValueChange: (String) -> Unit,
) {
    PluginSettingsCard {
        Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(modifier = Modifier.height(8.dp))
        TextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(label) },
            placeholder = { Text(placeholder) },
            minLines = minLines,
            maxLines = maxLines,
            supportingText = { Text("${value.length}/$maxLength") },
        )
    }
}

/** History card: a max-entries slider followed by a full-width "Clear history" button. */
@Composable
fun PluginHistoryCard(
    maxHistoryLabel: String,
    maxHistory: Int,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    onMaxHistoryChange: (Int) -> Unit,
    onClearHistory: () -> Unit,
    clearLabel: String = stringResource(Res.string.compose_clear_history),
) {
    PluginSettingsCard {
        Text(maxHistoryLabel, style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = maxHistory.toFloat(),
            onValueChange = { newValue -> onMaxHistoryChange(newValue.toInt()) },
            valueRange = valueRange,
            steps = steps,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Button(onClick = onClearHistory, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
            Text(clearLabel)
        }
    }
}

/**
 * "Keep running until I stop it" (Android KeepRunningRow): off (the default), the plugin stops by itself after
 * [PluginSessionLimits.DEFAULT_LIMIT_MINUTES] and says so. [onChange] saves it and updates a running session.
 */
@Composable
fun KeepRunningRow(pluginId: String, onChange: (Boolean) -> Unit) {
    var keep by remember(pluginId) { mutableStateOf(PluginPrefs.Community.keepRunning[pluginId].get()) }
    PluginSwitchRow(
        label = stringResource(Res.string.plugin_keep_running_label),
        checked = keep,
        onCheckedChange = {
            keep = it
            onChange(it)
        },
    )
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        if (keep) {
            stringResource(Res.string.plugin_keep_running_on_hint)
        } else {
            stringResource(Res.string.plugin_keep_running_off_hint, PluginSessionLimits.DEFAULT_LIMIT_MINUTES)
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The glasses-tab shortcut slot of one native plugin (Android NativePluginShortcutPreference). */
@Composable
fun NativePluginShortcutPreference(pluginId: String, pluginTitle: String, onChanged: () -> Unit = {}) {
    var enabled by remember(pluginId) { mutableStateOf(PluginShortcutSlot.isEnabled(pluginId)) }
    PluginSettingsCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(Res.string.compose_native_shortcut_add),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
            )
            Switch(
                checked = enabled,
                onCheckedChange = { newValue ->
                    enabled = newValue
                    PluginShortcutSlot.setEnabled(pluginId, newValue)
                    onChanged()
                },
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = if (enabled) {
                stringResource(Res.string.compose_native_shortcut_enabled, pluginTitle)
            } else {
                stringResource(Res.string.compose_native_shortcut_disabled, pluginTitle)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The one native plugin shown on the glasses tab (Android CommunityPluginPrefs glasses-tab shortcut). */
object PluginShortcutSlot {
    fun pluginId(): String? = PluginPrefs.Community.glassesTabShortcutPlugin.get()?.takeIf { it.isNotBlank() }

    fun isEnabled(pluginId: String): Boolean = pluginId() == pluginId

    fun setEnabled(pluginId: String, enabled: Boolean) {
        if (enabled) {
            PluginPrefs.Community.glassesTabShortcutPlugin.set(pluginId)
        } else if (pluginId() == pluginId) {
            PluginPrefs.Community.glassesTabShortcutPlugin.set("")
        }
    }
}

/** What a voice plugin's settings show about telling the wearer's voice from others (Android PluginVoicesUi). */
data class PluginVoicesUi(
    val enrolled: Boolean,
    /** The wearer's phrases are recognized as theirs here. */
    val labels: Boolean,
    /** Translator only: why "Two-way conversation" cannot be turned on; null when it can. */
    val twoWayBlocker: TwoWayBlocker? = null,
)

/** The "Voices" card (Android PluginVoicesCard). */
@Composable
fun PluginVoicesCard(
    voices: PluginVoicesUi?,
    ownVoiceNote: String?,
    onSetUpVoiceProfile: () -> Unit,
    twoWay: (@Composable () -> Unit)? = null,
) {
    if (voices == null) return
    if (voices.enrolled && !voices.labels && twoWay == null) return
    PluginSettingsSectionTitle(stringResource(Res.string.plugin_voices_section))
    PluginSettingsCard {
        if (!voices.enrolled) {
            Text(
                stringResource(Res.string.plugin_voice_profile_hint),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("plugin_voice_profile_hint"),
            )
            TextButton(onClick = onSetUpVoiceProfile, modifier = Modifier.testTag("plugin_voice_profile_setup")) {
                Text(stringResource(Res.string.plugin_voice_profile_setup))
            }
        } else if (voices.labels && ownVoiceNote != null) {
            Text(ownVoiceNote, style = MaterialTheme.typography.bodyMedium)
        }
        twoWay?.let {
            Spacer(Modifier.height(8.dp))
            it()
        }
    }
}

/** The translator's "Two-way conversation" switch; off and disabled with a one-line reason when it cannot run. */
@Composable
fun TwoWayConversationRow(checked: Boolean, blocker: TwoWayBlocker?, onCheckedChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(stringResource(Res.string.translator_two_way), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(Res.string.translator_two_way_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            blocker?.let {
                Text(
                    stringResource(
                        when (it) {
                            TwoWayBlocker.NO_VOICE_PROFILE -> Res.string.translator_two_way_needs_profile
                            TwoWayBlocker.NEEDS_THEIR_LANGUAGE -> Res.string.translator_two_way_needs_language
                            // ANDROID_TOO_OLD never happens outside Android.
                            TwoWayBlocker.NO_ON_DEVICE_RECOGNIZER, TwoWayBlocker.ANDROID_TOO_OLD ->
                                Res.string.translator_two_way_needs_recognizer
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("translator_two_way_reason"),
                )
            }
        }
        Switch(
            checked = checked && blocker == null,
            onCheckedChange = onCheckedChange,
            enabled = blocker == null,
            modifier = Modifier.testTag("translator_two_way"),
        )
    }
}
