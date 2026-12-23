package com.fersaiyan.cyanbridge.plugins.errandbrain

import androidx.compose.runtime.mutableStateOf
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import android.provider.Settings
import android.os.Build
import android.net.Uri
import android.content.Intent
import android.Manifest
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.plugins.NativePluginPermissions
import com.fersaiyan.cyanbridge.ui.nav.NavScreen
import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.plugins.settings.PluginFieldLabel
import com.fersaiyan.cyanbridge.plugins.settings.PluginFilterChip
import com.fersaiyan.cyanbridge.plugins.settings.PluginHistoryCard
import com.fersaiyan.cyanbridge.plugins.settings.PluginSettingsCard
import com.fersaiyan.cyanbridge.plugins.settings.PluginSettingsScaffold
import com.fersaiyan.cyanbridge.plugins.settings.PluginSettingsSectionTitle
import com.fersaiyan.cyanbridge.plugins.settings.PluginSwitchRow
import com.fersaiyan.cyanbridge.plugins.settings.nativePluginViewModel
import com.fersaiyan.cyanbridge.shared.plugins.settings.ErrandBrainSettingsViewModel
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs.ErrandBrain

class ErrandBrainSettingsDestination : NavScreen() {

    internal val viewModel by nativePluginViewModel(ErrandBrain, ::ErrandBrainSettingsViewModel)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ErrandBrainSettingsScreen(viewModel, onBack = ::finish) }
    }
}

private val priorityOptions = listOf("low", "medium", "high", "urgent")
private val categoryOptions = listOf("personal", "work", "shopping", "health", "finance")

@Composable
fun ErrandBrainSettingsScreen(
    viewModel: ErrandBrainSettingsViewModel,
    onBack: () -> Unit,
) {
    val switchContext = androidx.compose.ui.platform.LocalContext.current
    val state = viewModel.state
    PluginSettingsScaffold(
        title = stringResource(R.string.compose_plugin_settings_title, stringResource(R.string.plugin_remind_me_name)),
        onBack = onBack,
    ) {
        // Section: General
        PluginSettingsSectionTitle(stringResource(R.string.compose_general))
        PluginSettingsCard {
            PluginSwitchRow(
                label = stringResource(R.string.compose_errand_enabled),
                checked = state.enabled,
                onCheckedChange = { on -> NativePluginPermissions.onSwitch(switchContext, NativePluginIds.ERRAND_BRAIN, on, viewModel::onEnabledChange) },
            )

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                stringResource(R.string.plugin_remind_me_help),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        PluginSettingsSectionTitle(stringResource(R.string.plugin_remind_me_list_title))
        RemindMeListCard()

        // Section: Reminders
        PluginSettingsSectionTitle(stringResource(R.string.compose_reminders))
        PluginSettingsCard {
            PluginSwitchRow(
                label = stringResource(R.string.compose_reminders_enabled),
                checked = state.reminderEnabled,
                onCheckedChange = viewModel::onReminderEnabledChange,
            )

            if (state.reminderEnabled) {
                Spacer(modifier = Modifier.height(12.dp))
                RemindMeTargetSettings()
            }
        }

        // Section: Defaults
        PluginSettingsSectionTitle(stringResource(R.string.compose_defaults))
        PluginSettingsCard {
            PluginFieldLabel(stringResource(R.string.compose_default_priority))
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                priorityOptions.forEach { priority ->
                    PluginFilterChip(
                        selected = state.defaultPriority == priority,
                        onClick = { viewModel.onDefaultPrioritySelected(priority) },
                        label = priority.replaceFirstChar { it.titlecase() },
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            PluginFieldLabel(stringResource(R.string.compose_default_category))
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                categoryOptions.take(5).forEach { category ->
                    PluginFilterChip(
                        selected = state.defaultCategory == category,
                        onClick = { viewModel.onDefaultCategorySelected(category) },
                        label = category.replaceFirstChar { it.titlecase() },
                    )
                }
            }
        }

        // Section: History
        PluginSettingsSectionTitle(stringResource(R.string.compose_task_history))
        PluginHistoryCard(
            maxHistoryLabel = stringResource(R.string.compose_max_stored_tasks, state.maxHistory),
            maxHistory = state.maxHistory,
            valueRange = 50f..1000f,
            steps = 94,
            onMaxHistoryChange = viewModel::onMaxHistoryChange,
            onClearHistory = viewModel::onClearHistory,
        )

        Spacer(modifier = Modifier.height(32.dp))
    }
}

/** The list: upcoming reminders, then open tasks, then done ones (tap to check off, bin to delete). */
@Composable
private fun RemindMeListCard() {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    val reminders = remember(version) {
        RemindMe.reminders(context).filter { !it.isTriggered }.sortedBy { it.reminderTime }
    }
    val tasks = remember(version) {
        RemindMe.tasks(context).sortedWith(compareBy<TaskEntry> { it.isCompleted }.thenByDescending { it.timestampMs })
    }
    val timeFormat = remember { java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT) }
    PluginSettingsCard {
        if (reminders.isEmpty() && tasks.isEmpty()) {
            Text(
                stringResource(R.string.plugin_remind_me_list_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        reminders.forEach { reminder ->
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.plugin_remind_me_list_reminder, timeFormat.format(java.util.Date(reminder.reminderTime)), reminder.title),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                IconButton(onClick = { RemindMe.deleteReminder(context, reminder.id); version++ }) {
                    Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.plugin_remind_me_delete))
                }
            }
        }
        tasks.forEach { task ->
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = task.isCompleted,
                    onCheckedChange = { RemindMe.setTaskCompleted(context, task.id, it); version++ },
                )
                Text(
                    task.title,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    textDecoration = if (task.isCompleted) TextDecoration.LineThrough else null,
                    color = if (task.isCompleted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                )
                IconButton(onClick = { RemindMe.deleteTask(context, task.id); version++ }) {
                    Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.plugin_remind_me_delete))
                }
            }
        }
    }
}

