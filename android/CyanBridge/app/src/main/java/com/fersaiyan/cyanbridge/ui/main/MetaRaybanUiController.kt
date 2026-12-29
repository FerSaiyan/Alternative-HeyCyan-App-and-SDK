package com.fersaiyan.cyanbridge.ui.main

import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.metarayban.MetaDatPermissions
import com.fersaiyan.cyanbridge.shared.glasses.META_NOT_WORN_ERROR
import com.fersaiyan.cyanbridge.shared.glasses.MetaIssueDialogGate
import com.fersaiyan.cyanbridge.shared.glasses.MetaPairingIssueKind
import com.fersaiyan.cyanbridge.shared.glasses.resolveMetaPairingIssue
import com.fersaiyan.cyanbridge.shared.glasses.MetaRaybanUiState
import com.fersaiyan.cyanbridge.ui.debug.DebugLogSupport
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.meta.wearable.dat.core.types.DatResult
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionError
import com.meta.wearable.dat.core.types.PermissionStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Meta Ray-Ban (DAT) controls: Android and DAT camera permission readiness, the legacy Meta
 * buttons, and the Meta section of the dashboard. The permission launchers are registered by the
 * activity at construction time and their results are passed back through this controller.
 */
internal class MetaRaybanUiController(
    host: MainScreenHost,
    private val devices: DeviceManagerRegistry,
    private val metaAndroidPermissionLauncher: ActivityResultLauncher<Array<String>>,
    private val metaWearablePermissionLauncher: ActivityResultLauncher<Permission>,
) : MainScreenController(host) {
    private var pendingMetaDatAction: (() -> Unit)? = null
    private var pendingMetaCameraAction: (() -> Unit)? = null
    private var metaCameraReadinessInProgress = false
    var enabledMetaCameraCheckActive = false

    fun onAndroidPermissionsResult(result: Map<String, Boolean>) {
        MetaDatPermissions.recordRequestResult(activity, result)
        val action = pendingMetaDatAction
        pendingMetaDatAction = null
        enabledMetaCameraCheckActive = false
        if (metaAndroidPermissionsMissing().isEmpty()) {
            val manager = devices.getOrCreateMetaRaybanManager()
            manager.initialize()
            if (manager.isInitialized.value) {
                action?.invoke()
            } else {
                showMetaError(
                    "Android/DAT initialization",
                    manager.lastError.value ?: "Unable to initialize Meta Wearables DAT",
                )
            }
        } else {
            val denied = result.filterValues { !it }.keys.joinToString().ifBlank { "unknown" }
            showMetaError(
                "Android permissions",
                "Meta needs Bluetooth and camera permissions; denied=$denied",
            )
        }
    }

    fun onWearablePermissionResult(result: DatResult<PermissionStatus, PermissionError>) {
        val action = pendingMetaCameraAction
        pendingMetaCameraAction = null
        enabledMetaCameraCheckActive = false
        metaCameraReadinessInProgress = false
        result.fold(
            onSuccess = { status ->
                val granted = status == PermissionStatus.Granted
                devices.getOrCreateMetaRaybanManager().recordCameraPermissionResult(granted)
                if (granted) action?.invoke() else showMetaError("DAT camera permission", "Meta camera permission was denied")
            },
            onFailure = { error, _ ->
                devices.getOrCreateMetaRaybanManager().recordCameraPermissionResult(false)
                showMetaError("DAT camera permission", error.description)
            },
        )
    }

    fun metaAndroidPermissionsMissing(): Array<String> {
        return MetaDatPermissions.missing(activity)
    }

    fun ensureMetaDatReady(action: () -> Unit) {
        val missing = metaAndroidPermissionsMissing()
        if (missing.isNotEmpty()) {
            if (MetaDatPermissions.permanentlyDenied(activity)) {
                showMetaError("Android permissions", "Allow Camera and Nearby devices (Location on Android 10–11) in CyanBridge's Android app settings, then try again.")
                return
            }
            pendingMetaDatAction = action
            metaAndroidPermissionLauncher.launch(missing)
            return
        }

        val manager = devices.getOrCreateMetaRaybanManager()
        manager.initialize()
        if (manager.isInitialized.value) {
            action()
        } else {
            showMetaError(
                "Android/DAT initialization",
                manager.lastError.value ?: "Unable to initialize Meta Wearables DAT",
            )
        }
    }

    private var enabledFeatureWait: Job? = null
    /** What the last automatic check told the user; the same again is only logged. */
    private var automaticIssueShown: MetaPairingIssueKind? = null

    /**
     * The check for features left switched on (Walking Aid, Visual Diary), run whenever the app comes to the front.
     * Registered glasses that are only away get no error: [action] runs as soon as they are back.
     */
    fun ensureCameraForEnabledFeature(action: () -> Unit) {
        val manager = devices.getOrCreateMetaRaybanManager()
        if (metaAndroidPermissionsMissing().isNotEmpty() || manager.isDebugMockEnabled()) {
            ensureMetaCameraReady(action)
            return
        }
        manager.initialize()
        enabledFeatureWait?.cancel()
        enabledFeatureWait = activity.lifecycleScope.launch {
            val ready = manager.awaitCameraReady(report = false) || manager.isRegistered() && manager.awaitGlassesWhileRegistered()
            // Other glasses were chosen while these were away.
            if (!DeviceProfileStore.isMetaSelected(activity)) {
                enabledMetaCameraCheckActive = false
                return@launch
            }
            if (ready) {
                automaticIssueShown = null
                ensureMetaCameraReady(action)
            } else {
                showMetaError("Glasses connection", "Meta AI registration is required", automatic = true)
            }
        }
    }

    fun ensureMetaCameraReady(action: () -> Unit) {
        if (metaCameraReadinessInProgress) return
        metaCameraReadinessInProgress = true
        ensureMetaDatReady {
            val manager = devices.getOrCreateMetaRaybanManager()
            if (manager.isDebugMockEnabled()) {
                metaCameraReadinessInProgress = false
                action()
                return@ensureMetaDatReady
            }
            activity.lifecycleScope.launch {
                if (!manager.awaitCameraReady()) {
                    val notWorn = manager.lastError.value?.contains("DEVICE_NOT_WORN") == true
                    showMetaError(
                        "Glasses connection",
                        if (notWorn) META_NOT_WORN_ERROR else "Reconnect your glasses in Meta AI, then return to CyanBridge.",
                    )
                    return@launch
                }
                manager.checkCameraPermission(
                    onGranted = { metaCameraReadinessInProgress = false; action() },
                    onRequestNeeded = {
                        pendingMetaCameraAction = action
                        metaWearablePermissionLauncher.launch(Permission.CAMERA)
                    },
                    onError = { error -> showMetaError("DAT camera permission", error) },
                )
            }
        }
    }

    fun setupMetaRaybanUi() {
        // Registration buttons
        binding.btnMetaRegister.setOnClickListener {
            ensureMetaDatReady {
                devices.getOrCreateMetaRaybanManager().startRegistration(activity)
            }
        }

        binding.btnMetaUnregister.setOnClickListener {
            ensureMetaDatReady {
                devices.getOrCreateMetaRaybanManager().startUnregistration(activity)
            }
        }

        // Session buttons
        binding.btnMetaSessionStart.setOnClickListener {
            ensureMetaDatReady {
                devices.getOrCreateMetaRaybanManager().startSession(
                    onSuccess = {
                        activity.runOnUiThread {
                            Toast.makeText(activity, "Meta session started", Toast.LENGTH_SHORT).show()
                            updateMetaRaybanUiState()
                        }
                    },
                    onError = { error ->
                        activity.runOnUiThread {
                            showMetaError("DAT session", error)
                        }
                    },
                )
            }
        }

        binding.btnMetaSessionStop.setOnClickListener {
            devices.metaRaybanManager?.stopSession()
            updateMetaRaybanUiState()
        }

        // Streaming buttons
        binding.btnMetaStreamStart.setOnClickListener {
            ensureMetaCameraReady {
                devices.getOrCreateMetaRaybanManager().startStreaming(
                    onFrame = { bitmap ->
                        Log.d("MainActivity", "Received Meta video frame: ${bitmap.width}x${bitmap.height}")
                    },
                    onSuccess = {
                        activity.runOnUiThread {
                            Toast.makeText(activity, "Streaming started", Toast.LENGTH_SHORT).show()
                            updateMetaRaybanUiState()
                        }
                    },
                    onError = { error ->
                        activity.runOnUiThread {
                            showMetaError("DAT stream", error)
                        }
                    },
                )
            }
        }

        binding.btnMetaStreamStop.setOnClickListener {
            devices.metaRaybanManager?.stopStreaming()
            updateMetaRaybanUiState()
        }

        // Photo capture button
        binding.btnMetaCapturePhoto.setOnClickListener {
            devices.metaRaybanManager?.capturePhoto(
                onSuccess = { photoData ->
                    activity.runOnUiThread {
                        Toast.makeText(activity, "Photo captured!", Toast.LENGTH_SHORT).show()
                        binding.btnMetaViewPhoto.isEnabled = true
                        updateDashboardState { state ->
                            state.copy(metaRayban = state.metaRayban.copy(hasCapturedPhoto = true))
                        }
                    }
                },
                onError = { error ->
                    activity.runOnUiThread {
                        showMetaError("DAT photo capture", error)
                    }
                }
            )
        }

        // View last photo button
        binding.btnMetaViewPhoto.setOnClickListener {
            val photo = devices.metaRaybanManager?.lastCapturedPhoto?.value
            val uri = photo?.uri
            if (uri != null) {
                runCatching {
                    activity.startActivity(
                        Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, photo.mimeType)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        },
                    )
                }.onFailure {
                    Toast.makeText(activity, "No photo viewer is installed", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(activity, "No captured Meta photo is available", Toast.LENGTH_SHORT).show()
            }
        }

        // Display buttons
        binding.btnMetaDisplayStart.setOnClickListener {
            ensureMetaDatReady {
                devices.getOrCreateMetaRaybanManager().startDisplay(
                    onSuccess = {
                        activity.runOnUiThread {
                            Toast.makeText(activity, "Display started", Toast.LENGTH_SHORT).show()
                            updateMetaRaybanUiState()
                        }
                    },
                    onError = { error ->
                        activity.runOnUiThread {
                            showMetaError("DAT display", error)
                        }
                    }
                )
            }
        }

        binding.btnMetaDisplayStop.setOnClickListener {
            devices.metaRaybanManager?.stopDisplay()
            updateMetaRaybanUiState()
        }
    }

    fun captureMetaPhotoForGallery() {
        ensureMetaCameraReady {
            val manager = devices.getOrCreateMetaRaybanManager()
            activity.lifecycleScope.launch(Dispatchers.IO) {
                runCatching { manager.capturePhotoOnce() }
                    .onSuccess {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(activity, "Meta photo captured", Toast.LENGTH_SHORT).show()
                            updateMetaRaybanUiState()
                        }
                    }
                    .onFailure { error ->
                        withContext(Dispatchers.Main) {
                            showMetaError(
                                "DAT background photo",
                                error.message ?: "camera unavailable",
                            )
                        }
                    }
            }
        }
    }

    fun showMetaDiagnostics() {
        val manager = devices.getOrCreateMetaRaybanManager()
        DebugLogSupport.showSupportOptionsDialog(
            activity = activity,
            title = activity.getString(R.string.meta_diagnostics_title),
            issueType = "Meta Ray-Ban / DAT",
            description = activity.getString(R.string.meta_diagnostics_description),
            extraInfo = linkedMapOf(
                "Meta DAT snapshot" to manager.diagnosticsSnapshot(),
            ),
            dismissButtonLabel = activity.getString(R.string.action_cancel),
            trigger = com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticTrigger.VOLUNTARY,
        )
    }

    fun openMetaAiAppOrStore() {
        val manager = devices.getOrCreateMetaRaybanManager()
        val launchIntent = manager.installedMetaAiPackageName()
            ?.let(activity.packageManager::getLaunchIntentForPackage)
        if (launchIntent != null) {
            activity.startActivity(launchIntent)
            return
        }
        runCatching {
            activity.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.facebook.stella"))
                    .setPackage("com.android.vending"),
            )
        }.recoverCatching {
            activity.startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=com.facebook.stella"),
                ),
            )
        }.onFailure {
            Toast.makeText(activity, "Could not open the Meta AI download page", Toast.LENGTH_LONG).show()
        }
    }

    /** [automatic]: nobody asked for the action now, so the same issue is shown only once. */
    fun showMetaError(operation: String, message: String, automatic: Boolean = false) {
        enabledMetaCameraCheckActive = false
        metaCameraReadinessInProgress = false
        val manager = devices.getOrCreateMetaRaybanManager()
        val detail = message
        Log.e(
            "MainActivity",
            "$operation failed: $detail\n${manager.diagnosticsSnapshot()}",
        )
        val kind = resolveMetaPairingIssue(manager.isMetaAiInstalled(), detail, null)?.kind
        // This window tells it; the dashboard must not open a second one for the same error.
        MetaIssueDialogGate.dashboard.closed(kind)
        updateMetaRaybanUiState()
        if (automatic) {
            if (automaticIssueShown == kind) return
            automaticIssueShown = kind
        }
        if (!activity.isFinishing && !activity.isDestroyed) {
            ExpressiveDialogs.alert(
                activity = activity,
                title = "Complete Meta glasses setup",
                message = "$operation: $detail\n\nOpen Meta setup for the next step: Android permissions, Meta AI connection, or glasses camera authorization.",
                confirm = ExpressiveDialogs.Action("Open Meta setup") { activity.startActivity(AppRoute.META_PAIRING.intent(activity)) },
                // Open Meta setup offers Request access / Install Meta AI for the step that failed; logs from here too.
                neutral = ExpressiveDialogs.Action("Send logs") { showMetaDiagnostics() },
                dismiss = ExpressiveDialogs.Action("Close"),
            )
        }
    }

    fun updateMetaRaybanUiState() {
        val manager = devices.metaRaybanManager ?: return
        manager.refreshRegistrationState()

        // Update registration status
        val regState = manager.registrationState.value
        binding.tvMetaRegistrationStatus.text = "Registration: ${regState.name}"

        // Update session state
        val sessionState = manager.deviceSessionState.value
        binding.tvMetaSessionState.text = "Session: ${sessionState.name}"

        // Update stream state
        val streamState = manager.streamState.value
        binding.tvMetaStreamState.text = "Stream: ${streamState.name}"

        // Update display state
        val isDisplayActive = manager.isDisplayActive.value
        val displayCapable = manager.selectedDeviceIsDisplayCapable.value
        binding.layoutMetaDisplay.visibility = if (displayCapable) View.VISIBLE else View.GONE
        binding.tvMetaDisplayState.text = "Display: ${if (isDisplayActive) "Active" else "Inactive"}"

        // Enable/disable buttons based on state
        binding.btnMetaRegister.isEnabled = regState != com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.RegistrationState.REGISTERED &&
            regState != com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.RegistrationState.REGISTERING
        binding.btnMetaUnregister.isEnabled = regState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.RegistrationState.REGISTERED

        binding.btnMetaSessionStart.isEnabled = regState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.RegistrationState.REGISTERED &&
            manager.availableDeviceCount.value > 0 &&
            sessionState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.DeviceSessionState.IDLE
        binding.btnMetaSessionStop.isEnabled = sessionState != com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.DeviceSessionState.IDLE

        binding.btnMetaStreamStart.isEnabled = sessionState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.DeviceSessionState.STARTED &&
            streamState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.StreamState.STOPPED
        binding.btnMetaStreamStop.isEnabled = streamState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.StreamState.STREAMING

        binding.btnMetaCapturePhoto.isEnabled = streamState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.StreamState.STREAMING

        binding.btnMetaViewPhoto.isEnabled = manager.lastCapturedPhoto.value != null
        binding.btnMetaDisplayStart.isEnabled = displayCapable && sessionState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.DeviceSessionState.STARTED && !isDisplayActive
        binding.btnMetaDisplayStop.isEnabled = displayCapable && isDisplayActive
        updateDashboardState { state ->
            state.copy(
                metaRayban = MetaRaybanUiState(
                    registrationLabel = regState.name,
                    sessionLabel = sessionState.name,
                    streamLabel = streamState.name,
                    selectedDeviceName = manager.selectedDeviceName.value,
                    availableDeviceCount = manager.availableDeviceCount.value,
                    setupGuidance = manager.registrationGuidance(),
                    lastError = manager.lastError.value,
                    metaAiInstalled = manager.isMetaAiInstalled(),
                    displayCapable = displayCapable,
                    displayActive = isDisplayActive,
                    canRegister = regState != com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.RegistrationState.REGISTERED &&
                        regState != com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.RegistrationState.REGISTERING,
                    canUnregister = regState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.RegistrationState.REGISTERED,
                    canStartSession = regState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.RegistrationState.REGISTERED &&
                        manager.availableDeviceCount.value > 0 &&
                        sessionState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.DeviceSessionState.IDLE,
                    canStopSession = sessionState != com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.DeviceSessionState.IDLE,
                    canStartStream = sessionState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.DeviceSessionState.STARTED &&
                        streamState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.StreamState.STOPPED,
                    canStopStream = streamState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.StreamState.STREAMING,
                    canCapturePhoto = streamState == com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.StreamState.STREAMING,
                    hasCapturedPhoto = manager.lastCapturedPhoto.value != null,
                    registrationPath = manager.registrationPath.value,
                    inviteMode = com.fersaiyan.cyanbridge.shared.glasses.metaInviteMode(
                        com.fersaiyan.cyanbridge.shared.glasses.PrefsMetaRegistrationStore().choice,
                        manager.registrationPath.value,
                        manager.metaAccessState.value == com.fersaiyan.cyanbridge.devices.metarayban.MetaAccessState.NEEDS_META_INVITE,
                    ),
                ),
            )
        }
    }
}
