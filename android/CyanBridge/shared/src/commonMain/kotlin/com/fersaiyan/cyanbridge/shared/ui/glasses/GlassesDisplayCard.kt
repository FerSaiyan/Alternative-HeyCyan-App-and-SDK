package com.fersaiyan.cyanbridge.shared.ui.glasses

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridge
import com.fersaiyan.cyanbridge.shared.display.DisplayContent
import com.fersaiyan.cyanbridge.shared.display.DisplayInput
import com.fersaiyan.cyanbridge.shared.display.DisplayPriority
import com.fersaiyan.cyanbridge.shared.display.DisplayScreen
import com.fersaiyan.cyanbridge.shared.display.DisplaySettings
import com.fersaiyan.cyanbridge.shared.display.GlassesNotifications
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.action_back
import com.fersaiyan.cyanbridge.shared.generated.resources.display_answers
import com.fersaiyan.cyanbridge.shared.generated.resources.display_answers_detail
import com.fersaiyan.cyanbridge.shared.generated.resources.display_clear
import com.fersaiyan.cyanbridge.shared.generated.resources.display_empty
import com.fersaiyan.cyanbridge.shared.generated.resources.display_failed
import com.fersaiyan.cyanbridge.shared.generated.resources.display_notifications
import com.fersaiyan.cyanbridge.shared.generated.resources.display_notifications_access
import com.fersaiyan.cyanbridge.shared.generated.resources.display_notifications_detail
import com.fersaiyan.cyanbridge.shared.generated.resources.display_page
import com.fersaiyan.cyanbridge.shared.generated.resources.display_settings
import com.fersaiyan.cyanbridge.shared.generated.resources.display_speed
import com.fersaiyan.cyanbridge.shared.generated.resources.display_speed_detail
import com.fersaiyan.cyanbridge.shared.generated.resources.display_speed_fast
import com.fersaiyan.cyanbridge.shared.generated.resources.display_speed_normal
import com.fersaiyan.cyanbridge.shared.generated.resources.display_speed_slow
import com.fersaiyan.cyanbridge.shared.generated.resources.display_subtitles
import com.fersaiyan.cyanbridge.shared.generated.resources.display_subtitles_detail
import com.fersaiyan.cyanbridge.shared.generated.resources.display_test
import com.fersaiyan.cyanbridge.shared.generated.resources.display_test_text
import com.fersaiyan.cyanbridge.shared.generated.resources.display_title
import com.fersaiyan.cyanbridge.shared.generated.resources.onboarding_next
import com.fersaiyan.cyanbridge.shared.prefs.Pref
import com.fersaiyan.cyanbridge.shared.ui.components.ConnectedChoiceButton
import com.fersaiyan.cyanbridge.shared.ui.components.ConnectedChoiceRow
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** What the connected glasses show right now, and the way to [GlassesDisplaySettings]. For glasses with a display only. */
@Composable
internal fun GlassesDisplayCard() {
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    val screen by GlassesBridge.display.screen.collectAsState()
    Card(
        modifier = Modifier.fillMaxWidth().testTag("glasses_display"),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(Res.string.display_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            DisplayPreview(screen)
            ActionButton(
                label = stringResource(Res.string.display_settings),
                onClick = { settingsOpen = true },
                modifier = Modifier.fillMaxWidth().testTag("glasses_display_settings"),
            )
        }
    }
    if (settingsOpen) GlassesDisplaySettings(screen, onClose = { settingsOpen = false })
}

/** The lit text on the dark lens, with the page buttons for glasses that have none themselves. */
@Composable
private fun DisplayPreview(screen: DisplayScreen?) {
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp).testTag("glasses_display_preview"),
        shape = MaterialTheme.shapes.large,
        // The lens in both themes: what is black on it is not lit.
        color = Color.Black,
        contentColor = Color.White,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (screen == null) {
                Text(stringResource(Res.string.display_empty), style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.7f))
            } else {
                Text(screen.text, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
    if (screen != null && screen.pageCount > 1) {
        Text(
            stringResource(Res.string.display_page, screen.page + 1, screen.pageCount),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ActionRow(
            primaryLabel = stringResource(Res.string.action_back),
            onPrimary = { GlassesBridge.display.onInput(DisplayInput.Back) },
            primaryEnabled = screen.page > 0,
            secondaryLabel = stringResource(Res.string.onboarding_next),
            onSecondary = { GlassesBridge.display.onInput(DisplayInput.Next) },
            secondaryEnabled = screen.hasNext,
        )
    }
}

/** What shows up on the glasses and how fast it moves on, with a live preview. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GlassesDisplaySettings(screen: DisplayScreen?, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(Res.string.display_title), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            DisplayPreview(screen)
            val testText = stringResource(Res.string.display_test_text)
            val failed = stringResource(Res.string.display_failed)
            ActionRow(
                primaryLabel = stringResource(Res.string.display_test),
                onPrimary = {
                    scope.launch {
                        GlassesBridge.display.show("test", DisplayContent.Status(testText), DisplayPriority.ALERT)
                            .onFailure { AppDialogs.toast(failed) }
                    }
                },
                secondaryLabel = stringResource(Res.string.display_clear),
                onSecondary = { GlassesBridge.display.clearAll() },
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SwitchSetting(DisplaySettings.showAnswers, stringResource(Res.string.display_answers), stringResource(Res.string.display_answers_detail))
                SwitchSetting(
                    DisplaySettings.showLiveSubtitles, stringResource(Res.string.display_subtitles), stringResource(Res.string.display_subtitles_detail),
                )
                GlassesNotifications.access?.let { NotificationSetting(it) }
            }
            PageSpeed()
        }
    }
}

@Composable
private fun SwitchSetting(setting: Pref<Boolean>, title: String, detail: String) {
    var checked by remember { mutableStateOf(setting.get()) }
    SwitchRow(title, detail, checked) {
        checked = it
        setting.set(it)
    }
}

@Composable
private fun NotificationSetting(access: GlassesNotifications.Access) {
    val forwarding by GlassesNotifications.forwarding.collectAsState()
    val accessNeeded = stringResource(Res.string.display_notifications_access)
    SwitchRow(
        stringResource(Res.string.display_notifications), stringResource(Res.string.display_notifications_detail),
        checked = forwarding && access.granted(),
    ) { on ->
        if (!GlassesNotifications.setForwarding(on)) {
            AppDialogs.toast(accessNeeded, long = true)
            access.ask()
        }
    }
}

@Composable
private fun SwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 64.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun ColumnScope.PageSpeed() {
    var percent by remember { mutableStateOf(DisplaySettings.readingTimePercent.get()) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(Res.string.display_speed), style = MaterialTheme.typography.bodyLarge)
        Text(
            stringResource(Res.string.display_speed_detail),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ConnectedChoiceRow {
            PAGE_SPEEDS.forEachIndexed { index, (value, label) ->
                ConnectedChoiceButton(
                    selected = percent == value,
                    onClick = {
                        percent = value
                        DisplaySettings.readingTimePercent.set(value)
                    },
                    index = index,
                    count = PAGE_SPEEDS.size,
                    modifier = Modifier.weight(1f),
                ) { Text(stringResource(label)) }
            }
        }
    }
}

/** Reading time in percent of the usual. */
private val PAGE_SPEEDS = listOf(
    70 to Res.string.display_speed_fast, 100 to Res.string.display_speed_normal, 160 to Res.string.display_speed_slow,
)