/** Where timed reminders go (Remind Me or a calendar the user picks) and whether they ring exactly. */
@Composable
private fun RemindMeTargetSettings() {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    val inCalendar = remember(version) { ErrandBrainPreferences.remindersInCalendar(context) }
    val calendarId = remember(version) { ErrandBrainPreferences.calendarId(context) }
    var calendars by remember { mutableStateOf(RemindMeCalendar.writableCalendars(context)) }
    var choosing by remember { mutableStateOf(false) }
    val askCalendar = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        calendars = RemindMeCalendar.writableCalendars(context)
        choosing = RemindMeCalendar.hasPermission(context)
    }

    PluginFieldLabel(stringResource(R.string.plugin_remind_me_save_to))
    Spacer(modifier = Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PluginFilterChip(
            selected = !inCalendar,
            onClick = { ErrandBrainPreferences.setReminderCalendar(context, null); choosing = false; version++ },
            label = stringResource(R.string.plugin_remind_me_target_app),
        )
        PluginFilterChip(
            selected = inCalendar,
            onClick = {
                if (RemindMeCalendar.hasPermission(context)) {
                    calendars = RemindMeCalendar.writableCalendars(context)
                    choosing = true
                } else {
                    askCalendar.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))
                }
            },
            label = stringResource(R.string.plugin_remind_me_target_calendar),
        )
    }
    if (choosing || inCalendar) {
        Spacer(modifier = Modifier.height(8.dp))
        if (calendars.isEmpty()) {
            Text(stringResource(R.string.plugin_remind_me_no_calendar), style = MaterialTheme.typography.bodySmall)
        }
        calendars.forEach { calendar ->
            PluginFilterChip(
                selected = inCalendar && calendarId == calendar.id,
                onClick = { ErrandBrainPreferences.setReminderCalendar(context, calendar.id); choosing = false; version++ },
                label = if (calendar.account.isBlank() || calendar.account == calendar.name) calendar.name else "${calendar.name} (${calendar.account})",
            )
        }
    }

    Spacer(modifier = Modifier.height(12.dp))
    val exact = remember(version) { ErrandBrainReminderScheduler.canRingExactly(context) }
    PluginSwitchRow(
        label = stringResource(R.string.plugin_remind_me_exact_label),
        checked = exact,
        onCheckedChange = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
            version++
        },
    )
    Text(
        stringResource(if (exact) R.string.plugin_remind_me_exact_on else R.string.plugin_remind_me_exact_off),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
