package com.fersaiyan.cyanbridge.shared.ui.pro

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.billing.BillingCatalog
import com.fersaiyan.cyanbridge.shared.billing.BillingPlan
import com.fersaiyan.cyanbridge.shared.billing.ProSubscriptionSettingsUiState
import com.fersaiyan.cyanbridge.shared.customization.GlassesCustomizationActions
import com.fersaiyan.cyanbridge.shared.customization.GlassesCustomizationUiState
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class, ExperimentalResourceApi::class)
@Composable
fun ProSubscriptionSettingsScreen(
    state: ProSubscriptionSettingsUiState,
    onRefreshPlan: () -> Unit,
    onChangePlan: (String) -> Unit,
    onCancelSubscription: () -> Unit,
    onRefreshAccount: () -> Unit,
    onRefreshQuota: () -> Unit,
    onRefreshModels: () -> Unit,
    onJoinBeta: () -> Unit,
    onStartGeminiLive: () -> Unit,
    onCloudSyncChange: (Boolean) -> Unit,
    onPrioritySupportChange: (Boolean) -> Unit,
    onPluginRewardsChange: (Boolean) -> Unit,
    onEarlyAccessDevicesChange: (Boolean) -> Unit,
    onBackupFrequencyChange: (Int) -> Unit,
    onSupportChannelChange: (Int) -> Unit,
    /** The Non-live model picker (stored as the requests model). */
    onRequestsModelChange: (String) -> Unit,
    onLiveModeChange: (String) -> Unit,
    onSystemPromptChange: (String) -> Unit,
    onResetSystemPrompt: () -> Unit,
    onBack: () -> Unit,
    onMemoryForCloudChange: (Boolean) -> Unit = {},
    /** The current Live mode's description for the Gemini Live card; null hides it. */
    liveModeDescription: String? = null,
    customization: GlassesCustomizationUiState? = null,
    customizationActions: GlassesCustomizationActions? = null,
    /** False hides "Change plan" (a host that may not sell, e.g. iOS with web checkout off). */
    showChangePlan: Boolean = true,
    /** False hides the Gemini Live card (hosts without Live). */
    showGeminiLive: Boolean = true,
    /** Shows "Sign out on this device" in the Account card. */
    onSignOut: (() -> Unit)? = null,
    /** False hides the preferences card (cloud backup, support channel, plugin rewards): iOS uses none of them. */
    showPreferences: Boolean = true,
) {
    var showChangePlanDialog by remember { mutableStateOf(false) }
    var showCancelDialog by remember { mutableStateOf(false) }
    var selectedPlanId by remember(state.plan) {
        mutableStateOf(
            BillingCatalog.plans.firstOrNull { it.id == state.plan.removePrefix("Plan: ").trim() }?.id
                ?: BillingCatalog.plans.getOrNull(1)?.id
                ?: BillingCatalog.plans.firstOrNull()?.id.orEmpty(),
        )
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
         topBar = { TopAppBar(title = { Text(stringResource(Res.string.pro_settings_title)) }) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("pro_settings_list")
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                 ProSettingsCard(stringResource(Res.string.pro_plan), hero = true) {
                    Text(state.planStatus, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(state.plan, style = MaterialTheme.typography.bodySmall)
                    Text(state.expires, style = MaterialTheme.typography.bodySmall)
                    Text(state.verified, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onRefreshPlan, modifier = Modifier.weight(1f), shapes = ButtonDefaults.shapes()) {
                            Text(stringResource(Res.string.pro_refresh))
                        }
                        if (showChangePlan) Button(onClick = { showChangePlanDialog = true }, modifier = Modifier.weight(1f), shapes = ButtonDefaults.shapes()) {
                            Text(stringResource(Res.string.pro_change_plan))
                        }
                    }
                    OutlinedButton(
                        onClick = { showCancelDialog = true },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                         Text(stringResource(Res.string.pro_cancel_subscription))
                    }
                }
            }
            item {
                 ProSettingsCard(stringResource(Res.string.pro_account)) {
                    Text(state.accountEmail, style = MaterialTheme.typography.bodySmall)
                    Text(state.accountToken, style = MaterialTheme.typography.bodySmall)
                    Text(state.accountSubscription, style = MaterialTheme.typography.bodySmall)
                     OutlinedButton(onClick = onRefreshAccount, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.pro_refresh_account)) }
                    if (onSignOut != null) {
                        TextButton(onClick = onSignOut, modifier = Modifier.fillMaxWidth().testTag("pro_sign_out"), shapes = ButtonDefaults.shapes()) {
                            Text(stringResource(Res.string.i18n_pro_sign_out_device))
                        }
                    }
                }
            }
            if (customization != null && customizationActions != null) {
                item { GlassesCustomizationCard(customization, customizationActions) }
            }
            item {
                 ProSettingsCard(stringResource(Res.string.pro_model_routing)) {
                    if (state.liveModeOptions.isNotEmpty()) {
                        ModelChoice(stringResource(Res.string.pro_live_mode_choice), state.liveMode, state.liveModeOptions, onLiveModeChange)
                    }
                    ModelChoice(stringResource(Res.string.pro_non_live_model), state.requestsModel, state.modelOptions, onRequestsModelChange)
                    Text(
                        state.modelPickerNote.ifBlank { stringResource(Res.string.pro_model_picker_note) },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(Res.string.pro_two_choice_scope),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = state.systemPrompt,
                        onValueChange = onSystemPromptChange,
                        label = { Text(stringResource(Res.string.pro_system_prompt)) },
                        minLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(onClick = onResetSystemPrompt, shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(Res.string.pro_reset_system_prompt))
                    }
                    ToggleSetting(stringResource(Res.string.pro_memory_for_cloud), state.memoryForCloud, onMemoryForCloudChange)
                    Text(
                        stringResource(Res.string.pro_memory_for_cloud_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ActionButtons(
                         primaryLabel = stringResource(Res.string.pro_refresh_models),
                        onPrimary = onRefreshModels,
                         secondaryLabel = stringResource(Res.string.pro_refresh_quota),
                        onSecondary = onRefreshQuota,
                    )
                    Text(state.quotaStatus, style = MaterialTheme.typography.bodySmall)
                    if (state.quotaBreakdown.isNotBlank()) {
                        Text(state.quotaBreakdown, style = MaterialTheme.typography.bodySmall)
                    }
                    state.quotaProgress?.let { percent ->
                        LinearProgressIndicator(
                            progress = { percent.coerceIn(0, 100) / 100f },
                            modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(8.dp)),
                        )
                    }
                }
            }
            if (showPreferences) item {
                 ProSettingsCard(stringResource(Res.string.pro_preferences)) {
                     ToggleSetting(stringResource(Res.string.pro_cloud_sync), state.cloudSync, onCloudSyncChange)
                     ToggleSetting(stringResource(Res.string.pro_priority_support), state.prioritySupport, onPrioritySupportChange)
                     ToggleSetting(stringResource(Res.string.pro_plugin_rewards), state.pluginRewards, onPluginRewardsChange)
                     ToggleSetting(stringResource(Res.string.pro_early_device_access), state.earlyAccessDevices, onEarlyAccessDevicesChange)
                    ChoiceChips(
                         title = stringResource(Res.string.pro_backup_frequency),
                         labels = listOf(
                             stringResource(Res.string.pro_one_hour),
                             stringResource(Res.string.pro_six_hours),
                             stringResource(Res.string.pro_daily),
                         ),
                        selectedIndex = state.backupFrequencyIndex,
                        onSelected = onBackupFrequencyChange,
                    )
                    ChoiceChips(
                         title = stringResource(Res.string.pro_support_channel),
                         labels = listOf(
                             stringResource(Res.string.pro_in_app),
                             stringResource(Res.string.pro_email),
                             stringResource(Res.string.pro_discord),
                         ),
                        selectedIndex = state.supportChannelIndex,
                        onSelected = onSupportChannelChange,
                    )
                }
            }
            item {
                 ProSettingsCard(stringResource(Res.string.pro_beta_cloud)) {
                    Text(
                         state.betaStatus.ifBlank { stringResource(Res.string.pro_beta_interest) },
                        style = MaterialTheme.typography.bodySmall,
                    )
                     OutlinedButton(onClick = onJoinBeta, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.pro_signup_beta)) }
                }
            }
            if (showGeminiLive) item {
                 ProSettingsCard(stringResource(Res.string.pro_gemini_live_title)) {
                    if (state.liveMode.isNotBlank()) {
                        Text(state.liveMode, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        liveModeDescription?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Text(
                         stringResource(Res.string.pro_gemini_live_description),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = onStartGeminiLive, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
                         Text(stringResource(Res.string.pro_open_gemini_live))
                    }
                }
            }
            item {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    OutlinedButton(onClick = onBack, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.pro_back)) }
                }
            }
        }
    }

    if (showChangePlanDialog) {
        AlertDialog(
            onDismissRequest = { showChangePlanDialog = false },
            icon = {
                DialogIconBadge {
                    androidx.compose.material3.Icon(Icons.Outlined.AutoAwesome, contentDescription = null)
                }
            },
             title = { Text(stringResource(Res.string.pro_change_plan)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    BillingCatalog.plans.forEach { plan ->
                        PlanChoice(
                            plan = plan,
                            selected = selectedPlanId == plan.id,
                            onClick = { selectedPlanId = plan.id },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showChangePlanDialog = false
                        onChangePlan(selectedPlanId)
                    },
                    shapes = ButtonDefaults.shapes(),
                 ) { Text(stringResource(Res.string.onboarding_continue)) }
            },
            dismissButton = {
                 TextButton(onClick = { showChangePlanDialog = false }, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.action_cancel)) }
            },
        )
    }

    if (showCancelDialog) {
        val isFreeTrial = state.plan.removePrefix("Plan: ").trim() == "free_trial"
        AlertDialog(
            onDismissRequest = { showCancelDialog = false },
            icon = {
                DialogIconBadge(destructive = true) {
                    androidx.compose.material3.Icon(Icons.Outlined.WarningAmber, contentDescription = null)
                }
            },
             title = { Text(stringResource(Res.string.pro_cancel_question)) },
            text = {
                Text(
                    if (isFreeTrial) {
                         stringResource(Res.string.pro_cancel_trial_question)
                    } else {
                        stringResource(Res.string.pro_cancel_period)
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showCancelDialog = false
                        onCancelSubscription()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    shapes = ButtonDefaults.shapes(),
                  ) { Text(stringResource(Res.string.pro_yes_cancel)) }
            },
            dismissButton = {
                 TextButton(onClick = { showCancelDialog = false }, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.pro_keep_subscription)) }
            },
        )
    }
}

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun PlanChoice(
    plan: BillingPlan,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(plan.name, style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(Res.string.pro_plan_localized_terms),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ProSettingsCard(
    title: String,
    hero: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec()),
        colors = CardDefaults.cardColors(
            containerColor = if (hero) {
                MaterialTheme.colorScheme.tertiaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
            contentColor = if (hero) {
                MaterialTheme.colorScheme.onTertiaryContainer
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        ),
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        Column(
            modifier = Modifier.padding(if (hero) 24.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (hero) {
                Surface(
                    modifier = Modifier.size(52.dp),
                    color = MaterialTheme.colorScheme.tertiary,
                    contentColor = MaterialTheme.colorScheme.onTertiary,
                    shape = MaterialTheme.shapes.large,
                ) {
                    androidx.compose.material3.Icon(
                        Icons.Outlined.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.padding(13.dp),
                    )
                }
            }
            Text(
                title,
                style = if (hero) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            content()
        }
    }
}

@Composable
private fun ToggleSetting(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun ActionButtons(
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String,
    onSecondary: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onClick = onPrimary, modifier = Modifier.weight(1f), shapes = ButtonDefaults.shapes()) { Text(primaryLabel) }
        OutlinedButton(onClick = onSecondary, modifier = Modifier.weight(1f), shapes = ButtonDefaults.shapes()) { Text(secondaryLabel) }
    }
}

@Composable
private fun ChoiceChips(
    title: String,
    labels: List<String>,
    selectedIndex: Int,
    onSelected: (Int) -> Unit,
) {
    Text(title, style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        labels.forEachIndexed { index, label ->
            FilterChip(selected = index == selectedIndex, onClick = { onSelected(index) }, label = { Text(label) })
        }
    }
}

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun ModelChoice(
    title: String,
    value: String,
    options: List<String>,
    onSelected: (String) -> Unit,
) {
    var showChoices by remember { mutableStateOf(false) }
    TextButton(onClick = { showChoices = true }, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
         Text(title + ": " + value.ifBlank { stringResource(Res.string.pro_select_model) })
    }
    if (showChoices) {
        AlertDialog(
            onDismissRequest = { showChoices = false },
             title = { Text(title) },
            text = {
                LazyColumn {
                    options.forEach { option ->
                        item {
                            TextButton(
                                onClick = {
                                    onSelected(option)
                                    showChoices = false
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shapes = ButtonDefaults.shapes(),
                            ) { Text(option) }
                        }
                    }
                }
            },
             confirmButton = { TextButton(onClick = { showChoices = false }, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.pro_close)) } },
        )
    }
}

@Composable
private fun DialogIconBadge(
    destructive: Boolean = false,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = Modifier.size(48.dp),
        color = if (destructive) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (destructive) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
        shape = MaterialTheme.shapes.large,
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() }
    }
}
