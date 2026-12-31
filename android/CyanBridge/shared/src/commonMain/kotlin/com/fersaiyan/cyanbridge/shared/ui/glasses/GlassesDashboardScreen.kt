package com.fersaiyan.cyanbridge.shared.ui.glasses

import com.fersaiyan.cyanbridge.shared.ui.ascii.DangerScene
import com.fersaiyan.cyanbridge.shared.ui.ascii.TransferScene
import com.fersaiyan.cyanbridge.shared.ui.ascii.SyncTrayScene
import com.fersaiyan.cyanbridge.shared.ui.ascii.OfflineScene
import com.fersaiyan.cyanbridge.shared.ui.ascii.GlassesScene
import com.fersaiyan.cyanbridge.shared.ui.ascii.AsciiGround
import com.fersaiyan.cyanbridge.shared.ui.ascii.AsciiAnimation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material.icons.outlined.Autorenew
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.outlined.Battery6Bar
import androidx.compose.material.icons.outlined.Battery5Bar
import androidx.compose.material.icons.outlined.Battery4Bar
import androidx.compose.material.icons.outlined.Battery3Bar
import androidx.compose.material.icons.outlined.Battery2Bar
import androidx.compose.material.icons.outlined.Battery1Bar
import androidx.compose.material.icons.outlined.Battery0Bar
import androidx.compose.material.icons.outlined.BatteryFull
import androidx.compose.material.icons.outlined.BatteryAlert
import androidx.compose.material.icons.outlined.BatteryUnknown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.rotate
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.style.TextAlign
import com.fersaiyan.cyanbridge.shared.generated.resources.dashboard_connecting
import com.fersaiyan.cyanbridge.shared.generated.resources.dashboard_start_gemini_live
import com.fersaiyan.cyanbridge.shared.generated.resources.mentra_ota_open_button
import com.fersaiyan.cyanbridge.shared.generated.resources.dashboard_conn_bluetooth_unavailable
import com.fersaiyan.cyanbridge.shared.generated.resources.dashboard_conn_disconnecting
import com.fersaiyan.cyanbridge.shared.generated.resources.dashboard_conn_disconnected
import com.fersaiyan.cyanbridge.shared.generated.resources.dashboard_conn_connected
import com.fersaiyan.cyanbridge.shared.generated.resources.dashboard_media_audio
import com.fersaiyan.cyanbridge.shared.generated.resources.dashboard_media_videos
import com.fersaiyan.cyanbridge.shared.generated.resources.dashboard_media_photos
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.SmartDisplay
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Card
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAudioPairing
import com.fersaiyan.cyanbridge.shared.glasses.AiWakeWordRoute
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardAction
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateBatteryUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateUiState
import com.fersaiyan.cyanbridge.shared.glasses.FamilyFirmwareCommand
import com.fersaiyan.cyanbridge.shared.glasses.updateCard
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupStripUiState
import com.fersaiyan.cyanbridge.shared.glasses.FirmwarePatchRequestUiState
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginShortcutAction
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginShortcutUiState
import com.fersaiyan.cyanbridge.shared.glasses.MetaRaybanUiState
import com.fersaiyan.cyanbridge.shared.glasses.META_BETA_ACCESS_URL
import androidx.compose.ui.platform.LocalUriHandler
import com.fersaiyan.cyanbridge.shared.glasses.MetaPairingIssueAction
import com.fersaiyan.cyanbridge.shared.glasses.MetaRegistrationPhase
import com.fersaiyan.cyanbridge.shared.glasses.resolveMetaPairingIssue
import com.fersaiyan.cyanbridge.shared.glasses.MeizuMyvuUiState
import com.fersaiyan.cyanbridge.shared.glasses.MemoMindPanelCommand
import com.fersaiyan.cyanbridge.shared.glasses.MemoMindUiState
import com.fersaiyan.cyanbridge.shared.glasses.MentraDisplayPanelCommand
import com.fersaiyan.cyanbridge.shared.glasses.MentraDisplayUiState
import com.fersaiyan.cyanbridge.shared.glasses.OtaChips
import com.fersaiyan.cyanbridge.shared.glasses.OtaFirmwareSource
import com.fersaiyan.cyanbridge.shared.glasses.OtaSectionUiState
import com.fersaiyan.cyanbridge.shared.glasses.WifiAdbDebugUiState
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.platform.platformSupportsTasker
import com.fersaiyan.cyanbridge.shared.ui.components.ConnectedChoiceButton
import com.fersaiyan.cyanbridge.shared.ui.components.ConnectedChoiceRow
import com.fersaiyan.cyanbridge.shared.ui.components.CyanBridgeTransferProgress
import com.fersaiyan.cyanbridge.shared.ui.localizedOtaSourceDescription
import com.fersaiyan.cyanbridge.shared.ui.localizedOtaChipsDescription
import com.fersaiyan.cyanbridge.shared.ui.localizedOtaChipsLabel
import com.fersaiyan.cyanbridge.shared.ui.localizedOtaSourceLabel
import com.fersaiyan.cyanbridge.shared.ui.localizedOtaTargetLabel
import com.fersaiyan.cyanbridge.shared.ui.theme.LocalReducedMotion
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class, ExperimentalResourceApi::class)
@Composable
fun GlassesDashboardScreen(
    state: GlassesDashboardUiState,
    onAction: (GlassesDashboardAction) -> Unit,
    liveVideoSlot: @Composable () -> Unit = {},
    /** The local model's download / optimization strip (ModelSetupProgressHub); null hides it. */
    modelSetup: ModelSetupStripUiState? = null,
    onModelSetupRetry: () -> Unit = {},
    onModelSetupDismiss: () -> Unit = {},
    /** A HeyCyan update (GlassesUpdateHub); the other families' comes from [state]. */
    glassesUpdate: GlassesUpdateUiState? = null,
    onGlassesUpdateDismiss: () -> Unit = {},
    /** A found update that waits for the glasses battery. */
    glassesUpdateBattery: GlassesUpdateBatteryUiState? = null,
    onGlassesUpdateLater: () -> Unit = {},
) {
    var showWifiAdbConfirmation by remember { mutableStateOf(false) }
    var wifiAdbRiskAcknowledged by remember { mutableStateOf(false) }
    var showOtaFirmwareSourcePicker by remember { mutableStateOf(false) }
    var otaFirmwareRiskAcknowledged by remember { mutableStateOf(false) }

    if (showWifiAdbConfirmation && state.wifiAdbDebug.isAvailable) {
        AlertDialog(
            onDismissRequest = {
                showWifiAdbConfirmation = false
                wifiAdbRiskAcknowledged = false
            },
            icon = { WarningDialogIcon() },
            title = { Text(stringResource(Res.string.dashboard_privileged_adb_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(Res.string.dashboard_privileged_adb_body))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = wifiAdbRiskAcknowledged,
                            onCheckedChange = { wifiAdbRiskAcknowledged = it },
                            modifier = Modifier.testTag("wifi_adb_risk_acknowledgement"),
                        )
                        Text(stringResource(Res.string.dashboard_privileged_adb_acknowledge))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = wifiAdbRiskAcknowledged,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("wifi_adb_confirm_start"),
                    onClick = {
                        showWifiAdbConfirmation = false
                        wifiAdbRiskAcknowledged = false
                        onAction(GlassesDashboardAction.RequestStartWifiAdbDebug)
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(Res.string.dashboard_start_privileged_adb)) }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        showWifiAdbConfirmation = false
                        wifiAdbRiskAcknowledged = false
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(Res.string.action_cancel)) }
            },
        )
    }

    if (showOtaFirmwareSourcePicker && state.showAdvancedOta) {
        OtaFirmwareSourcePickerDialog(
            riskAcknowledged = otaFirmwareRiskAcknowledged,
            onRiskAcknowledgedChange = { otaFirmwareRiskAcknowledged = it },
            onDismissRequest = {
                showOtaFirmwareSourcePicker = false
                otaFirmwareRiskAcknowledged = false
            },
            onSelected = { source, chips ->
                showOtaFirmwareSourcePicker = false
                otaFirmwareRiskAcknowledged = false
                onAction(GlassesDashboardAction.RequestOtaFirmware(source, chips))
            },
        )
    }

    state.firmwarePatchRequest?.takeIf { state.showAdvancedOta }?.let { request ->
        FirmwarePatchRequestDialog(
            request = request,
            onDismissRequest = {
                if (!request.isSubmitting) {
                    onAction(GlassesDashboardAction.DismissFirmwarePatchRequest)
                }
            },
            onSubmit = { contactEmail ->
                onAction(GlassesDashboardAction.SubmitFirmwarePatchRequest(contactEmail))
            },
        )
    }

    if (state.showTransportPermissionDialog) {
        TransportPermissionDialog(
            feature = state.transportPermissionFeature,
            onGrant = { onAction(GlassesDashboardAction.RequestTransportPermission) },
            onDismiss = { onAction(GlassesDashboardAction.DismissTransportPermissionDialog) },
        )
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = { TopAppBar(title = { Text(stringResource(Res.string.dashboard_title)) }) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .testTag("glasses_dashboard"),
            contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.meeting.isRecording) {
                item {
                    MeetingBanner(
                        label = state.meeting.bannerLabel.ifBlank { stringResource(Res.string.dashboard_recording_active) },
                        onStop = { onAction(GlassesDashboardAction.StopMeetingCapture) },
                    )
                }
            }
            item { StatusCard(state) }
            state.audioPairing?.let { pairing ->
                item(key = "audio_pairing") {
                    AudioPairingCard(pairing, onPair = { onAction(GlassesDashboardAction.PairGlassesAudio) })
                }
            }
            val update = glassesUpdate ?: state.familyOta?.updateCard()
            if (update != null) {
                item(key = "glasses_update") {
                    GlassesUpdateCard(
                        state = update,
                        onCancel = { onAction(GlassesDashboardAction.CancelOta) },
                        onDismiss = {
                            if (glassesUpdate != null) onGlassesUpdateDismiss()
                            else onAction(GlassesDashboardAction.FamilyFirmware(FamilyFirmwareCommand.DISMISS))
                        },
                    )
                }
            }
            glassesUpdateBattery?.takeIf { update?.step?.isRunning != true }?.let { waiting ->
                item(key = "glasses_update_battery") { GlassesUpdateBatteryCard(waiting, onLater = onGlassesUpdateLater) }
            }
            modelSetup?.let { setup ->
                item(key = "model_setup") {
                    ModelSetupCard(state = setup, onRetry = onModelSetupRetry, onDismiss = onModelSetupDismiss)
                }
            }
            if (state.transfer.isVisible) {
                item {
                    TransferCard(
                        state = state,
                        onStop = { onAction(GlassesDashboardAction.StopSync) },
                    )
                }
            }
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.extraLarge,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SectionTitle(stringResource(Res.string.dashboard_connection))
                        ActionRow(
                            primaryLabel = stringResource(Res.string.dashboard_scan),
                            onPrimary = { onAction(GlassesDashboardAction.Scan) },
                            primaryStyle = ActionButtonStyle.Primary,
                            primaryIcon = Icons.Outlined.Search,
                            secondaryLabel = stringResource(Res.string.dashboard_reconnect),
                            onSecondary = { onAction(GlassesDashboardAction.Reconnect) },
                            secondaryIcon = Icons.Outlined.Autorenew,
                        )
                        ActionButton(
                            label = stringResource(Res.string.dashboard_disconnect),
                            onClick = { onAction(GlassesDashboardAction.Disconnect) },
                            style = ActionButtonStyle.Destructive,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            if (state.nativePluginShortcut != null) {
                item {
                    NativePluginShortcutSection(
                        shortcut = state.nativePluginShortcut,
                        onAction = onAction,
                    )
                }
            }
            if (state.showHeyCyanControls || state.showEyevueControls || state.showTuneBudsControls) {
                item { CoreGlassesControls(state, onAction, liveVideoSlot) }
            }
            if (state.showSdkCameraControls) {
                item { GlassesAssistantControls(state, onAction) }
                item { SdkCameraControls(state, onAction) }
                if (state.showCaptureSettings) item { WearingDetectionControl(state, onAction) }
                state.voiceWakeUpEnabled?.let { item { VoiceWakeUpControl(it, onAction) } }
                if (state.showSdkLivePreview) item { LivePreviewControls(state, onAction, liveVideoSlot) }
            }
            if (state.showMetaRaybanControls) {
                item { MetaRaybanControls(state.metaRayban, onAction) }
                item { GlassesAssistantControls(state, onAction) }
            }
            if (state.showMeizuMyvuControls) {
                item { MeizuMyvuControls(state.meizuMyvu, onAction) }
                item { GlassesAssistantControls(state, onAction) }
            }
            if (state.showMemoMindControls) {
                item { MemoMindControls(state.memoMind, onAction) }
                item { GlassesAssistantControls(state, onAction) }
            }
            if (state.showMentraDisplayControls) {
                item { MentraDisplayControls(state.mentraDisplay, onAction) }
            }
            if (state.wifiAdbDebug.isAvailable) {
                item {
                    WifiAdbDebugSection(
                        state = state.wifiAdbDebug,
                        onRequestStart = { showWifiAdbConfirmation = true },
                        onStop = { onAction(GlassesDashboardAction.StopWifiAdbDebug) },
                    )
                }
            }
            if (state.showAdvancedControls) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.extraLarge,
                        colors = CardDefaults.cardColors(
                            containerColor = if (state.advancedExpanded) {
                                MaterialTheme.colorScheme.surfaceVariant
                            } else {
                                MaterialTheme.colorScheme.surface
                            },
                        ),
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            TextButton(
                                onClick = { onAction(GlassesDashboardAction.ToggleAdvanced) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 56.dp)
                                    .testTag("advanced_controls_toggle"),
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(
                                    if (state.advancedExpanded) {
                                        stringResource(Res.string.dashboard_hide_advanced)
                                    } else {
                                        stringResource(Res.string.dashboard_show_advanced)
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(8.dp))
                                Surface(
                                    modifier = Modifier.size(40.dp),
                                    color = if (state.advancedExpanded) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    },
                                    contentColor = if (state.advancedExpanded) {
                                        MaterialTheme.colorScheme.onPrimary
                                    } else {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    },
                                    shape = MaterialTheme.shapes.large,
                                ) {
                                    Icon(
                                        imageVector = if (state.advancedExpanded) {
                                            Icons.Outlined.ExpandLess
                                        } else {
                                            Icons.Outlined.ExpandMore
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.padding(8.dp),
                                    )
                                }
                            }
                            AnimatedVisibility(
                                visible = state.advancedExpanded,
                                enter = fadeIn(animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec()) + expandVertically(
                                    animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                                ),
                                exit = fadeOut(animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec()) + shrinkVertically(
                                    animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                                ),
                            ) {
                                Column {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                    Column(modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)) {
                                        AdvancedControls(
                                            state = state,
                                            onAction = onAction,
                                            onRequestOtaFirmware = { showOtaFirmwareSourcePicker = true },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WifiAdbDebugSection(
    state: WifiAdbDebugUiState,
    onRequestStart: () -> Unit,
    onStop: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wifi_adb_debug_section"),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SectionTitle(stringResource(Res.string.dashboard_developer_tools), accented = true)
            Text(stringResource(Res.string.dashboard_adb_wifi), style = MaterialTheme.typography.titleMedium)
            StatusPill(stringResource(Res.string.dashboard_status, state.stateLabel))
            if (state.detail.isNotBlank()) {
                Text(
                    state.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            state.glassesIp?.let { Text(stringResource(Res.string.dashboard_glasses_ip, it), style = MaterialTheme.typography.bodySmall) }
            if (state.relayEndpoints.isNotEmpty()) {
                Text(
                    stringResource(Res.string.dashboard_relay_endpoints, state.relayEndpoints.joinToString()),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (state.preferredCommand.isNotBlank()) {
                Text(state.preferredCommand, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                stringResource(Res.string.dashboard_usb_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            ActionRow(
                primaryLabel = stringResource(Res.string.dashboard_start_adb_relay),
                onPrimary = onRequestStart,
                primaryEnabled = state.canStart,
                primaryStyle = ActionButtonStyle.Primary,
                secondaryLabel = stringResource(Res.string.dashboard_stop),
                onSecondary = onStop,
                secondaryEnabled = state.canStop,
                secondaryStyle = ActionButtonStyle.Destructive,
            )
        }
    }
}

@Composable
private fun NativePluginShortcutSection(
    shortcut: NativePluginShortcutUiState,
    onAction: (GlassesDashboardAction) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("native_plugin_shortcut_${shortcut.id}"),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(Res.string.dashboard_shortcuts, shortcut.title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = shortcut.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Surface(
                    color = if (shortcut.isEnabled) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    contentColor = if (shortcut.isEnabled) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    shape = MaterialTheme.shapes.large,
                ) {
                    Text(
                        text = stringResource(
                            if (shortcut.isEnabled) Res.string.dashboard_running else Res.string.dashboard_stopped,
                        ),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            shortcut.buttons.chunked(2).forEach { rowButtons ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowButtons.forEach { button ->
                        val buttonModifier = Modifier.weight(1f)
                        ActionButton(
                            label = button.label,
                            onClick = {
                                onAction(GlassesDashboardAction.RunNativePluginShortcut(button.action))
                            },
                            style = when (button.action) {
                                NativePluginShortcutAction.START -> ActionButtonStyle.Primary
                                NativePluginShortcutAction.STOP -> ActionButtonStyle.Destructive
                                else -> ActionButtonStyle.Neutral
                            },
                            modifier = buttonModifier,
                        )
                    }
                    if (rowButtons.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun MeetingBanner(label: String, onStop: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        Row(
            modifier = Modifier.padding(start = 20.dp, top = 12.dp, end = 8.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            TextButton(
                onClick = onStop,
                modifier = Modifier.heightIn(min = 48.dp),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(Res.string.dashboard_stop))
            }
        }
    }
}

@Composable
private fun AudioPairingCard(pairing: GlassesAudioPairing, onPair: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("dashboard_audio_pairing"),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(audioPairingText(pairing), style = MaterialTheme.typography.bodyLarge)
            if (pairing == GlassesAudioPairing.PAIR_IN_APP) {
                ActionButton(
                    label = stringResource(Res.string.audio_pairing_button),
                    onClick = onPair,
                    style = ActionButtonStyle.Primary,
                    modifier = Modifier.fillMaxWidth().testTag("dashboard_audio_pair_button"),
                )
            }
        }
    }
}

@Composable
internal fun audioPairingText(pairing: GlassesAudioPairing): String = stringResource(
    when (pairing) {
        GlassesAudioPairing.PAIR_IN_APP -> Res.string.audio_pairing_needed
        GlassesAudioPairing.PAIRING -> Res.string.audio_pairing_running
        GlassesAudioPairing.PAIR_IN_SETTINGS -> Res.string.a11y_audio_missing
    },
)

@Composable
private fun StatusCard(state: GlassesDashboardUiState) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Syncing: photos hop from the glasses to the phone, then drop into the tray at 100%.
            // Connected: the smartglasses turn slowly. Otherwise the link is broken and the bars keep trying.
            val scene = when {
                state.transfer.isVisible -> if ((state.transfer.progress ?: 0f) >= 1f) SyncTrayScene else TransferScene
                state.connectionLabel.startsWith("Connected") -> GlassesScene
                else -> OfflineScene
            }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                AsciiAnimation(
                    scene,
                    Modifier.widthIn(max = if (scene == OfflineScene) 240.dp else 280.dp).fillMaxWidth(),
                    ground = AsciiGround.SecondaryContainer,
                )
            }
            Text(
                text = stringResource(Res.string.dashboard_glasses_status),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                fontWeight = FontWeight.Bold,
            )
            BoxWithConstraints {
                val hasMetrics = state.showBattery || state.showStorage
                val metricsMaxWidth = maxWidth * 0.5f
                if (hasMetrics && maxWidth < 300.dp) {
                    Column {
                        StatusIdentity(state)
                        Spacer(Modifier.height(8.dp))
                        StatusMetrics(state, Alignment.Start)
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        StatusIdentity(state, Modifier.weight(1f))
                        // Cap the metrics so long storage labels wrap instead of squeezing the device name.
                        if (hasMetrics) StatusMetrics(state, Alignment.End, Modifier.widthIn(max = metricsMaxWidth))
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusIdentity(
    state: GlassesDashboardUiState,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.testTag("dashboard_status_identity"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            localizedConnectionLabel(state.connectionLabel),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Surface(
            color = MaterialTheme.colorScheme.secondary,
            contentColor = MaterialTheme.colorScheme.onSecondary,
            shape = MaterialTheme.shapes.large,
        ) {
            Text(
                text = stringResource(Res.string.dashboard_class, state.deviceClassLabel),
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun StatusMetrics(
    state: GlassesDashboardUiState,
    horizontalAlignment: Alignment.Horizontal,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.testTag("dashboard_status_metrics"),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.large,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (state.showBattery) {
                val level = state.batteryPercent
                MetricRow(
                    icon = batteryIcon(level),
                    text = level?.let { stringResource(Res.string.dashboard_battery, it) }
                        ?: stringResource(Res.string.dashboard_battery_unknown),
                    emphasized = true,
                    tint = if (level != null && level <= LOW_BATTERY_PERCENT) MaterialTheme.colorScheme.error else null,
                )
            }
            // Some glasses report no media counts; then only the platform's storage label (if any) shows.
            if (state.showStorage) {
                val counts = state.mediaCounts
                if (counts == null) {
                    MetricRow(Icons.Outlined.Folder, stringResource(Res.string.dashboard_storage, state.storageLabel))
                } else {
                    MetricRow(Icons.Outlined.Image, stringResource(Res.string.dashboard_media_photos, counts.photos))
                    MetricRow(Icons.Outlined.SmartDisplay, stringResource(Res.string.dashboard_media_videos, counts.videos))
                    MetricRow(Icons.Outlined.MusicNote, stringResource(Res.string.dashboard_media_audio, counts.audio))
                }
            }
        }
    }
}

private const val LOW_BATTERY_PERCENT = 15

/** Battery glyph that follows the charge: alert when low, bars in between, full near 100%. */
private fun batteryIcon(percent: Int?): ImageVector = when {
    percent == null -> Icons.Outlined.BatteryUnknown
    percent <= 5 -> Icons.Outlined.BatteryAlert
    percent >= 95 -> Icons.Outlined.BatteryFull
    else -> when ((percent * 7) / 100) {
        0 -> Icons.Outlined.Battery0Bar
        1 -> Icons.Outlined.Battery1Bar
        2 -> Icons.Outlined.Battery2Bar
        3 -> Icons.Outlined.Battery3Bar
        4 -> Icons.Outlined.Battery4Bar
        5 -> Icons.Outlined.Battery5Bar
        else -> Icons.Outlined.Battery6Bar
    }
}

/** One status line: the icon takes the place of the bullet. */
@Composable
private fun MetricRow(icon: ImageVector, text: String, emphasized: Boolean = false, tint: Color? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(if (emphasized) 18.dp else 16.dp),
            tint = tint ?: if (emphasized) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = text,
            style = if (emphasized) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodySmall,
            color = if (emphasized) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The platforms report connection states in English; show them in the app language. */
@Composable
internal fun localizedConnectionLabel(label: String): String = when (label.trim().trimEnd('.', '…')) {
    "Connected" -> stringResource(Res.string.dashboard_conn_connected)
    "Disconnected" -> stringResource(Res.string.dashboard_conn_disconnected)
    "Connecting" -> stringResource(Res.string.dashboard_connecting)
    "Disconnecting" -> stringResource(Res.string.dashboard_conn_disconnecting)
    "Bluetooth unavailable" -> stringResource(Res.string.dashboard_conn_bluetooth_unavailable)
    else -> label
}

@Composable
private fun TransferCard(
    state: GlassesDashboardUiState,
    onStop: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(Res.string.dashboard_sync_progress),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            StatusPill(stringResource(Res.string.dashboard_flow, state.transfer.flowLabel), tertiary = true)
            Text(state.transfer.countsLabel, style = MaterialTheme.typography.bodySmall)
            CyanBridgeTransferProgress(progress = state.transfer.progress)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = state.transfer.detail,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = onStop,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    if (state.transfer.isFinished) {
                        Text(stringResource(Res.string.action_close))
                    } else {
                        Text(
                            stringResource(Res.string.dashboard_stop_sync),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CoreGlassesControls(
    state: GlassesDashboardUiState,
    onAction: (GlassesDashboardAction) -> Unit,
    liveVideoSlot: @Composable () -> Unit = {},
) {
    Column(
        modifier = Modifier.testTag("glasses_core_controls"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        GlassesAssistantControls(state, onAction)
        Spacer(Modifier.height(8.dp))
        if (state.showCaptureSettings) {
            WearingDetectionControl(state, onAction)
            Spacer(Modifier.height(8.dp))
        }
        // Photo, video, audio and count live in the Advanced card; they stay here only when there is none.
        if (!state.showAdvancedControls) MediaControls(state, onAction)
        if (state.showMediaSync) {
            ActionButton(
                label = stringResource(Res.string.dashboard_sync_wifi),
                onClick = { onAction(GlassesDashboardAction.StartSync) },
                style = ActionButtonStyle.Primary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (state.controlsGuideAvailable && (state.showHeyCyanControls || state.showEyevueControls || state.showTuneBudsControls)) {
            ActionButton(
                label = stringResource(Res.string.dashboard_controls_guide),
                onClick = { onAction(GlassesDashboardAction.OpenControlsGuide) },
                modifier = Modifier.fillMaxWidth().testTag("dashboard_controls_guide"),
            )
        }
        LivePreviewControls(state, onAction, liveVideoSlot)
    }
}

@Composable
private fun LivePreviewControls(
    state: GlassesDashboardUiState,
    onAction: (GlassesDashboardAction) -> Unit,
    liveVideoSlot: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.livePreview.isAvailable) {
            Spacer(Modifier.height(8.dp))
            SectionTitle(
                state.livePreview.title ?: when {
                    state.showEyevueControls -> stringResource(Res.string.dashboard_eye_vue_live_preview)
                    state.showTuneBudsControls -> stringResource(Res.string.dashboard_tunebuds_live_preview)
                    state.showSdkLivePreview -> stringResource(Res.string.appearance_live_preview)
                    else -> stringResource(Res.string.dashboard_heycyan_live_preview)
                },
            )
            Text(
                text = state.livePreview.description ?: when {
                    state.showEyevueControls -> stringResource(Res.string.dashboard_eye_vue_description)
                    state.showTuneBudsControls -> stringResource(Res.string.dashboard_tunebuds_live_description)
                    state.showSdkLivePreview -> stringResource(Res.string.dashboard_glasses_live_description)
                    else -> stringResource(Res.string.dashboard_heycyan_live_description)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.livePreview.stateLabel != "Idle") {
                Text(
                    text = stringResource(Res.string.dashboard_status, state.livePreview.stateLabel),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (state.livePreview.detail.isNotBlank()) {
                    Text(
                        text = state.livePreview.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = state.livePreview.detailMaxLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            ActionRow(
                primaryLabel = if (state.livePreview.isScanning) {
                    stringResource(Res.string.dashboard_connecting)
                } else {
                    stringResource(Res.string.dashboard_start_live_preview)
                },
                onPrimary = { onAction(GlassesDashboardAction.StartLivePreview) },
                primaryEnabled = state.livePreview.canStart && !state.livePreview.isScanning,
                primaryStyle = ActionButtonStyle.Primary,
                secondaryLabel = stringResource(Res.string.dashboard_stop),
                onSecondary = { onAction(GlassesDashboardAction.StopLivePreview) },
                secondaryEnabled = state.livePreview.canStop,
                secondaryStyle = ActionButtonStyle.Destructive,
            )
            // Supported glasses render live video inline; transport and
            // orientation remain device-specific in the Android host.
            if ((state.showEyevueControls || state.showHeyCyanControls || state.showTuneBudsControls) &&
                state.livePreview.isPlaying &&
                state.livePreview.streamUrl != null
            ) {
                liveVideoSlot()
            } else if (state.livePreview.isPlaying) {
                state.livePreview.inlineVideo?.Content()
            }
            state.livePreview.quality?.let { quality ->
                LiveStreamQualityCard(quality, onSelect = { onAction(GlassesDashboardAction.SetLiveVideoQuality(it)) })
            }
            state.livePreview.broadcastLabel?.let { label ->
                ActionButton(
                    label = label,
                    onClick = { onAction(GlassesDashboardAction.OpenLiveBroadcast) },
                    modifier = Modifier.fillMaxWidth().testTag("live_broadcast"),
                )
            }
        }
    }
}

/** Photo, video, media count and sync of glasses behind an SDK (MoYoung; on iOS Mentra Live too); audio where the glasses record it. */
@Composable
private fun SdkCameraControls(
    state: GlassesDashboardUiState,
    onAction: (GlassesDashboardAction) -> Unit,
) {
    Column(
        modifier = Modifier.testTag("sdk_camera_controls"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionTitle(stringResource(Res.string.dashboard_media_controls))
        ActionRow(
            primaryLabel = stringResource(Res.string.dashboard_photo),
            onPrimary = { onAction(GlassesDashboardAction.CapturePhoto) },
            secondaryLabel = stringResource(if (state.isVideoRecording) Res.string.dashboard_stop else Res.string.dashboard_video),
            onSecondary = { onAction(GlassesDashboardAction.ToggleVideo) },
        )
        if (state.showSdkAudioRecording) {
            ActionButton(
                label = stringResource(if (state.isAudioRecording) Res.string.dashboard_stop else Res.string.dashboard_audio),
                onClick = { onAction(GlassesDashboardAction.StartAudioRecording) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (state.showMediaCount) {
            ActionButton(
                label = stringResource(Res.string.dashboard_count),
                onClick = { onAction(GlassesDashboardAction.RequestMediaCount) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (state.showMediaSync) {
            ActionButton(
                label = stringResource(Res.string.dashboard_sync_wifi),
                onClick = { onAction(GlassesDashboardAction.StartSync) },
                style = ActionButtonStyle.Primary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** Photo, video, audio and media count of HeyCyan, EyeVue and TuneBuds glasses. */
@Composable
private fun MediaControls(
    state: GlassesDashboardUiState,
    onAction: (GlassesDashboardAction) -> Unit,
) {
    Column(
        modifier = Modifier.testTag("dashboard_media_controls"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionTitle(stringResource(Res.string.dashboard_media_controls))
        ActionRow(
            primaryLabel = stringResource(Res.string.dashboard_photo),
            onPrimary = { onAction(GlassesDashboardAction.CapturePhoto) },
            secondaryLabel = if (state.isVideoRecording) {
                stringResource(Res.string.dashboard_stop)
            } else {
                stringResource(Res.string.dashboard_video)
            },
            onSecondary = { onAction(GlassesDashboardAction.ToggleVideo) },
        )
        val audioLabel = if (state.isAudioRecording) {
            stringResource(Res.string.dashboard_stop)
        } else {
            stringResource(Res.string.dashboard_audio)
        }
        if (!state.showMediaCount) {
            ActionButton(
                label = audioLabel,
                onClick = { onAction(GlassesDashboardAction.StartAudioRecording) },
                modifier = Modifier.fillMaxWidth(),
            )
        } else ActionRow(
            primaryLabel = audioLabel,
            onPrimary = { onAction(GlassesDashboardAction.StartAudioRecording) },
            secondaryLabel = stringResource(Res.string.dashboard_count),
            onSecondary = { onAction(GlassesDashboardAction.RequestMediaCount) },
        )
    }
}

@Composable
private fun WearingDetectionControl(
    state: GlassesDashboardUiState,
    onAction: (GlassesDashboardAction) -> Unit,
) = GlassesSwitch(
    title = stringResource(Res.string.dashboard_wearing_detection),
    support = when (state.wearingDetectionEnabled) {
        true -> stringResource(Res.string.dashboard_enabled_on_glasses)
        false -> stringResource(Res.string.dashboard_disabled_on_glasses)
        null -> stringResource(Res.string.dashboard_load_settings_state)
    },
    checked = state.wearingDetectionEnabled,
    tag = "wearing_detection",
    onChange = { onAction(GlassesDashboardAction.SetWearingDetection(it)) },
)

@Composable
private fun VoiceWakeUpControl(
    enabled: Boolean,
    onAction: (GlassesDashboardAction) -> Unit,
) = GlassesSwitch(
    title = stringResource(Res.string.dashboard_voice_wake_up),
    support = stringResource(Res.string.dashboard_voice_wake_up_restarts),
    checked = enabled,
    tag = "voice_wake_up",
    onChange = { onAction(GlassesDashboardAction.SetVoiceWakeUp(it)) },
)

/** A setting stored on the glasses; [checked] is null until they told it. */
@Composable
private fun GlassesSwitch(
    title: String,
    support: String,
    checked: Boolean?,
    tag: String,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("${tag}_control"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = support,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked == true,
            enabled = checked != null,
            onCheckedChange = onChange,
            modifier = Modifier.testTag("${tag}_switch"),
        )
    }
}

@Composable
private fun GlassesAssistantControls(
    state: GlassesDashboardUiState,
    onAction: (GlassesDashboardAction) -> Unit,
) {
    Column(
        modifier = Modifier.testTag("glasses_assistant_controls"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionTitle(stringResource(Res.string.dashboard_ai_assistant), accented = true)
        // The phone-assistant hand-off goes through Tasker: without it (iOS) questions always use the custom AI
        // provider, so there is nothing to choose.
        if (platformSupportsTasker) ConnectedChoiceRow {
            AssistantModeChip(
                label = stringResource(Res.string.dashboard_phone_assistant),
                mode = GlassesAssistantMode.PHONE_ASSISTANT,
                selectedMode = state.assistantMode,
                onAction = onAction,
                index = 0,
                modifier = Modifier.weight(1f),
            )
            AssistantModeChip(
                label = stringResource(
                    if (platformSupportsTasker) Res.string.dashboard_custom_provider
                    else Res.string.dashboard_custom_provider_no_tasker,
                ),
                mode = GlassesAssistantMode.CUSTOM_AI_PROVIDER,
                selectedMode = state.assistantMode,
                onAction = onAction,
                index = 1,
                modifier = Modifier.weight(1f),
            )
        }
        ActionRow(
            primaryLabel = stringResource(Res.string.dashboard_test_voice),
            onPrimary = { onAction(GlassesDashboardAction.TestVoiceQuestion) },
            secondaryLabel = stringResource(
                if (state.imageQueryEnabled) {
                    Res.string.dashboard_test_image
                } else {
                    Res.string.dashboard_image_query_unavailable
                },
            ),
            onSecondary = { onAction(GlassesDashboardAction.TestImageQuestion) },
            secondaryEnabled = state.imageQueryEnabled,
        )
        if (state.showStartGeminiLive && state.assistantMode == GlassesAssistantMode.CUSTOM_AI_PROVIDER) {
            // Questions answer on the phone; Live starts when asked for (the decision model's [live] route) or here.
            OutlinedButton(
                onClick = { onAction(GlassesDashboardAction.StartGeminiLive) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("start_gemini_live"),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(Res.string.dashboard_start_gemini_live))
            }
        }
        if (state.showAiWakeWordRouting) {
            AiWakeWordRouteControls(state, onAction)
        }
        if (state.showGeminiLiveImageDelay) {
            Text(
                text = stringResource(Res.string.dashboard_live_image_delay),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(Res.string.dashboard_live_image_delay_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.geminiLiveVideoUsesPhoneMic) {
                Text(
                    text = stringResource(Res.string.dashboard_live_image_video_phone_mic),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ConnectedChoiceRow {
                listOf(
                    2 to stringResource(Res.string.dashboard_live_image_every_turn),
                    3 to stringResource(
                        if (state.geminiLivePeriodicPhotos) Res.string.dashboard_live_image_periodic else Res.string.dashboard_live_image_video,
                    ),
                ).forEachIndexed { index, (seconds, label) ->
                    ConnectedChoiceButton(
                        selected = state.geminiLiveImageDelaySeconds == seconds ||
                            (seconds == 2 && state.geminiLiveImageDelaySeconds in listOf(5, 10, 15)),
                        onClick = {
                            onAction(GlassesDashboardAction.SetGeminiLiveImageDelay(seconds))
                        },
                        index = index,
                        count = 2,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("gemini_live_image_delay_$seconds"),
                    ) {
                        Text(label, textAlign = TextAlign.Center)
                    }
                }
            }
        }
        if (state.showExternalAutomationSetup) {
            OutlinedButton(
                onClick = { onAction(GlassesDashboardAction.OpenExternalImageAutomationDiagnostics) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(Res.string.dashboard_gemini_chatgpt_setup))
            }
        }
    }
}

@Composable
private fun AiWakeWordRouteControls(
    state: GlassesDashboardUiState,
    onAction: (GlassesDashboardAction) -> Unit,
) {
    var showHeyCyanImageWarning by remember { mutableStateOf(false) }

    if (showHeyCyanImageWarning) {
        AlertDialog(
            onDismissRequest = { showHeyCyanImageWarning = false },
            modifier = Modifier.testTag("ai_wake_word_image_warning"),
            icon = { WarningDialogIcon() },
            title = {
                Text(stringResource(Res.string.dashboard_ai_wake_word_image_warning_title))
            },
            text = {
                Text(stringResource(Res.string.dashboard_ai_wake_word_image_warning_body))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showHeyCyanImageWarning = false
                        onAction(
                            GlassesDashboardAction.SetAiWakeWordRoute(
                                AiWakeWordRoute.IMAGE_QUESTION,
                            ),
                        )
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("ai_wake_word_image_warning_confirm"),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(Res.string.dashboard_ai_wake_word_image_warning_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showHeyCyanImageWarning = false },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("ai_wake_word_image_warning_cancel"),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(Res.string.action_cancel))
                }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ai_wake_word_route_controls"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(Res.string.dashboard_ai_wake_word_route),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = stringResource(Res.string.dashboard_ai_wake_word_route_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ConnectedChoiceRow {
            ConnectedChoiceButton(
                selected = state.aiWakeWordRoute == AiWakeWordRoute.VOICE_QUESTION,
                index = 0,
                count = 2,
                onClick = {
                    onAction(GlassesDashboardAction.SetAiWakeWordRoute(AiWakeWordRoute.VOICE_QUESTION))
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag("ai_wake_word_route_voice_question"),
            ) {
                Text(stringResource(Res.string.dashboard_ai_wake_word_voice), textAlign = TextAlign.Center)
            }
            ConnectedChoiceButton(
                selected = state.aiWakeWordRoute == AiWakeWordRoute.IMAGE_QUESTION,
                index = 1,
                count = 2,
                onClick = {
                    if (
                        state.showHeyCyanControls &&
                        state.aiWakeWordRoute != AiWakeWordRoute.IMAGE_QUESTION
                    ) {
                        showHeyCyanImageWarning = true
                    } else {
                        onAction(
                            GlassesDashboardAction.SetAiWakeWordRoute(
                                AiWakeWordRoute.IMAGE_QUESTION,
                            ),
                        )
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag("ai_wake_word_route_image_question"),
            ) {
                Text(stringResource(Res.string.dashboard_ai_wake_word_image), textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun AssistantModeChip(
    label: String,
    mode: GlassesAssistantMode,
    selectedMode: GlassesAssistantMode,
    onAction: (GlassesDashboardAction) -> Unit,
    index: Int,
    modifier: Modifier,
) {
    ConnectedChoiceButton(
        selected = selectedMode == mode,
        onClick = { onAction(GlassesDashboardAction.SelectAssistantMode(mode)) },
        index = index,
        count = 2,
        modifier = modifier,
    ) {
        Text(label, textAlign = TextAlign.Center)
    }
}

@Composable
private fun MetaRaybanControls(
    state: MetaRaybanUiState,
    onAction: (GlassesDashboardAction) -> Unit,
) {
    val pairingIssue = resolveMetaPairingIssue(
        metaAiInstalled = state.metaAiInstalled,
        lastError = state.lastError,
        setupGuidance = state.setupGuidance,
        inviteMode = state.inviteMode,
        // Android reports registration through canUnregister; iOS through registrationPhase.
        registered = state.registrationPhase == MetaRegistrationPhase.REGISTERED || state.canUnregister,
    )
    var showPairingIssue by remember(state.lastError) { mutableStateOf(pairingIssue != null) }
    val uriHandler = LocalUriHandler.current
    if (pairingIssue != null && showPairingIssue) {
        MetaPairingIssueDialog(
            issue = pairingIssue,
            onAction = { action ->
                when (action) {
                    MetaPairingIssueAction.INSTALL_META_AI,
                    MetaPairingIssueAction.OPEN_META_AI -> onAction(GlassesDashboardAction.MetaOpenMetaAi)
                    // The pairing screen offers Meta AI's update page (it needs an Activity).
                    MetaPairingIssueAction.OPEN_PAIRING,
                    MetaPairingIssueAction.UPDATE_GLASSES -> onAction(GlassesDashboardAction.MetaOpenPairing)
                    // The invite form on the website (it used to open the pairing screen instead).
                    MetaPairingIssueAction.REQUEST_ACCESS -> runCatching { uriHandler.openUri(META_BETA_ACCESS_URL) }
                }
            },
            onSendLogs = { onAction(GlassesDashboardAction.MetaSendDiagnostics) },
            onDismiss = { showPairingIssue = false },
        )
    }

    Column(
        modifier = Modifier.testTag("meta_rayban_controls"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionTitle(stringResource(Res.string.meta_rayban_title), accented = true)
        Text(
            text = stringResource(
                Res.string.meta_rayban_device_summary,
                state.selectedDeviceName ?: stringResource(Res.string.meta_rayban_no_device),
                state.availableDeviceCount,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("meta_rayban_device_summary"),
        )
        state.setupGuidance?.takeIf { it.isNotBlank() }?.let { guidance ->
            Text(
                text = guidance,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("meta_rayban_setup_guidance"),
            )
        }
        if (state.showSetupChoice) {
            val uriHandler = LocalUriHandler.current
            MetaSetupChoiceSection(
                phase = state.registrationPhase,
                appIdConfigured = state.appIdConfigured,
                onRegister = { onAction(GlassesDashboardAction.MetaRegister) },
                onRequestAccess = { runCatching { uriHandler.openUri(META_BETA_ACCESS_URL) } },
            )
        } else {
            state.registrationPath.labelResource()?.let { MetaRegistrationPathText(it) }
        }
        // All pairing flows live in DeviceBindScreen (Scan → Pair Meta Glasses) → MetaPairingActivity.
        // Keep dashboard read-only: errors surface via the AlertDialog above (with Details → Send diagnostics).
        // Camera is consumed via Test image AI / Test voice in GlassesAssistantControls (capturePhotoOnce),
        // not via manual session/stream controls (stream is only for future Gemini Live, not yet implemented).
        Text(
            text = stringResource(Res.string.meta_rayban_registration_status, state.registrationLabel),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("meta_rayban_registration_status"),
        )
        state.photoToGalleryLabel?.takeIf { state.registrationPhase == MetaRegistrationPhase.REGISTERED }?.let { label ->
            ActionButton(
                label = label,
                onClick = { onAction(GlassesDashboardAction.MetaCapturePhoto) },
                modifier = Modifier.fillMaxWidth().testTag("meta_photo_to_gallery"),
            )
        }
        Text(
            text = stringResource(Res.string.dashboard_meta_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MeizuMyvuControls(
    state: MeizuMyvuUiState,
    onAction: (GlassesDashboardAction) -> Unit,
) {
    Column(
        modifier = Modifier.testTag("meizu_myvu_controls"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionTitle(stringResource(Res.string.dashboard_meizu_title), accented = true)
        Text(
            text = localizedConnectionLabel(state.connectionLabel),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = stringResource(Res.string.dashboard_protocol, state.protocolState) +
                state.deviceName?.let { "  ${stringResource(Res.string.dashboard_device, it)}" }.orEmpty(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        state.batteryPercent?.let { battery ->
            Text(stringResource(Res.string.dashboard_battery, battery), style = MaterialTheme.typography.bodySmall)
        }
        state.lastError?.takeIf { it.isNotBlank() }?.let { error ->
            Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        Text(
            stringResource(Res.string.dashboard_meizu_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ActionRow(
            primaryLabel = stringResource(Res.string.dashboard_connect),
            onPrimary = { onAction(GlassesDashboardAction.MeizuConnect) },
            primaryEnabled = state.canConnect,
            primaryStyle = ActionButtonStyle.Primary,
            secondaryLabel = stringResource(Res.string.dashboard_disconnect),
            onSecondary = { onAction(GlassesDashboardAction.MeizuDisconnect) },
            secondaryEnabled = state.canDisconnect,
            secondaryStyle = ActionButtonStyle.Destructive,
        )
        ActionRow(
            primaryLabel = stringResource(Res.string.dashboard_test_notification),
            onPrimary = { onAction(GlassesDashboardAction.MeizuSendTestNotification) },
            primaryEnabled = state.canSend,
            secondaryLabel = stringResource(Res.string.dashboard_show_text),
            onSecondary = { onAction(GlassesDashboardAction.MeizuShowTestTeleprompter) },
            secondaryEnabled = state.canSend,
        )
        ActionRow(
            primaryLabel = stringResource(Res.string.dashboard_sync_clock),
            onPrimary = { onAction(GlassesDashboardAction.MeizuSyncClock) },
            primaryEnabled = state.canSend,
            secondaryLabel = stringResource(Res.string.dashboard_comfort_brightness),
            onSecondary = { onAction(GlassesDashboardAction.MeizuSetComfortBrightness) },
            secondaryEnabled = state.canSend,
        )
        Text(
            stringResource(Res.string.dashboard_meizu_unsupported),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MemoMindControls(
    state: MemoMindUiState,
    onAction: (GlassesDashboardAction) -> Unit,
) {
    val panel: (MemoMindPanelCommand) -> Unit = { onAction(GlassesDashboardAction.MemoMindPanel(it)) }
    Column(
        modifier = Modifier.testTag("memomind_controls"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionTitle("MemoMind", accented = true)
        Text(
            text = localizedConnectionLabel(state.connectionLabel),
            style = MaterialTheme.typography.titleMedium,
        )
        listOfNotNull(
            state.deviceName?.let { stringResource(Res.string.dashboard_device, it) },
            state.detail,
        ).takeIf { it.isNotEmpty() }?.let { lines ->
            Text(
                text = lines.joinToString("  "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        state.batteryPercent?.let { battery ->
            Text(stringResource(Res.string.dashboard_battery, battery), style = MaterialTheme.typography.bodySmall)
        }
        state.microphoneLabel?.let { label ->
            Text(label, style = MaterialTheme.typography.bodySmall)
        }
        state.lastError?.takeIf { it.isNotBlank() }?.let { error ->
            Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        Text(
            state.labels.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ActionRow(
            primaryLabel = stringResource(Res.string.dashboard_connect),
            onPrimary = { panel(MemoMindPanelCommand.CONNECT) },
            primaryEnabled = state.canConnect,
            primaryStyle = ActionButtonStyle.Primary,
            secondaryLabel = stringResource(Res.string.dashboard_disconnect),
            onSecondary = { panel(MemoMindPanelCommand.DISCONNECT) },
            secondaryEnabled = state.canDisconnect,
            secondaryStyle = ActionButtonStyle.Destructive,
        )
        ActionRow(
            primaryLabel = stringResource(Res.string.dashboard_test_notification),
            onPrimary = { panel(MemoMindPanelCommand.SEND_TEST_NOTIFICATION) },
            primaryEnabled = state.canSend,
            secondaryLabel = stringResource(Res.string.dashboard_show_text),
            onSecondary = { panel(MemoMindPanelCommand.SHOW_TEST_TEXT) },
            secondaryEnabled = state.canSend,
        )
        ActionRow(
            primaryLabel = state.labels.clearDisplay,
            onPrimary = { panel(MemoMindPanelCommand.CLEAR_DISPLAY) },
            primaryEnabled = state.canSend,
            secondaryLabel = stringResource(Res.string.dashboard_comfort_brightness),
            onSecondary = { panel(MemoMindPanelCommand.COMFORT_BRIGHTNESS) },
            secondaryEnabled = state.canSend,
        )
        ActionRow(
            primaryLabel = state.labels.testMicrophone,
            onPrimary = { panel(MemoMindPanelCommand.TEST_MICROPHONE) },
            primaryEnabled = state.canSend,
            secondaryLabel = if (state.forwardingNotifications) {
                state.labels.forwardNotificationsOn
            } else {
                state.labels.forwardNotificationsOff
            },
            onSecondary = { panel(MemoMindPanelCommand.TOGGLE_NOTIFICATION_FORWARDING) },
            secondaryEnabled = state.canSend,
            secondaryStyle = if (state.forwardingNotifications) ActionButtonStyle.Primary else ActionButtonStyle.Neutral,
        )
        state.labels.webPlugins?.let { label ->
            ActionButton(
                label = label,
                onClick = { panel(MemoMindPanelCommand.OPEN_WEB_PLUGINS) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun MentraDisplayControls(
    state: MentraDisplayUiState,
    onAction: (GlassesDashboardAction) -> Unit,
) {
    val panel: (MentraDisplayPanelCommand) -> Unit = { onAction(GlassesDashboardAction.MentraDisplayPanel(it)) }
    Column(
        modifier = Modifier.testTag("mentra_display_controls"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionTitle(state.title, accented = true)
        Text(
            state.labels.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ActionRow(
            primaryLabel = state.labels.showTestText,
            onPrimary = { panel(MentraDisplayPanelCommand.SHOW_TEST_TEXT) },
            primaryEnabled = state.canSend,
            secondaryLabel = state.labels.clearDisplay,
            onSecondary = { panel(MentraDisplayPanelCommand.CLEAR_DISPLAY) },
            secondaryEnabled = state.canSend,
        )
        // Blank on iOS, which keeps other apps' notifications from apps.
        if (state.labels.forwardNotificationsOff.isNotBlank()) ActionButton(
            label = if (state.forwardingNotifications) state.labels.forwardNotificationsOn else state.labels.forwardNotificationsOff,
            onClick = { panel(MentraDisplayPanelCommand.TOGGLE_NOTIFICATION_FORWARDING) },
            enabled = state.canSend,
            style = if (state.forwardingNotifications) ActionButtonStyle.Primary else ActionButtonStyle.Neutral,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun AdvancedControls(
    state: GlassesDashboardUiState,
    onAction: (GlassesDashboardAction) -> Unit,
    onRequestOtaFirmware: () -> Unit,
) {
    var pendingDetailedQuality by remember { mutableStateOf<Int?>(null) }
    var developerToolsExpanded by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        if (state.showHeyCyanControls || state.showEyevueControls || state.showTuneBudsControls) {
            MediaControls(state, onAction)
        }
        if (state.showAdvancedDeviceInfo) {
            Column(
                modifier = Modifier.testTag("advanced_device_info"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SectionTitle(stringResource(Res.string.dashboard_device_info))
                state.deviceInfoLabel?.let { info ->
                    Text(
                        text = info,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ActionRow(
                    primaryLabel = stringResource(Res.string.dashboard_battery_action),
                    onPrimary = { onAction(GlassesDashboardAction.RequestBattery) },
                    secondaryLabel = stringResource(Res.string.dashboard_version),
                    onSecondary = { onAction(GlassesDashboardAction.RequestVersion) },
                )
                if (!state.showSyncTime) {
                    if (state.showAdvancedDeviceVolume) {
                        ActionButton(
                            label = stringResource(Res.string.dashboard_volume),
                            onClick = { onAction(GlassesDashboardAction.RequestVolume) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else if (state.showAdvancedDeviceVolume) {
                    ActionRow(
                        primaryLabel = stringResource(Res.string.dashboard_sync_time),
                        onPrimary = { onAction(GlassesDashboardAction.SyncTime) },
                        secondaryLabel = stringResource(Res.string.dashboard_volume),
                        onSecondary = { onAction(GlassesDashboardAction.RequestVolume) },
                    )
                } else {
                    ActionButton(
                        label = stringResource(Res.string.dashboard_sync_time),
                        onClick = { onAction(GlassesDashboardAction.SyncTime) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (state.showSdkFirmwareUpdate) {
                    ActionButton(
                        label = stringResource(Res.string.mentra_ota_open_button),
                        onClick = { onAction(GlassesDashboardAction.OpenSdkFirmwareUpdate) },
                        modifier = Modifier.fillMaxWidth().testTag("advanced_sdk_firmware_update"),
                    )
                }
            }
        }
        if (state.showAdvancedImageQuality) {
            HorizontalDivider()
            Column(
                modifier = Modifier.testTag("advanced_image_quality"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SectionTitle(stringResource(Res.string.dashboard_image_quality))
                val thumbnailQualityLabel = stringResource(
                    when (state.imageThumbnailQualitySdkValue) {
                        0 -> Res.string.dashboard_quality_instant
                        1 -> Res.string.dashboard_quality_quick
                        2 -> Res.string.dashboard_quality_smooth
                        3 -> Res.string.dashboard_quality_fine
                        4 -> Res.string.dashboard_quality_clearer
                        else -> Res.string.dashboard_quality_detailed
                    },
                )
                Text(
                    text = stringResource(Res.string.dashboard_thumbnail_quality, thumbnailQualityLabel),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.showTuneBudsControls) {
                    // TuneBuds: only 2 real modes - BLE one-size (0..4) vs WiFi high (5)
                    ConnectedChoiceRow {
                        val fastSelected = state.imageThumbnailQualitySdkValue != 5
                        ConnectedChoiceButton(
                            selected = fastSelected,
                            onClick = {
                                onAction(GlassesDashboardAction.SelectImageThumbnailQuality(4))
                            },
                            index = 0,
                            count = 2,
                            modifier = Modifier.weight(1f).testTag("ai_image_thumbnail_quality_4"),
                        ) {
                            Text(stringResource(Res.string.dashboard_quality_clearer) + " (BLE)", textAlign = TextAlign.Center)
                        }
                        ConnectedChoiceButton(
                            selected = !fastSelected,
                            onClick = { pendingDetailedQuality = 5 },
                            index = 1,
                            count = 2,
                            modifier = Modifier.weight(1f).testTag("ai_image_thumbnail_quality_5"),
                        ) {
                            Text(stringResource(Res.string.dashboard_quality_detailed) + " (WiFi)", textAlign = TextAlign.Center)
                        }
                    }
                } else {
                    listOf(
                        stringResource(Res.string.dashboard_quality_instant),
                        stringResource(Res.string.dashboard_quality_quick),
                        stringResource(Res.string.dashboard_quality_smooth),
                        stringResource(Res.string.dashboard_quality_fine),
                        stringResource(Res.string.dashboard_quality_clearer),
                        stringResource(Res.string.dashboard_quality_detailed),
                    )
                        .chunked(3)
                        .forEachIndexed { rowIndex, labels ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                labels.forEachIndexed { columnIndex, label ->
                                    val sdkValue = rowIndex * 3 + columnIndex
                                    FilterChip(
                                        selected = state.imageThumbnailQualitySdkValue == sdkValue,
                                        onClick = {
                                            if (sdkValue == 5) {
                                                pendingDetailedQuality = sdkValue
                                            } else {
                                                onAction(GlassesDashboardAction.SelectImageThumbnailQuality(sdkValue))
                                            }
                                        },
                                        label = { Text(label) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("ai_image_thumbnail_quality_$sdkValue"),
                                    )
                                }
                            }
                        }
                }
            }
        }
        pendingDetailedQuality?.let { sdkValue ->
            AlertDialog(
                onDismissRequest = { pendingDetailedQuality = null },
                icon = { WarningDialogIcon() },
                title = { Text(stringResource(Res.string.dashboard_quality_detailed_warning_title)) },
                text = {
                    Text(
                        stringResource(
                            if (state.showEyevueControls) {
                                Res.string.dashboard_quality_detailed_warning_body_eyevue
                            } else {
                                Res.string.dashboard_quality_detailed_warning_body
                            },
                        ),
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val value = pendingDetailedQuality
                            pendingDetailedQuality = null
                            if (value != null) onAction(GlassesDashboardAction.SelectImageThumbnailQuality(value))
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                        shapes = ButtonDefaults.shapes(),
                    ) { Text(stringResource(Res.string.dashboard_quality_detailed_warning_continue)) }
                },
                dismissButton = {
                    TextButton(
                        onClick = { pendingDetailedQuality = null },
                        modifier = Modifier.heightIn(min = 48.dp),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text(stringResource(Res.string.dashboard_quality_detailed_warning_cancel))
                    }
                },
            )
        }
        if (state.showAdvancedDeveloperTools) {
            HorizontalDivider()
            Column(
                modifier = Modifier.testTag("advanced_developer_tools"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Collapsed by default: these buttons are for debugging the vendor SDK.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable { developerToolsExpanded = !developerToolsExpanded }
                        .testTag("advanced_developer_tools_toggle"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) { SectionTitle(stringResource(Res.string.dashboard_developer_tools)) }
                    Icon(
                        imageVector = Icons.Outlined.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.rotate(if (developerToolsExpanded) 180f else 0f),
                    )
                }
                if (developerToolsExpanded) TextButton(
                    onClick = { onAction(GlassesDashboardAction.AddDeviceListener) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(Res.string.dashboard_register_listener)) }
                if (developerToolsExpanded) TextButton(
                    onClick = { onAction(GlassesDashboardAction.StartClassicBluetoothScan) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(Res.string.dashboard_classic_scan)) }
                if (developerToolsExpanded) TextButton(
                    onClick = { onAction(GlassesDashboardAction.DumpOtaInfo) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(Res.string.dashboard_dump_ota)) }
                if (developerToolsExpanded && state.showPullOtaTest) TextButton(
                    onClick = { onAction(GlassesDashboardAction.TestPullOta) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(Res.string.dashboard_test_pull_ota)) }
            }
        }
        val familyOta = state.familyOta
        if (state.showAdvancedOta && familyOta != null) {
            HorizontalDivider()
            FamilyOtaSection(
                ota = familyOta,
                onCommand = { command -> onAction(GlassesDashboardAction.FamilyFirmware(command)) },
                onCancel = { onAction(GlassesDashboardAction.CancelOta) },
            )
        } else if (state.showAdvancedOta) {
            HorizontalDivider()
            Column(
                modifier = Modifier.testTag("advanced_ota"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SectionTitle(stringResource(Res.string.dashboard_ota_update))
                Text(
                    text = stringResource(Res.string.dashboard_ota_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OtaProgressSection(state.ota)
                ActionRow(
                    primaryLabel = stringResource(Res.string.dashboard_choose_ota_files),
                    onPrimary = onRequestOtaFirmware,
                    primaryStyle = ActionButtonStyle.Primary,
                    secondaryLabel = stringResource(Res.string.action_cancel),
                    onSecondary = { onAction(GlassesDashboardAction.CancelOta) },
                    secondaryStyle = ActionButtonStyle.Destructive,
                    primaryEnabled = state.ota.canStart,
                    secondaryEnabled = state.ota.canCancel,
                )
            }
        }
    }
}

@Composable
private fun OtaFirmwareSourcePickerDialog(
    riskAcknowledged: Boolean,
    onRiskAcknowledgedChange: (Boolean) -> Unit,
    onDismissRequest: () -> Unit,
    onSelected: (OtaFirmwareSource, OtaChips) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = Modifier.testTag("ota_firmware_source_picker"),
        icon = { WarningDialogIcon() },
        title = { Text(stringResource(Res.string.dashboard_ota_choose_source)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(Res.string.dashboard_ota_source_body_one))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = riskAcknowledged,
                        onCheckedChange = onRiskAcknowledgedChange,
                        modifier = Modifier.testTag("ota_firmware_risk_acknowledgement"),
                    )
                    Text(stringResource(Res.string.dashboard_ota_acknowledge))
                }
                OtaFirmwareSource.offered.forEach { source ->
                    if (source == OtaFirmwareSource.PERSONAL_FILE) {
                        OtaChips.entries.forEach { chips ->
                            OtaChoiceButton(
                                label = localizedOtaChipsLabel(chips),
                                description = localizedOtaChipsDescription(chips),
                                enabled = riskAcknowledged,
                                tag = "ota_firmware_chips_${chips.name.lowercase()}",
                                onClick = { onSelected(source, chips) },
                            )
                        }
                    } else {
                        OtaChoiceButton(
                            label = localizedOtaSourceLabel(source),
                            description = localizedOtaSourceDescription(source),
                            enabled = riskAcknowledged,
                            tag = "ota_firmware_source_${source.name.lowercase()}",
                            onClick = { onSelected(source, OtaChips.BOTH) },
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(
                onClick = onDismissRequest,
                modifier = Modifier.heightIn(min = 48.dp),
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(Res.string.action_cancel)) }
        },
    )
}

@Composable
private fun OtaChoiceButton(label: String, description: String, enabled: Boolean, tag: String, onClick: () -> Unit) {
    OutlinedButton(
        enabled = enabled,
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).testTag(tag),
        shapes = ButtonDefaults.shapes(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Text(description, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun FirmwarePatchRequestDialog(
    request: FirmwarePatchRequestUiState,
    onDismissRequest: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var contactEmail by remember(
        request.source,
        request.target,
        request.targetHardwareVersion,
        request.targetFirmwareVersion,
        request.suggestedContactEmail,
    ) { mutableStateOf(request.suggestedContactEmail) }
    val validEmail = isValidContactEmail(contactEmail)

    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = Modifier.testTag("firmware_patch_request_dialog"),
        icon = { WarningDialogIcon() },
        title = { Text(stringResource(Res.string.dashboard_request_patch)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(Res.string.dashboard_patch_body_one))
                Text(stringResource(Res.string.dashboard_patch_body_two))
                Text(
                    stringResource(
                        Res.string.dashboard_requested,
                        localizedOtaTargetLabel(request.target),
                        request.targetHardwareVersion,
                        request.targetFirmwareVersion,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = contactEmail,
                    onValueChange = { contactEmail = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("firmware_patch_request_email"),
                    label = { Text(stringResource(Res.string.dashboard_contact_email)) },
                    singleLine = true,
                    enabled = !request.isSubmitting,
                    isError = contactEmail.isNotBlank() && !validEmail,
                    supportingText = {
                        Text(
                            if (contactEmail.isNotBlank() && !validEmail) {
                                stringResource(Res.string.dashboard_valid_email)
                            } else {
                                stringResource(Res.string.dashboard_email_supporting)
                            },
                        )
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                )
                request.submissionError?.let { error ->
                    Text(
                        error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = validEmail && !request.isSubmitting,
                onClick = { onSubmit(contactEmail.trim()) },
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("firmware_patch_request_send"),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(
                    if (request.isSubmitting) {
                        stringResource(Res.string.dashboard_sending)
                    } else {
                        stringResource(Res.string.dashboard_send_request)
                    },
                )
            }
        },
        dismissButton = {
            TextButton(
                enabled = !request.isSubmitting,
                onClick = onDismissRequest,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("firmware_patch_request_cancel"),
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(Res.string.action_cancel)) }
        },
    )
}

private fun isValidContactEmail(value: String): Boolean =
    value.trim().matches(Regex("[^\\s@]+@[^\\s@]+\\.[^\\s@]+"))

internal enum class ActionButtonStyle {
    Neutral,
    Primary,
    Destructive,
}

@Composable
internal fun ActionButton(
    label: String,
    onClick: () -> Unit,
    style: ActionButtonStyle = ActionButtonStyle.Neutral,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    interactionSource: MutableInteractionSource? = null,
) {
    val content: @Composable () -> Unit = {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    when (style) {
        ActionButtonStyle.Primary -> Button(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier.heightIn(min = 48.dp),
            interactionSource = interactionSource,
            shapes = ButtonDefaults.shapes(),
        ) {
            content()
        }

        ActionButtonStyle.Neutral -> OutlinedButton(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier.heightIn(min = 48.dp),
            interactionSource = interactionSource,
            shapes = ButtonDefaults.shapes(),
        ) {
            content()
        }

        ActionButtonStyle.Destructive -> OutlinedButton(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier.heightIn(min = 48.dp),
            interactionSource = interactionSource,
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = MaterialTheme.colorScheme.error,
                disabledContentColor = MaterialTheme.colorScheme.error.copy(alpha = 0.38f),
            ),
            border = BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.error.copy(alpha = if (enabled) 1f else 0.38f),
            ),
            shapes = ButtonDefaults.shapes(),
        ) {
            content()
        }
    }
}

@Composable
internal fun ActionRow(
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String,
    onSecondary: () -> Unit,
    primaryEnabled: Boolean = true,
    secondaryEnabled: Boolean = true,
    primaryStyle: ActionButtonStyle = ActionButtonStyle.Neutral,
    secondaryStyle: ActionButtonStyle = ActionButtonStyle.Neutral,
    primaryIcon: ImageVector? = null,
    secondaryIcon: ImageVector? = null,
) {
    // Material 3 Expressive button group: the pressed button widens and its neighbour yields.
    // Reduced motion keeps both widths still.
    val primaryInteraction = remember { MutableInteractionSource() }
    val secondaryInteraction = remember { MutableInteractionSource() }
    ButtonGroup(
        overflowIndicator = {},
        modifier = Modifier.fillMaxWidth(),
        expandedRatio = if (LocalReducedMotion.current) 0f else ButtonGroupDefaults.ExpandedRatio,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        customItem(
            buttonGroupContent = {
                ActionButton(
                    label = primaryLabel,
                    onClick = onPrimary,
                    enabled = primaryEnabled,
                    modifier = Modifier.weight(1f).animateWidth(primaryInteraction),
                    style = primaryStyle,
                    icon = primaryIcon,
                    interactionSource = primaryInteraction,
                )
            },
            menuContent = {},
        )
        customItem(
            buttonGroupContent = {
                ActionButton(
                    label = secondaryLabel,
                    onClick = onSecondary,
                    enabled = secondaryEnabled,
                    modifier = Modifier.weight(1f).animateWidth(secondaryInteraction),
                    style = secondaryStyle,
                    icon = secondaryIcon,
                    interactionSource = secondaryInteraction,
                )
            },
            menuContent = {},
        )
    }
}

@Composable
internal fun SectionTitle(text: String, accented: Boolean = false) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        color = if (accented) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun StatusPill(text: String, tertiary: Boolean = false) {
    Surface(
        color = if (tertiary) {
            MaterialTheme.colorScheme.tertiary
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
        contentColor = if (tertiary) {
            MaterialTheme.colorScheme.onTertiary
        } else {
            MaterialTheme.colorScheme.onPrimaryContainer
        },
        shape = MaterialTheme.shapes.large,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
internal fun WarningDialogIcon() {
    Surface(
        modifier = Modifier.size(48.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.large,
    ) {
        // Solid warning triangle with the "!" cut out, a ripple, a short shake and hazard tape.
        AsciiAnimation(DangerScene, Modifier.width(104.dp).padding(8.dp), ground = AsciiGround.ErrorContainer)
    }
}

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun OtaProgressSection(ota: OtaSectionUiState) {
    if (ota.stateLabel == "Idle") return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(Res.string.dashboard_status, ota.stateLabel),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            if (ota.stateLabel == "Complete") {
                Text(
                    text = stringResource(Res.string.dashboard_ota_done),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        CyanBridgeTransferProgress(progress = ota.progress?.let { it.coerceIn(0, 100) / 100f })
        if (ota.detail.isNotBlank()) {
            Text(
                text = ota.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Why Android asks for "Nearby devices" (Location on older versions) before a glasses Wi-Fi [feature]. */
@Composable
fun TransportPermissionDialog(feature: String?, onGrant: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.WarningAmber, contentDescription = null) },
        title = { Text(stringResource(Res.string.dashboard_transport_permission_title)) },
        text = {
            Text(
                stringResource(
                    Res.string.dashboard_transport_permission_body,
                    feature ?: stringResource(Res.string.dashboard_transport_permission_feature_default),
                ),
            )
        },
        confirmButton = {
            Button(
                onClick = onGrant,
                modifier = Modifier.heightIn(min = 48.dp).testTag("transport_permission_confirm"),
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(Res.string.dashboard_transport_permission_confirm)) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp).testTag("transport_permission_dismiss"),
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(Res.string.action_cancel)) }
        },
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    )
}
