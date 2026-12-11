package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.plugins.settings.KeepRunningRow
import androidx.compose.material3.ButtonDefaults
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import com.fersaiyan.cyanbridge.ui.nav.NavScreen
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import android.os.Build
import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.ai.questions.SpokenSystemTurnPrimer
import com.fersaiyan.cyanbridge.devices.metarayban.MetaDatPermissions
import com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidModelDownload
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidModelOption
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettingsViewModel
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs
import com.fersaiyan.cyanbridge.shared.prefs.store
import com.fersaiyan.cyanbridge.ui.NativePluginShortcutPreference
import com.fersaiyan.cyanbridge.ui.ensureNotificationPermission
import com.fersaiyan.cyanbridge.ui.hasBluetooth
import com.fersaiyan.cyanbridge.ui.hasNotificationPermission
import com.fersaiyan.cyanbridge.ui.hasWifiP2pPermission
import com.fersaiyan.cyanbridge.ui.requestBluetoothPermission
import com.fersaiyan.cyanbridge.ui.requestWifiP2pPermission
import com.hjq.permissions.OnPermissionCallback
import com.hjq.permissions.XXPermissions

class WalkingAidSettingsDestination : NavScreen() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            WalkingAidSettingsScreen(
                onBack = ::finish,
                onStartService = {
                    startWithPermissions()
                    SpokenSystemTurnPrimer.onSetupMaybeChanged(this, "Walking Aid settings")
                },
                onStopService = {
                    WalkingAidService.stop(this)
                    SpokenSystemTurnPrimer.onSetupMaybeChanged(this, "Walking Aid settings")
                },
            )
        }
    }

    private fun startWithPermissions() {
        if (!hasBluetooth(this)) {
            requestTransportPermission(wifi = false)
            return
        }
        if (WalkingAidPreferences.getVideoMode(this) in setOf(
                WalkingAidVideoMode.EYEVUE_VIDEO,
                WalkingAidVideoMode.HEYCYAN_VIDEO,
                WalkingAidVideoMode.MENTRA_VIDEO,
                WalkingAidVideoMode.TUNEBUDS_VIDEO,
            ) && !hasWifiP2pPermission(this)
        ) {
            requestTransportPermission(wifi = true)
            return
        }
        if (!hasNotificationPermission(this)) {
            WalkingAidPreferences.setEnabled(this, false)
            ensureNotificationPermission(activity, "Walking Aid") { startWithPermissions() }
            return
        }
        if (WalkingAidPreferences.isGoalQuestionEnabled(this) && !WalkingAidRideAccess.askedAtStart && !WalkingAidRideAccess.granted(this)) {
            // Ride help reads the Uber/99 notification for the plate, car and colour: ask once per app run.
            WalkingAidPreferences.setEnabled(this, false)
            WalkingAidRideAccess.askAtStart(activity) { startWithPermissions() }
            return
        }
        if (DeviceProfileStore.isMetaSelected(this)) {
            val manager = MetaRaybanManager.getInstance(this)
            if (MetaDatPermissions.missing(this).isNotEmpty() || !manager.isCameraReady() || !manager.cameraPermissionGranted.value) {
                WalkingAidPreferences.setEnabled(this, false)
                ExpressiveDialogs.alert(
                    activity = activity,
                    title = getString(R.string.walking_aid_meta_setup_title),
                    message = getString(R.string.walking_aid_meta_setup_message),
                    confirm = ExpressiveDialogs.Action(getString(R.string.walking_aid_open_meta_setup)) { startActivity(AppRoute.META_PAIRING.intent(this)) },
                    dismiss = ExpressiveDialogs.Action(getString(android.R.string.cancel)),
                )
                return
            }
        }
        WalkingAidService.start(this)
    }

    private fun requestTransportPermission(wifi: Boolean) {
        WalkingAidPreferences.setEnabled(this, false)
        ExpressiveDialogs.alert(
            activity = activity,
            title = getString(if (wifi) R.string.walking_aid_wifi_permission_title else R.string.walking_aid_bluetooth_permission_title),
            message = getString(if (wifi) R.string.walking_aid_wifi_permission_message else R.string.walking_aid_bluetooth_permission_message),
            dismiss = ExpressiveDialogs.Action(getString(android.R.string.cancel)),
            confirm = ExpressiveDialogs.Action(getString(R.string.walking_aid_grant_permission)) {
                val callback = object : OnPermissionCallback {
                    override fun onGranted(permissions: MutableList<String>, all: Boolean) {
                        if (all) startWithPermissions() else onDenied(permissions, false)
                    }
                    override fun onDenied(permissions: MutableList<String>, never: Boolean) {
                        ExpressiveDialogs.alert(
                            activity = activity,
                            title = getString(R.string.walking_aid_permission_required),
                            message = getString(R.string.walking_aid_permission_required_message),
                            confirm = ExpressiveDialogs.Action(getString(if (never) R.string.walking_aid_open_app_settings else R.string.walking_aid_try_again)) {
                                if (never) XXPermissions.startPermissionActivity(this@WalkingAidSettingsDestination, permissions)
                                else requestTransportPermission(wifi)
                            },
                            dismiss = ExpressiveDialogs.Action(getString(android.R.string.cancel)),
                        )
                    }
                }
                if (wifi) requestWifiP2pPermission(activity, callback) else requestBluetoothPermission(activity, callback)
            },
        )
    }
}

/** The screen's ViewModel, kept by the hosting Activity (or navigation entry) across recreation. */
@Composable
internal fun walkingAidSettingsViewModel(): WalkingAidSettingsViewModel {
    val context = LocalContext.current.applicationContext
    return viewModel {
        WalkingAidSettingsViewModel(
            store = PluginPrefs.WalkingAid.store(context),
            catalog = PluginPrefs.Community.store(context),
            platform = AndroidWalkingAidSettingsPlatform(context),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WalkingAidSettingsScreen(
    onBack: () -> Unit,
    onStartService: () -> Unit,
    onStopService: () -> Unit,
    viewModel: WalkingAidSettingsViewModel = walkingAidSettingsViewModel(),
) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()
    val vm = viewModel
    val hasCamera = vm.hasCamera
    val cameraUnavailableReason = vm.cameraUnavailableReason
    val enabled = vm.enabled
    val running = vm.running
    val videoMode = vm.videoMode
    val aidMode = vm.aidMode
    val selectedDevice = DeviceProfileStore.selectedClass(context)
    val serviceFailure by WalkingAidService.lastFailure.collectAsState()
    serviceFailure?.let { message ->
        AlertDialog(
            onDismissRequest = WalkingAidService::dismissFailure,
            title = { Text(stringResource(R.string.walking_aid_stopped)) },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = WalkingAidService::dismissFailure, shapes = ButtonDefaults.shapes()) { Text(stringResource(android.R.string.ok)) } },
        )
    }
    LaunchedEffect(Unit) { vm.followService() }
    val focusDescriptionText = vm.focusDescriptionText
    val savedFocusOriginal = vm.savedFocusOriginal
    val focusTranslationSource = vm.focusTranslationSource

    val intervalOptions = listOf(2, 3, 5, 10, 15, 30)

    // Turning Walking Aid on before its object detector is on the phone downloads it (no extra tap) and starts
    // Walking Aid when it is ready, while this screen is open.
    val detectorDownload by WalkingAidDetectorDownload.state.collectAsState()
    var startWhenReady by rememberSaveable { mutableStateOf(false) }
    val detectorInstalled = remember(detectorDownload) { WalkingAidModelInstaller.activeDetector(context) != null }
    LaunchedEffect(startWhenReady, detectorDownload) {
        if (!startWhenReady) return@LaunchedEffect
        when (detectorDownload) {
            WalkingAidDetectorDownload.State.Ready -> {
                startWhenReady = false
                vm.onEnabledChange(true, onStartService, onStopService)
            }
            is WalkingAidDetectorDownload.State.Failed -> startWhenReady = false
            else -> Unit
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.walking_aid_settings)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.compose_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(16.dp)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!hasCamera && cameraUnavailableReason != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
                    ),
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = stringResource(R.string.compose_camera_warning),
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Column {
                            Text(
                                text = stringResource(R.string.compose_camera_hardware_required),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            Text(
                                text = stringResource(R.string.compose_walking_camera_description, cameraUnavailableReason),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }
            }

            WalkingAidDetectorStatusCard(detectorDownload, detectorInstalled, startWhenReady)

            // Section: General
            SectionTitle(stringResource(R.string.walking_aid_general))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    // Enable switch
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.compose_walking_enabled), modifier = Modifier.weight(1f))
                        Switch(
                            enabled = hasCamera,
                            checked = (enabled || startWhenReady) && hasCamera,
                            onCheckedChange = { on ->
                                if (on && !detectorInstalled) {
                                    WalkingAidDetectorDownload.start(context)
                                    startWhenReady = true
                                } else {
                                    if (!on) startWhenReady = false
                                    vm.onEnabledChange(on, onStartService, onStopService)
                                }
                            },
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    KeepRunningRow(NativePluginIds.WALKING_AID, R.string.plugin_voice_name_walk) { WalkingAidService.stop(it) }

                    Spacer(modifier = Modifier.height(12.dp))

                    Text(stringResource(R.string.walking_aid_mode_title), fontWeight = FontWeight.Medium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WalkingAidMode.entries.forEach { mode ->
                            FilterChip(
                                selected = aidMode == mode,
                                enabled = !enabled && !running,
                                onClick = { vm.onAidModeSelected(mode) },
                                label = { Text(stringResource(if (mode == WalkingAidMode.EXPLORE)
                                    R.string.walking_aid_mode_explore else R.string.walking_aid_mode_walking)) },
                            )
                        }
                    }
                    Text(
                        stringResource(if (aidMode == WalkingAidMode.EXPLORE)
                            R.string.walking_aid_mode_explore_description else R.string.walking_aid_mode_walking_description),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    WalkingAidVideoSourceButtons(
                        selected = videoMode,
                        deviceClass = selectedDevice,
                        sdk = Build.VERSION.SDK_INT,
                        enabled = !enabled && !running,
                        onSelected = vm::onVideoModeSelected,
                    )
                    Text(
                        stringResource(R.string.walking_aid_video_source_help),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    // Capture interval
                    Text(
                        stringResource(R.string.walking_aid_capture_interval),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        intervalOptions.forEach { option ->
                            FilterChip(
                                selected = vm.captureInterval == option,
                                enabled = videoMode == WalkingAidVideoMode.PERIODIC_PHOTOS,
                                onClick = { vm.onCaptureIntervalSelected(option) },
                                label = { Text(stringResource(R.string.compose_walking_seconds, option)) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                    selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            )
                        }
                    }

                    // The latency test, the quality-level benchmark and the thumbnail quality are developer tools: hidden
                    // from the settings (owner, 2026-12-11); their code and preferences stay.
                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        stringResource(R.string.compose_walking_photo_settle_delay, vm.settleDelayMs),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        stringResource(R.string.compose_walking_photo_settle_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Slider(
                        value = vm.settleDelayMs.toFloat(),
                        onValueChange = { vm.onSettleDelayChange(it.toInt()) },
                        valueRange = 0f..500f,
                        steps = 9,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            SectionTitle(stringResource(R.string.compose_glasses_tab))
            NativePluginShortcutPreference(
                pluginId = NativePluginIds.WALKING_AID,
                pluginTitle = stringResource(R.string.walking_aid_title),
            )

            // Section: Image Recognition
            SectionTitle(stringResource(R.string.walking_aid_image_recognition))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    // Detection runs on the phone only (owner, 2026-12-03): no cloud scene descriptions.
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        stringResource(R.string.compose_walking_detection_model),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    // The YOLOX walking detector (default since 2026-12-04). Installs that only have YOLO11n keep
                    // using it and see it listed below until they download YOLOX. YOLO-World is no longer offered.
                    Spacer(modifier = Modifier.height(8.dp))
                    WalkingAidModelDownloadCard(vm, WalkingAidModelCatalog.defaultDetector, detectorDownload)
                    val legacy = WalkingAidModelCatalog.legacyDetector
                    if (WalkingAidModelInstaller.activeDetector(LocalContext.current)?.id == legacy.id) {
                        Spacer(modifier = Modifier.height(8.dp))
                        WalkingAidModelDownloadCard(vm, legacy)
                    }
                    WalkingAidDetectorUpgradeDialog(vm)
                    Spacer(modifier = Modifier.height(12.dp))
                    WalkingAidProcessorChoice(detectorDownload)

                    if (aidMode == WalkingAidMode.EXPLORE) return@Column

                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        stringResource(R.string.compose_walking_attention),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    TextField(
                        value = focusDescriptionText,
                        onValueChange = vm::onFocusTextChange,
                        placeholder = { Text(stringResource(R.string.compose_walking_attention_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        maxLines = 4,
                        supportingText = {
                            val understood = WalkingAidFocusMapper.resolve(vm.understoodFocusText)
                            Text(
                                if (vm.focusUnsaved) {
                                    stringResource(R.string.compose_walking_attention_unsaved)
                                } else if (understood.isEmpty()) {
                                    stringResource(R.string.compose_walking_attention_support)
                                } else {
                                    stringResource(
                                        R.string.compose_walking_attention_summary,
                                        WalkingAidFocusMapper.friendlySummary(understood),
                                    )
                                }
                            )
                        },
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.compose_walking_translation_source),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = focusTranslationSource == "local",
                            onClick = { vm.onFocusTranslationSourceSelected("local") },
                            label = { Text(stringResource(R.string.compose_walking_translation_local)) },
                        )
                        FilterChip(
                            selected = focusTranslationSource == "cloud",
                            onClick = { vm.onFocusTranslationSourceSelected("cloud") },
                            label = { Text(stringResource(R.string.compose_walking_translation_cloud)) },
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        enabled = !vm.isTranslatingFocus,
                        onClick = vm::onTranslateAndSaveFocus,
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        if (vm.isTranslatingFocus) {
                            CircularProgressIndicator(
                                modifier = Modifier.width(18.dp).height(18.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(stringResource(R.string.compose_walking_translate_save))
                    }
                    vm.focusTranslationError?.let { error ->
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            stringResource(R.string.compose_walking_translation_failed, error),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (savedFocusOriginal.isNotBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.compose_walking_original_input, savedFocusOriginal),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            stringResource(R.string.compose_walking_model_input, vm.savedModelFocusText),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }

            // Section: Depth Estimation
            if (aidMode == WalkingAidMode.WALKING) SectionTitle(stringResource(R.string.walking_aid_depth_estimation))
            if (aidMode == WalkingAidMode.WALKING) Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.compose_walking_depth_enabled), modifier = Modifier.weight(1f))
                        Switch(
                            checked = vm.depthEnabled,
                            onCheckedChange = vm::onDepthEnabledChange,
                        )
                    }

                    // Depth runs on the phone only (owner, 2026-12-03): no cloud depth.
                    if (vm.depthEnabled) {
                        Spacer(modifier = Modifier.height(12.dp))
                        WalkingAidModelDownloadCard(vm, WalkingAidModelCatalog.depth)
                    }
                }
            }

            // Section: Output
            SectionTitle(stringResource(R.string.walking_aid_output))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.walking_aid_tts_enabled), modifier = Modifier.weight(1f))
                        Switch(
                            checked = vm.ttsEnabled,
                            onCheckedChange = vm::onTtsEnabledChange,
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    val speechRateLabel = stringResource(R.string.walking_aid_speech_rate)
                    val speechRateValue = stringResource(R.string.walking_aid_speech_rate_value, vm.speechRate)
                    Text(speechRateLabel)
                    Text(speechRateValue)
                    Slider(
                        modifier = Modifier.semantics {
                            contentDescription = speechRateLabel
                            stateDescription = speechRateValue
                        },
                        value = vm.speechRate,
                        onValueChange = vm::onSpeechRateChange,
                        valueRange = 0.5f..2f,
                        steps = 14,
                    )
                    if (aidMode == WalkingAidMode.EXPLORE) {
                        val pauseLabel = stringResource(R.string.walking_aid_announcement_pause)
                        val pauseValue = stringResource(R.string.walking_aid_announcement_pause_value, vm.announcementPause)
                        Text(pauseLabel)
                        Text(pauseValue)
                        Slider(
                            modifier = Modifier.semantics {
                                contentDescription = pauseLabel
                                stateDescription = pauseValue
                            },
                            value = vm.announcementPause,
                            onValueChange = vm::onAnnouncementPauseChange,
                            valueRange = 0f..5f,
                            steps = 9,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.walking_aid_fast_narration))
                            Text(
                                stringResource(R.string.walking_aid_fast_narration_description),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = vm.fastNarration,
                            onCheckedChange = vm::onFastNarrationChange,
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Text(stringResource(R.string.walking_aid_directions))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !vm.clockDirections,
                            onClick = { vm.onClockDirectionsChange(false) },
                            label = { Text(stringResource(R.string.walking_aid_directions_sides)) },
                        )
                        FilterChip(
                            selected = vm.clockDirections,
                            onClick = { vm.onClockDirectionsChange(true) },
                            label = { Text(stringResource(R.string.walking_aid_directions_clock)) },
                        )
                    }

                    if (aidMode == WalkingAidMode.WALKING) Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.walking_aid_phone_vibration), modifier = Modifier.weight(1f))
                        Switch(
                            checked = vm.phoneVibration,
                            onCheckedChange = vm::onPhoneVibrationChange,
                        )
                    }

                    if (aidMode == WalkingAidMode.WALKING) Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.walking_aid_safety_disclaimer), modifier = Modifier.weight(1f))
                        Switch(
                            checked = vm.safetyDisclaimerEnabled,
                            onCheckedChange = vm::onSafetyDisclaimerChange,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.walking_aid_goal_question_setting), modifier = Modifier.weight(1f))
                        Switch(
                            checked = vm.goalQuestionEnabled,
                            onCheckedChange = vm::onGoalQuestionChange,
                        )
                    }
                    WalkingAidRideAccessRow(vm.goalQuestionEnabled)
                    // One popup at a time: the detector offer first.
                    if (!WalkingAidDetectorUpgrade.showing) WalkingAidDepthUpgradeDialog(vm)
                }
            }

            // Section: Custom Instructions
            // No custom instructions section: they only shaped cloud scene descriptions, which were removed (2026-12-03).
            // Section: History
            SectionTitle(stringResource(R.string.walking_aid_history))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        stringResource(R.string.compose_walking_max_descriptions, vm.historyMaxCount),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = vm.historyMaxCount.toFloat(),
                        onValueChange = { vm.onHistoryMaxCountChange(it.toInt()) },
                        valueRange = 10f..100f,
                        steps = 8,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Button(
                        onClick = vm::onClearHistory,
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text(stringResource(R.string.walking_aid_clear_history))
                    }
                }
            }

            Spacer(modifier = Modifier.height(32.dp))
        }
    }

    // Model picker dialogs
    if (vm.showImageModelPicker) {
        ModelPickerDialog(
            availableModels = vm.availableModels,
            isLoading = vm.modelsLoading,
            selectedModelId = vm.imageDescriptionCloudModelId,
            onSelect = vm::onImageModelSelected,
            onDismiss = vm::dismissImageModelPicker,
            onRefresh = vm::refreshCloudModels,
        )
    }

    if (vm.showDepthModelPicker) {
        ModelPickerDialog(
            availableModels = vm.availableModels,
            isLoading = vm.modelsLoading,
            selectedModelId = vm.depthCloudModelId,
            onSelect = vm::onDepthModelSelected,
            onDismiss = vm::dismissDepthModelPicker,
            onRefresh = vm::refreshCloudModels,
        )
    }

    vm.readiness?.let { readiness ->
        AlertDialog(
            onDismissRequest = vm::dismissReadiness,
            title = { Text(stringResource(R.string.compose_walking_setup_required)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.compose_walking_setup_body),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    readiness.missingDetails.forEach { detail ->
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = vm::dismissReadiness, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.compose_walking_review_settings))
                }
            },
            dismissButton = {
                if (readiness.requiresProForCloud) {
                    TextButton(
                        onClick = {
                            vm.dismissReadiness()
                            val intent = AppRoute.PRO_SUBSCRIPTION.intent(context)
                            context.startActivity(intent)
                        },
                        shapes = ButtonDefaults.shapes()
                    ) {
                        Text(stringResource(R.string.compose_walking_upgrade_pro))
                    }
                } else {
                    TextButton(onClick = vm::dismissReadiness, shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(R.string.compose_walking_cancel))
                    }
                }
            }
        )
    }
}

/**
 * Near the top of the screen while Walking Aid's object detector is not ready: the download's progress in plain words,
 * a retry button when it failed, or a download button when it never started.
 */
@Composable
private fun WalkingAidDetectorStatusCard(
    download: WalkingAidDetectorDownload.State,
    installed: Boolean,
    startsAfter: Boolean,
) {
    val context = LocalContext.current
    val failed = download is WalkingAidDetectorDownload.State.Failed
    if (installed && download !is WalkingAidDetectorDownload.State.Downloading && download != WalkingAidDetectorDownload.State.Ready) return
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (download) {
                is WalkingAidDetectorDownload.State.Downloading -> {
                    Text(
                        stringResource(R.string.walking_aid_detector_downloading, download.percent),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                    )
                    LinearProgressIndicator(
                        progress = { download.percent / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (startsAfter) Text(stringResource(R.string.walking_aid_detector_starts_after), style = MaterialTheme.typography.bodySmall)
                }
                is WalkingAidDetectorDownload.State.Failed -> {
                    Text(
                        stringResource(R.string.walking_aid_detector_download_failed),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Text(
                        stringResource(when (download.reason) {
                            WalkingAidDetectorDownload.Reason.NETWORK -> R.string.walking_aid_detector_failed_network
                            WalkingAidDetectorDownload.Reason.STORAGE -> R.string.walking_aid_detector_failed_storage
                            WalkingAidDetectorDownload.Reason.OTHER -> R.string.walking_aid_detector_failed_other
                        }),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Button(onClick = { WalkingAidDetectorDownload.start(context) }, shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(R.string.walking_aid_detector_retry))
                    }
                }
                WalkingAidDetectorDownload.State.Ready -> if (installed) {
                    Text(stringResource(R.string.walking_aid_detector_ready), style = MaterialTheme.typography.bodyLarge)
                }
                else -> Unit
            }
            if (!installed && download !is WalkingAidDetectorDownload.State.Downloading && !failed) {
                val megabytes = ((WalkingAidModelCatalog.defaultDetector.sizeBytes + 999_999) / 1_000_000).toInt()
                Text(stringResource(R.string.walking_aid_detector_needed, megabytes), style = MaterialTheme.typography.bodyMedium)
                Button(onClick = { WalkingAidDetectorDownload.start(context) }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.walking_aid_detector_download))
                }
            }
        }
    }
}

/**
 * Where the object detector runs, the same chips as the meeting transcription processor: automatic (default: the
 * phone's NPU build when there is one, else the GPU or CPU), or NPU / GPU / CPU. The NPU is offered only when an NPU
 * build of the detector exists for this phone.
 */
@Composable
private fun WalkingAidProcessorChoice(download: WalkingAidDetectorDownload.State) {
    val context = LocalContext.current
    val hasNpu = remember(download) {
        val detector = WalkingAidModelInstaller.activeDetector(context) ?: WalkingAidModelCatalog.defaultDetector
        WalkingAidModelInstaller.hasNpuBuild(context, detector)
    }
    var choice by rememberSaveable {
        mutableStateOf(WalkingAidPreferences.getDetectorProcessor(context)?.name)
    }
    val options = buildList {
        add(null to stringResource(R.string.walking_aid_processor_auto))
        if (hasNpu) add(LocalComputeBackend.NPU_EXPERIMENTAL.name to "NPU")
        add(LocalComputeBackend.GPU.name to "GPU")
        add(LocalComputeBackend.CPU.name to "CPU")
    }
    // A stored NPU choice on a phone without an NPU build runs as automatic (the NPU falls back down the list).
    val shown = choice.takeIf { selected -> options.any { it.first == selected } }
    Text(
        stringResource(R.string.walking_aid_processor_title),
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (name, label) ->
            FilterChip(
                selected = shown == name,
                onClick = {
                    choice = name
                    WalkingAidPreferences.setDetectorProcessor(context, name?.let(LocalComputeBackend::valueOf))
                },
                label = { Text(label) },
            )
        }
    }
    Text(
        stringResource(R.string.walking_aid_processor_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** [shared]: the default detector's download, which also runs from the Plugins switch (else the screen's own). */
@Composable
private fun WalkingAidModelDownloadCard(
    vm: WalkingAidSettingsViewModel,
    entry: WalkingAidModelCatalogEntry,
    shared: WalkingAidDetectorDownload.State? = null,
) {
    val context = LocalContext.current
    val installed = remember(shared, vm.modelDownload) { WalkingAidModelInstaller.isInstalled(context, entry) }
    val isDownloading = if (shared != null) shared is WalkingAidDetectorDownload.State.Downloading else vm.downloadingModelId == entry.id
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(entry.displayName, fontWeight = FontWeight.SemiBold)
            Text(entry.description, style = MaterialTheme.typography.bodySmall)
            Text(
                "${entry.sizeBytes / (1024 * 1024)} MB · ${entry.licenseNote}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (isDownloading) {
                Text(
                    if (shared is WalkingAidDetectorDownload.State.Downloading) {
                        stringResource(R.string.walking_aid_detector_downloading, shared.percent)
                    } else {
                        modelDownloadStatus(vm.modelDownload)
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            } else if (installed) {
                val builds = remember(installed) { WalkingAidModelInstaller.installedBuilds(context, entry) }
                Text(
                    stringResource(R.string.compose_walking_model_builds, builds.joinToString(" · ")),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(
                onClick = {
                    if (shared != null) WalkingAidDetectorDownload.start(context) else vm.onDownloadModel(entry.id, entry.displayName)
                },
                enabled = !installed && !isDownloading,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(
                    when {
                        installed -> stringResource(R.string.compose_walking_model_installed)
                        isDownloading -> stringResource(R.string.compose_walking_model_downloading_button)
                        else -> stringResource(R.string.compose_walking_model_download_huggingface)
                    },
                )
            }
        }
    }
}

@Composable
private fun modelDownloadStatus(download: WalkingAidModelDownload?): String = when (download) {
    null -> ""
    is WalkingAidModelDownload.Starting -> stringResource(R.string.compose_walking_model_starting, download.modelName)
    is WalkingAidModelDownload.Downloading -> stringResource(R.string.compose_walking_model_downloading, download.percent)
    is WalkingAidModelDownload.Ready -> stringResource(R.string.compose_walking_model_ready, download.modelName)
    is WalkingAidModelDownload.Failed -> stringResource(R.string.compose_walking_model_download_failed, download.message)
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp),
    )
}

@Composable
private fun ModelPickerDialog(
    availableModels: List<WalkingAidModelOption>,
    isLoading: Boolean,
    selectedModelId: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
) {
    LaunchedEffect(Unit) {
        if (availableModels.isEmpty()) {
            onRefresh()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.compose_walking_select_model)) },
        text = {
            Column {
                if (isLoading) {
                    Text(stringResource(R.string.compose_walking_loading_models))
                } else if (availableModels.isEmpty()) {
                    Text(stringResource(R.string.compose_walking_no_models))
                } else {
                    Text(
                        stringResource(R.string.compose_walking_current_model, selectedModelId),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    LazyColumn(
                        modifier = Modifier.height(300.dp),
                    ) {
                        items(availableModels) { option ->
                            TextButton(
                                onClick = {
                                    onSelect(option.id)
                                    onDismiss()
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Column {
                                    Text(
                                        text = option.label.ifBlank { option.id },
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (option.id == selectedModelId)
                                            androidx.compose.ui.text.font.FontWeight.Bold
                                        else
                                            androidx.compose.ui.text.font.FontWeight.Normal,
                                    )
                                    Text(
                                        text = option.id,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.compose_done))
            }
        },
        dismissButton = {
            if (!isLoading) {
                TextButton(onClick = onRefresh, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.compose_refresh))
                }
            }
        },
    )
}
