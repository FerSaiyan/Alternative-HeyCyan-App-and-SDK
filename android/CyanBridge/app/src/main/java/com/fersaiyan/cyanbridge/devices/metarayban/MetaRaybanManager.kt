package com.fersaiyan.cyanbridge.devices.metarayban

import android.app.Activity
import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.glasses.GlassesSessionLease
import com.fersaiyan.cyanbridge.network.InternetRoute
import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.glasses.META_NOT_WORN_ERROR
import com.fersaiyan.cyanbridge.shared.glasses.META_REGISTRATION_LOST_ERROR
import com.fersaiyan.cyanbridge.shared.glasses.MetaDeviceCandidate
import com.fersaiyan.cyanbridge.shared.glasses.MetaRegistrationEvent
import com.fersaiyan.cyanbridge.shared.glasses.MetaRegistrationFailure
import com.fersaiyan.cyanbridge.shared.glasses.MetaRegistrationPath
import com.fersaiyan.cyanbridge.shared.glasses.MetaRegistrationTracker
import com.fersaiyan.cyanbridge.shared.glasses.MetaSessionRecovery
import com.fersaiyan.cyanbridge.shared.glasses.MetaSetupChoice
import com.fersaiyan.cyanbridge.shared.glasses.PrefsMetaRegistrationStore
import com.fersaiyan.cyanbridge.shared.glasses.selectMetaDevice
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.removeCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamError
import com.meta.wearable.dat.camera.types.StreamState as DatStreamState
import com.meta.wearable.dat.camera.types.VideoFrame
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.selectors.SpecificDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState as DatDeviceSessionState
import com.meta.wearable.dat.core.types.Device
import com.meta.wearable.dat.core.types.DeviceCompatibility
import com.meta.wearable.dat.core.types.DeviceIdentifier
import com.meta.wearable.dat.core.types.DeviceSessionError
import com.meta.wearable.dat.core.types.DonState
import com.meta.wearable.dat.core.types.HingeState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.LinkState
import com.meta.wearable.dat.core.types.WearablesError
import com.meta.wearable.dat.core.types.RegistrationError
import com.meta.wearable.dat.core.types.RegistrationState as DatRegistrationState
import com.meta.wearable.dat.display.Display
import com.meta.wearable.dat.display.addDisplay
import com.meta.wearable.dat.display.types.DisplayState
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.ArrayDeque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Owns the single Android DAT session used by CyanBridge's Meta camera source.
 *
 * DAT state is collected from the SDK rather than inferred from button presses. The
 * manager deliberately does not use the HeyCyan BLE, media, P2P, or OTA paths.
 */
class MetaRaybanManager private constructor(context: Context) {

    companion object {
        private const val TAG = "MetaRaybanManager"
        private const val MAX_DIAGNOSTIC_EVENTS = 80
        private const val META_DAT_SERVICE_UUID = "8b0d2687-42a4-44cb-9436-fba3b9b96de2"
        /**
         * DAT left in REGISTERING this long after Meta AI's screen closed means Meta AI returned without a result
         * (log_mx18ud6b: back after ~4 s, then stuck with Register disabled). Register is offered again after it.
         */
        internal const val REGISTRATION_STALL_MS = 20_000L
        /** Session errors that only warn (DAT 1.1.0): the session keeps running. */
        private val NON_BLOCKING_SESSION_ERRORS = setOf(DeviceSessionError.DWA_OUT_OF_STU_RANGE)
        /** Stream errors that report a pause by the glasses (folded, hot, low battery, power limit); it can resume. */
        private val STREAM_PAUSE_ERRORS = setOf(
            StreamError.HINGE_CLOSED, StreamError.THERMAL_HOT, StreamError.BATTERY_LOW, StreamError.PEAK_POWER_LIMIT,
        )
        /** Errors that are over once the glasses' link is back. */
        private val LINK_ERRORS = listOf(
            "awaitCameraReady: Meta glasses are not ready", "Meta glasses are not connected", "powered off or disconnected", "(DEVICE_DISCONNECTED)",
        )
        /** How long a retry waits for DAT to close the failed session. */
        private const val SESSION_CLOSE_WAIT_MS = 3_000L
        private const val GLASSES_UPDATE_LINK_WAIT_MS = 15_000L
        private const val SESSION_STOPPED_TEXT =
            "Meta session stopped before starting. Reconnect the glasses in Meta AI and try again."
        private val META_AI_PACKAGES = listOf("com.facebook.stella", "com.facebook.stella_debug")

        @Volatile
        private var instance: MetaRaybanManager? = null

        fun getInstance(context: Context): MetaRaybanManager {
            return instance ?: synchronized(this) {
                instance ?: MetaRaybanManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var registrationJob: Job? = null
    private var registrationErrorJob: Job? = null
    private var devicesJob: Job? = null
    private val deviceMetadataJobs = mutableMapOf<String, Job>()
    private val devicesMetadata = mutableMapOf<String, Device>()
    /** The glasses DAT lists now. */
    private var listedDeviceIds: Set<String> = emptySet()

    private var session: DeviceSession? = null
    private var metaCameraLease: GlassesSessionLease? = null
    private var sessionStateJob: Job? = null
    private var sessionErrorJob: Job? = null
    private var sessionRetryJob: Job? = null
    /** The session being opened, retries included; null once it started or failed. */
    private var sessionOpening: SessionOpening? = null

    /** One [startSession] request: [onError] is called at most once before the session starts. */
    private class SessionOpening(val onStarted: () -> Unit, val onError: (String) -> Unit) {
        var retries = 0
        var retryPending = false
        var cancelled = false
    }
    private var camera: Camera? = null
    private var stream: Stream? = null
    private var streamStateJob: Job? = null
    private var streamErrorJob: Job? = null
    private var videoJob: Job? = null
    private var display: Display? = null
    private var displayStateJob: Job? = null
    private val captureMutex = Mutex()
    private val cameraPermissionMutex = Mutex()
    private val diagnosticsLock = Any()
    private val diagnosticEvents = ArrayDeque<String>()

    private var selectedDeviceId: String? = null
    private var streamFrameHandler: ((Bitmap) -> Unit)? = null
    private var streamStartedHandler: (() -> Unit)? = null
    private var displayStartedHandler: (() -> Unit)? = null

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    private val _registrationState = MutableStateFlow(RegistrationState.UNAVAILABLE)
    val registrationState: StateFlow<RegistrationState> = _registrationState.asStateFlow()

    private val _metaAccessState = MutableStateFlow(MetaAccessState.UNKNOWN)
    val metaAccessState: StateFlow<MetaAccessState> = _metaAccessState.asStateFlow()
    /** Why the last Register failed; cleared by the next attempt. Only REFUSED says anything about access. */
    private var registrationFailure: MetaRegistrationFailure? = null
    /** When Register was tapped (elapsedRealtime and wall clock), to tell DAT's 30 s timeout and to read its log. */
    private var registrationStartedAtMs: Long? = null
    private var registrationStartedWallMs = 0L
    private var registrationErrorSettleJob: Job? = null
    private val _registrationSettling = MutableStateFlow(false)
    /** A registration failed, but DAT may still report REGISTERED ([MetaRegistrationFailure.SETTLE_MS]). */
    val registrationSettling: StateFlow<Boolean> = _registrationSettling.asStateFlow()

    private var registrationStallJob: Job? = null
    /** The screen that started registration paused (Meta AI's screen opened); see closeTrackerWhenActivityReturns. */
    private var registrationActivityLeft = false
    private val _registrationStalled = MutableStateFlow(false)
    /** Meta AI returned without finishing registration; DAT is still REGISTERING ([REGISTRATION_STALL_MS]). */
    val registrationStalled: StateFlow<Boolean> = _registrationStalled.asStateFlow()

    /** An update the glasses asked for (firmware or the glasses' DAT app); Meta AI installs both. */
    enum class GlassesUpdate { FIRMWARE, GLASSES_APP }
    /** Kept until the glasses work again: opening Meta AI's page does not mean the update was installed. */
    @Volatile var pendingGlassesUpdate: GlassesUpdate? = null
        private set
    /** Meta AI's update page was opened; [checkAfterGlassesUpdate] tries the glasses when the user is back. */
    private var glassesUpdateOpened = false

    /**
     * Debug builds only: the Meta AI app and Bluetooth bonds the setup screen would see on a phone, for runs on
     * Meta's MockDeviceKit (emulators have neither). Set by the debug MetaDatSimulator.
     */
    data class SimulatedEnvironment(val metaAiInstalled: Boolean, val bondedMetaGlasses: Int)
    @Volatile private var simulatedEnvironment: SimulatedEnvironment? = null

    fun setSimulatedEnvironment(environment: SimulatedEnvironment?) {
        check(environment == null || BuildConfig.DEBUG) { "Meta simulation is only available in debug builds" }
        simulatedEnvironment = environment
        recordInfo("simulation", "Simulated environment: ${environment ?: "off"}")
        updateMetaAccessState()
    }

    /**
     * Hybrid registration: the registered app id serves Developer-Mode users and invited
     * release-channel users. False only for a build made with `-PmetaDatZeroAppId`.
     */
    val appIdConfigured: Boolean = !BuildConfig.META_DAT_DEVELOPER_CONFIGURATION
    private val registrationStore by lazy { PrefsMetaRegistrationStore() }
    private val registrationTracker by lazy { MetaRegistrationTracker(registrationStore, appIdConfigured) }

    private val _registrationPath = MutableStateFlow(MetaRegistrationPath.UNKNOWN)
    /** The path Meta AI took on the last registration (from `Wearables.isDevMode`). */
    val registrationPath: StateFlow<MetaRegistrationPath> = _registrationPath.asStateFlow()

    private val _availableDeviceCount = MutableStateFlow(0)
    val availableDeviceCount: StateFlow<Int> = _availableDeviceCount.asStateFlow()

    private val _selectedDeviceName = MutableStateFlow<String?>(null)
    val selectedDeviceName: StateFlow<String?> = _selectedDeviceName.asStateFlow()

    private val _selectedDeviceLinkState = MutableStateFlow<LinkState?>(null)
    val selectedDeviceLinkState: StateFlow<LinkState?> = _selectedDeviceLinkState.asStateFlow()

    init {
        com.fersaiyan.cyanbridge.glasses.GlassesLinkState.follow(
            com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.META,
            _selectedDeviceLinkState.map { it == LinkState.CONNECTED },
        )
    }
    private val _cameraPermissionGranted = MutableStateFlow(false)
    val cameraPermissionGranted: StateFlow<Boolean> = _cameraPermissionGranted.asStateFlow()

    private val _selectedDeviceIsDisplayCapable = MutableStateFlow(false)
    val selectedDeviceIsDisplayCapable: StateFlow<Boolean> = _selectedDeviceIsDisplayCapable.asStateFlow()

    private val _deviceSessionState = MutableStateFlow(DeviceSessionState.IDLE)
    val deviceSessionState: StateFlow<DeviceSessionState> = _deviceSessionState.asStateFlow()

    private val _streamState = MutableStateFlow(StreamState.STOPPED)
    val streamState: StateFlow<StreamState> = _streamState.asStateFlow()

    private val _isStreaming = MutableStateFlow(false)
    val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _lastCapturedPhoto = MutableStateFlow<CapturedPhoto?>(null)
    val lastCapturedPhoto: StateFlow<CapturedPhoto?> = _lastCapturedPhoto.asStateFlow()

    private val _isDisplayActive = MutableStateFlow(false)
    val isDisplayActive: StateFlow<Boolean> = _isDisplayActive.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    // Debug-only mock device simulation for testing without physical glasses
    private val _debugMockEnabled = MutableStateFlow(false)
    val debugMockEnabled: StateFlow<Boolean> = _debugMockEnabled.asStateFlow()

    fun isDebugMockEnabled(): Boolean = _debugMockEnabled.value

    fun setDebugMockEnabled(enabled: Boolean) {
        check(!enabled || BuildConfig.DEBUG) { "Meta mock is only available in debug builds" }
        if (enabled == _debugMockEnabled.value) return
        stopSession()
        _debugMockEnabled.value = enabled
        if (enabled) {
            // Simulate fully-ready DAT without hardware: invited + registered + device present
            selectedDeviceId = null
            _isInitialized.value = true
            _registrationState.value = RegistrationState.REGISTERED
            _availableDeviceCount.value = 1
            _selectedDeviceName.value = "Mock Ray-Ban (Debug)"
            _selectedDeviceIsDisplayCapable.value = false
            _selectedDeviceLinkState.value = LinkState.CONNECTED
            _cameraPermissionGranted.value = true
            _lastError.value = null
            recordInfo("debugMock", "Enabled debug mock Ray-Ban — bypasses DAT hardware requirement")
            updateMetaAccessState()
        } else {
            recordInfo("debugMock", "Disabled debug mock — restoring DAT state")
            _selectedDeviceName.value = null
            _selectedDeviceLinkState.value = null
            _cameraPermissionGranted.value = false
            _lastError.value = null
            _availableDeviceCount.value = 0
            // Force refresh from real DAT if initialized
            _isInitialized.value = registrationJob != null
            if (_isInitialized.value) {
                refreshRegistrationState()
                // Reset to UNAVAILABLE until DAT reports again
                _registrationState.value = try {
                    Wearables.registrationState.value.toManagerState()
                } catch (_: Throwable) { RegistrationState.UNAVAILABLE }
                _availableDeviceCount.value = try { Wearables.devices.value.size } catch (_: Throwable) { 0 }
                updateDevices(Wearables.devices.value.map { it.toString() }.toSet())
            }
            else _registrationState.value = RegistrationState.UNAVAILABLE
            updateMetaAccessState()
        }
    }

    fun initialize() {
        if (_isInitialized.value) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            reportFailure("initialize", "Meta Wearables DAT requires Android 10 or newer")
            return
        }

        recordInfo("initialize", "Starting Meta Wearables DAT initialization")
        Wearables.initialize(context).fold(
            onSuccess = {
                _isInitialized.value = true
                observeWearables()
                recordInfo("initialize", "Meta Wearables DAT SDK initialized")
                updateMetaAccessState()
            },
            onFailure = { error, _ ->
                if (error == WearablesError.ALREADY_INITIALIZED) {
                    // Wearables is process-wide; another owner (including MockDeviceKit)
                    // may already have initialized it before this manager was created.
                    _isInitialized.value = true
                    observeWearables()
                    recordInfo("initialize", "Attached to already initialized Meta Wearables DAT SDK")
                    updateMetaAccessState()
                } else reportFailure("initialize", error.description)
            },
        )
    }

    private fun observeWearables() {
        if (registrationJob != null) return
        _registrationPath.value = runCatching { registrationStore.path }.getOrDefault(MetaRegistrationPath.UNKNOWN)

        registrationJob = scope.launch {
            Wearables.registrationState.collect { state ->
                if (_debugMockEnabled.value) return@collect
                val nextState = state.toManagerState()
                val previousState = _registrationState.value
                _registrationState.value = nextState
                if (nextState != RegistrationState.REGISTERED) _cameraPermissionGranted.value = false
                if (nextState == RegistrationState.REGISTERED) {
                    registrationFailure = null
                    MetaSelection.onRegistered(context)
                }
                if (previousState != nextState) {
                    recordInfo("registrationState", "$previousState -> $nextState")
                }
                if (nextState == RegistrationState.REGISTERING) {
                    if (!registrationTracker.isRegistrationUiOpen) scheduleRegistrationStallCheck()
                } else {
                    clearRegistrationStall()
                }
                // Registered without Meta AI's screen ever opening (DAT 1.x can answer in place; MockDeviceKit always
                // does): the dev-mode value is final, so close the tracker or the path is never recorded.
                if (nextState == RegistrationState.REGISTERED && registrationTracker.isRegistrationUiOpen && !registrationActivityLeft) {
                    registrationTracker.registrationUiClosed()
                }
                trackRegistrationPhase(nextState)
                updateMetaAccessState()
            }
        }
        registrationErrorJob = scope.launch {
            Wearables.registrationErrorStream.collect { error ->
                if (_debugMockEnabled.value) return@collect
                // The only point where Meta AI can refuse access (no invite, Developer Mode off). UNAUTHORIZED
                // (DAT 1.1.0) comes without opening Meta AI when the app may not register for this account.
                // A refusal ends the attempt even if Meta AI's screen never opened (UNAUTHORIZED comes in place).
                if (!registrationActivityLeft) registrationTracker.registrationUiClosed()
                handleRegistrationError(error)
            }
        }
        devicesJob = scope.launch {
            Wearables.devices.collect { identifiers ->
                if (_debugMockEnabled.value) return@collect
                updateDevices(identifiers.map { it.toString() }.toSet())
            }
        }
        recordInfo(
            "observers",
            "Attached DAT observers; registration=${Wearables.registrationState.value}, " +
                "devices=${Wearables.devices.value.size}",
        )
    }

    /**
     * DAT names the failure only in its own log ("unspecified reason" covers a cancel, its 30 s timeout and a refusal).
     * Unless Meta AI refused the account, the error waits: one phone reported REGISTERED 6 s after it.
     */
    private fun handleRegistrationError(error: RegistrationError) {
        val elapsedMs = registrationStartedAtMs?.let { SystemClock.elapsedRealtime() - it }
        // DAT's descriptions already start with "registration:"; keep one prefix.
        val description = error.getLocalizedDescription(context).replaceFirst(Regex("^registration:\\s*", RegexOption.IGNORE_CASE), "")
        registrationErrorSettleJob?.cancel()
        _registrationSettling.value = false
        registrationErrorSettleJob = scope.launch {
            val online = InternetRoute.network(context) != null
            val sdkLog = withContext(Dispatchers.IO) { recentSdkLog() }
            val failure = MetaRegistrationFailure.classify(error.name, elapsedMs, online, sdkLog)
            recordWarning(
                "registration",
                "DAT error ${error.name} (\"$description\") -> ${failure ?: "not a failed registration"}; " +
                    "after ${elapsedMs ?: "?"} ms, online=$online, metaAi=${installedMetaAiVersion() ?: "not installed"}",
            )
            if (failure == null) {
                reportFailure("registration", description)
                return@launch
            }
            if (failure.maySettle) {
                _registrationSettling.value = true
                try {
                    val registered = withTimeoutOrNull(MetaRegistrationFailure.SETTLE_MS) {
                        registrationState.first { it == RegistrationState.REGISTERED }
                    }
                    if (registered != null) {
                        recordInfo("registration", "Registered after all; the error is not shown")
                        return@launch
                    }
                } finally {
                    _registrationSettling.value = false
                }
            }
            registrationFailure = failure
            reportFailure("registration", failure.text)
        }
    }

    private fun cancelRegistrationErrorSettle() {
        registrationErrorSettleJob?.cancel()
        registrationErrorSettleJob = null
        _registrationSettling.value = false
    }

    /** This process's log lines since Register was tapped: DAT writes there why a registration ended. */
    private fun recentSdkLog(): List<String> = runCatching {
        if (registrationStartedWallMs == 0L) return emptyList()
        val since = "${registrationStartedWallMs / 1000}.${(registrationStartedWallMs % 1000).toString().padStart(3, '0')}"
        val process = ProcessBuilder("logcat", "-d", "-v", "brief", "--pid=${Process.myPid()}", "-t", since)
            .redirectErrorStream(true).start()
        // Not our own lines: they may quote a failure text.
        process.inputStream.bufferedReader().useLines { lines -> lines.filterNot { TAG in it }.toList() }
    }.getOrDefault(emptyList())

    private fun updateDevices(identifiers: Set<String>) {
        val previousCount = _availableDeviceCount.value
        _availableDeviceCount.value = identifiers.size

        val removed = deviceMetadataJobs.keys - identifiers
        removed.forEach { id ->
            deviceMetadataJobs.remove(id)?.cancel()
            synchronized(diagnosticsLock) {
                devicesMetadata.remove(id)
            }
        }

        listedDeviceIds = identifiers
        chooseDevice()
        updateSelectedDeviceState()
        if (previousCount != identifiers.size) {
            recordInfo(
                "devices",
                "Available DAT devices: ${identifiers.size}; identifiers=${identifiers.joinToString()}",
            )
        }
        updateMetaAccessState()

        val newIdentifiers = identifiers - deviceMetadataJobs.keys
        newIdentifiers.forEach { id ->
            val deviceId = id
            val metadataFlow = Wearables.devicesMetadata.entries
                .firstOrNull { it.key.toString() == deviceId }
                ?.value
            if (metadataFlow == null) {
                recordWarning("devices", "No metadata flow was exposed for DAT device $deviceId")
                return@forEach
            }

            deviceMetadataJobs[deviceId] = scope.launch {
                metadataFlow.collect { metadata ->
                    val previous = synchronized(diagnosticsLock) { devicesMetadata.put(deviceId, metadata) }
                    // Battery and heat change too often for the event buffer; they are logged with the next change.
                    if (previous == null || previous.linkState != metadata.linkState || previous.donState != metadata.donState ||
                        previous.hingeState != metadata.hingeState || previous.compatibility != metadata.compatibility
                    ) {
                        recordInfo("deviceCondition", condition(metadata))
                    }
                    chooseDevice()
                    updateSelectedDeviceState()
                    clearRecoveredError()
                }
            }
        }
    }

    /** The glasses are back or worn again: the message that asked for it goes away by itself. */
    private fun clearRecoveredError() {
        val error = _lastError.value ?: return
        val device = selectedDevice()?.takeIf { it.linkState == LinkState.CONNECTED } ?: return
        val recovered = if ("DEVICE_NOT_WORN" in error) device.donState == DonState.DONNED else LINK_ERRORS.any { it in error }
        if (recovered) {
            recordInfo("recovered", "The glasses are ready again; cleared: $error")
            clearError()
        }
    }

    /** Several pairs can be listed: use the connected one that is worn, unless a session is open. */
    private fun chooseDevice() {
        val previousSelection = selectedDeviceId
        val candidates = synchronized(diagnosticsLock) {
            listedDeviceIds.map { id ->
                val device = devicesMetadata[id]
                MetaDeviceCandidate(
                    id = id,
                    connected = device?.linkState == LinkState.CONNECTED,
                    worn = device?.donState == DonState.DONNED,
                    compatible = device?.compatibility == DeviceCompatibility.COMPATIBLE,
                )
            }
        }
        selectedDeviceId = selectMetaDevice(candidates, previousSelection, busy = session != null || sessionOpening != null)
        if (selectedDeviceId != previousSelection) _cameraPermissionGranted.value = false
    }

    /** What decides whether the camera can start; without the glasses' name. */
    private fun condition(device: Device): String =
        "link=${device.linkState}, worn=${device.donState}, hinge=${device.hingeState}, " +
            "battery=${device.batteryLevel.takeIf { it > 0 }?.let { "$it%" } ?: "unknown"}, charging=${device.chargingState}, " +
            "thermal=${device.thermalLevel}, compatibility=${device.compatibility}"

    private fun updateSelectedDeviceState() {
        if (_debugMockEnabled.value) return
        val previousName = _selectedDeviceName.value
        val previousDisplayCapability = _selectedDeviceIsDisplayCapable.value
        val previousLinkState = _selectedDeviceLinkState.value
        val selected = synchronized(diagnosticsLock) {
            selectedDeviceId?.let { id -> devicesMetadata[id] }
        }
        _selectedDeviceName.value = selected?.name?.takeIf { it.isNotBlank() }
        _selectedDeviceIsDisplayCapable.value = selected?.isDisplayCapable() == true
        if (selected?.linkState != LinkState.CONNECTED) _cameraPermissionGranted.value = false
        _selectedDeviceLinkState.value = selected?.linkState
        // The glasses say they need newer firmware before any session: tell the user now (DAT 1.1.0 reports it in the
        // device metadata; MockDeviceKit's firmware requirement too) instead of only when the camera starts.
        if (selected?.linkState == LinkState.CONNECTED && selected.compatibility == DeviceCompatibility.DEVICE_UPDATE_REQUIRED) {
            if (pendingGlassesUpdate != GlassesUpdate.FIRMWARE || _lastError.value?.contains("firmware update") != true) {
                pendingGlassesUpdate = GlassesUpdate.FIRMWARE
                reportFailure("compatibility", "The Meta wearable requires a firmware update")
            }
        } else if (pendingGlassesUpdate == GlassesUpdate.FIRMWARE && selected?.compatibility == DeviceCompatibility.COMPATIBLE) {
            pendingGlassesUpdate = null
            if (_lastError.value?.contains("firmware update") == true) clearError()
        }
        if (previousName != _selectedDeviceName.value || previousDisplayCapability != _selectedDeviceIsDisplayCapable.value ||
            previousLinkState != _selectedDeviceLinkState.value) {
            recordInfo(
                "deviceSelection",
                "selectedId=${selectedDeviceId ?: "(none)"}, name=${_selectedDeviceName.value ?: "(unknown)"}, " +
                    "displayCapable=${_selectedDeviceIsDisplayCapable.value}, linkState=${_selectedDeviceLinkState.value}",
            )
        }
    }

    /**
     * Opens Meta AI to register CyanBridge. Never while registered or between states: DAT
     * resets `isDevMode` when registration starts, and Meta AI would report ALREADY_REGISTERED.
     */
    fun startRegistration(activity: Activity) {
        if (!requireInitialized()) return
        if (_debugMockEnabled.value) return
        val current = runCatching { Wearables.registrationState.value.toManagerState() }.getOrDefault(_registrationState.value)
        // A stalled REGISTERING is not a registration in progress: Meta AI already returned.
        val phase = if (_registrationStalled.value) com.fersaiyan.cyanbridge.shared.glasses.MetaRegistrationPhase.NOT_REGISTERED
        else current.toMetaRegistrationPhase()
        if (!registrationStore.ageConfirmed) {
            // Terms of Use: 18+. The pairing screen and dashboard ask for it before Register.
            recordWarning("registration", "Not starting registration: the 18+ confirmation is not ticked")
            return
        }
        if (!registrationTracker.beginRegistration(phase)) {
            recordInfo("registration", "Not starting registration while $current")
            return
        }
        if (_registrationStalled.value) recordInfo("registration", "Registering again after a stalled registration")
        clearRegistrationStall()
        cancelRegistrationErrorSettle()
        registrationFailure = null
        clearError()
        registrationStartedAtMs = SystemClock.elapsedRealtime()
        registrationStartedWallMs = System.currentTimeMillis()
        recordInfo(
            "registration",
            "Launching Meta registration UI; setupChoice=${registrationStore.choice}, " +
                "metaAi=${installedMetaAiVersion() ?: "not installed"}, online=${InternetRoute.network(context) != null}",
        )
        registrationActivityLeft = false
        closeTrackerWhenActivityReturns(activity)
        Wearables.startRegistration(activity)
    }

    fun startUnregistration(activity: Activity) {
        if (!requireInitialized()) return
        if (_registrationState.value != RegistrationState.REGISTERED) return
        registrationTracker.beginUnregistration(_registrationState.value.toMetaRegistrationPhase())
        recordInfo("registration", "Launching Meta unregistration UI")
        Wearables.startUnregistration(activity)
    }

    /** The setup choice changed on the pairing screen; it decides the release-channel hints. */
    fun onSetupChoiceChanged() {
        recordInfo("registration", "setupChoice=${registrationStore.choice}")
        updateMetaAccessState()
    }

    /**
     * DAT stores `isDevMode` from Meta AI's activity result, which arrives before the activity
     * resumes. The path is read once the activity that started registration resumes again.
     */
    private fun closeTrackerWhenActivityReturns(activity: Activity) {
        val owner = activity as? LifecycleOwner ?: run {
            registrationTracker.registrationUiClosed()
            return
        }
        owner.lifecycle.addObserver(object : LifecycleEventObserver {
            private var left = false
            override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
                when (event) {
                    Lifecycle.Event.ON_PAUSE -> { left = true; registrationActivityLeft = true }
                    Lifecycle.Event.ON_RESUME -> if (left) finish(source)
                    Lifecycle.Event.ON_DESTROY -> finish(source)
                    else -> Unit
                }
            }

            private fun finish(source: LifecycleOwner) {
                source.lifecycle.removeObserver(this)
                registrationTracker.registrationUiClosed()
                if (_isInitialized.value && !_debugMockEnabled.value) {
                    val state = Wearables.registrationState.value.toManagerState()
                    trackRegistrationPhase(state)
                    if (state == RegistrationState.REGISTERING) scheduleRegistrationStallCheck()
                }
            }
        })
    }

    private fun scheduleRegistrationStallCheck() {
        if (registrationStallJob?.isActive == true) return
        registrationStallJob = scope.launch {
            delay(REGISTRATION_STALL_MS)
            val state = runCatching { Wearables.registrationState.value.toManagerState() }.getOrNull()
            if (state == RegistrationState.REGISTERING && !registrationTracker.isRegistrationUiOpen && !_debugMockEnabled.value) {
                markRegistrationStalled("still REGISTERING after ${REGISTRATION_STALL_MS / 1000} s")
            }
        }
    }

    private fun markRegistrationStalled(detail: String) {
        _registrationStalled.value = true
        reportFailure("registration", "Meta AI returned without finishing registration ($detail)")
    }

    /**
     * Debug builds only: what the stall watchdog does when it fires. MockDeviceKit always answers a registration at
     * once, so a stuck Meta AI cannot be produced there.
     */
    fun simulateRegistrationStallForDebug() {
        check(BuildConfig.DEBUG) { "Debug builds only" }
        markRegistrationStalled("simulated")
    }

    private fun clearRegistrationStall() {
        registrationStallJob?.cancel()
        registrationStallJob = null
        if (_registrationStalled.value) {
            _registrationStalled.value = false
            if (_lastError.value?.startsWith("registration: Meta AI returned without finishing") == true) clearError()
        }
    }

    private fun trackRegistrationPhase(state: RegistrationState) {
        val event = registrationTracker.onPhase(state.toMetaRegistrationPhase()) { runCatching { Wearables.isDevMode }.getOrNull() }
        _registrationPath.value = registrationTracker.recordedPath
        when (event) {
            MetaRegistrationEvent.None -> Unit
            is MetaRegistrationEvent.PathRecorded ->
                recordInfo("registrationPath", "Registered through ${event.path}; setupChoice=${registrationStore.choice}")
            MetaRegistrationEvent.UserUnregistered -> recordInfo("registrationPath", "Unregistered by the user; path cleared")
            MetaRegistrationEvent.DeveloperModeLost -> {
                recordWarning("registrationPath", "Developer Mode registration ended (Developer Mode off or disconnected in Meta AI)")
                MetaRegistrationNotices.developerModeLost(context, registrationStore.choice)
            }
        }
    }


    fun isRegistered(): Boolean = _registrationState.value == RegistrationState.REGISTERED

    fun isCameraReady(): Boolean =
        _isInitialized.value &&
            _registrationState.value == RegistrationState.REGISTERED &&
            _availableDeviceCount.value > 0 && _selectedDeviceLinkState.value == LinkState.CONNECTED

    /** [report] false: an automatic check; not being ready yet is no error to show. */
    suspend fun awaitCameraReady(timeoutMs: Long = 10_000L, report: Boolean = true): Boolean {
        if (isCameraReady()) return true
        val ready = withTimeoutOrNull(timeoutMs) {
            combine(registrationState, availableDeviceCount, selectedDeviceLinkState) { registration, devices, link ->
                registration == RegistrationState.REGISTERED && devices > 0 && link == LinkState.CONNECTED
            }.first { it }
        } == true
        if (!ready && report) {
            val selected = selectedDevice()
            if (isRegistered() && selected != null && (selected.hingeState == HingeState.CLOSED || selected.donState == DonState.DOFFED)) {
                recordWarning("awaitCameraReady", "Not ready after ${timeoutMs}ms; ${condition(selected)}")
                reportFailure("awaitCameraReady", META_NOT_WORN_ERROR)
                return false
            }
            reportFailure(
                "awaitCameraReady",
                "Meta glasses are not ready. Register CyanBridge in Meta AI and keep the glasses connected there " +
                    "(waited ${timeoutMs}ms; initialized=${_isInitialized.value}, " +
                    "registration=${_registrationState.value}, availableDevices=${_availableDeviceCount.value}, " +
                    "link=${_selectedDeviceLinkState.value ?: "(none)"})",
            )
        }
        return ready
    }

    private fun selectedDevice(): Device? = synchronized(diagnosticsLock) { selectedDeviceId?.let { devicesMetadata[it] } }

    /**
     * Waits as long as it takes for the glasses' link, so that a feature goes on by itself when they are back. False
     * when CyanBridge is not registered (any more): only the user can change that.
     */
    suspend fun awaitGlassesWhileRegistered(): Boolean =
        combine(registrationState, availableDeviceCount, selectedDeviceLinkState) { registration, devices, link ->
            when {
                registration != RegistrationState.REGISTERED -> false
                devices > 0 && link == LinkState.CONNECTED -> true
                else -> null
            }
        }.first { it != null } == true

    fun refreshRegistrationState() {
        if (_debugMockEnabled.value) {
            // Don't overwrite mock simulation
            updateMetaAccessState()
            return
        }
        if (_isInitialized.value) {
            _registrationState.value = Wearables.registrationState.value.toManagerState()
            // Re-read Meta AI's path for a settled registration: DAT can report REGISTERED before its dev-mode value
            // settles (seen with MockDeviceKit), and nothing else would read it again.
            if (_registrationState.value == RegistrationState.REGISTERED && !registrationTracker.isRegistrationUiOpen) {
                trackRegistrationPhase(RegistrationState.REGISTERED)
            }
            updateMetaAccessState()
        }
    }

    /**
     * A registration Meta AI started (the user linked CyanBridge from Meta AI, DAT 1.0+): continue it here.
     * Returns true when DAT recognised the intent.
     */
    fun handleMetaAiRegistrationRequest(activity: Activity, intent: android.content.Intent): Boolean {
        if (_debugMockEnabled.value) return false
        if (!_isInitialized.value) initialize()
        if (!_isInitialized.value) return false
        var handled = false
        runCatching {
            Wearables.handleIntent(intent) { request ->
                recordInfo("registrationRequest", "Meta AI started a registration (protocol ${request.protocolVersion}); continuing")
                request.continueRegistration(activity).onFailure { error, _ ->
                    reportFailure("registrationRequest", error.description)
                }
            }.fold(
                onSuccess = { handled = it },
                onFailure = { error, _ -> recordWarning("registrationRequest", "Not a Meta AI registration request: ${error.description}") },
            )
        }.onFailure { recordWarning("registrationRequest", "handleIntent failed: ${it.message}") }
        if (handled) refreshRegistrationState()
        return handled
    }

    /** DAT consumes the callback itself; this only tells the Activity to refresh its UI. */
    fun handleRegistrationCallback(intent: android.content.Intent): Boolean {
        if (!intent.data?.scheme.equals("cyanbridge", ignoreCase = true)) return false
        intent.data?.getQueryParameter("error")?.takeIf { it.isNotBlank() }?.let {
            reportFailure("registrationCallback", it)
        }
        recordInfo("registrationCallback", "Received DAT registration callback: ${intent.data}")
        refreshRegistrationState()
        return true
    }

    fun checkCameraPermission(
        onGranted: () -> Unit,
        onRequestNeeded: () -> Unit,
        onError: (String) -> Unit,
    ) {
        if (_debugMockEnabled.value) { onGranted(); return }
        if (!requireInitialized(onError)) return
        scope.launch {
            // Asking DAT before registration and a connected link only yields NO_DEVICE errors.
            if (!isCameraReady() && !awaitCameraReady()) {
                onError(_lastError.value ?: "cameraPermission: Meta glasses are not ready")
                return@launch
            }
            cameraPermissionMutex.withLock {
                try {
                    val result = withTimeoutOrNull(12_000) {
                        checkMetaCameraPermissionWithRetry {
                            Wearables.checkPermissionStatus(Permission.CAMERA).fold(
                                onSuccess = { status ->
                                    if (status == PermissionStatus.Granted) MetaCameraPermissionCheck.Granted else MetaCameraPermissionCheck.Denied
                                },
                                onFailure = { error, _ -> MetaCameraPermissionCheck.Failed(error, error.description) },
                            )
                        }
                    }
                    when (result) {
                        MetaCameraPermissionCheck.Granted -> { recordCameraPermissionResult(true); onGranted() }
                        MetaCameraPermissionCheck.Denied -> { recordCameraPermissionResult(false); onRequestNeeded() }
                        is MetaCameraPermissionCheck.Failed -> onError(reportFailure("cameraPermission", result.message))
                        null -> onError(reportFailure("cameraPermission", "Timed out checking glasses camera access. Reconnect the glasses in Meta AI and try again."))
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    onError(reportFailure("cameraPermission", error.message ?: "Unable to check glasses camera access", error))
                }
            }
        }
    }

    fun recordCameraPermissionResult(granted: Boolean) {
        _cameraPermissionGranted.value = granted
        recordInfo("cameraPermission", "DAT camera permission status=${if (granted) "Granted" else "Denied"}")
        // A recovered permission check must not leave the old failure latched in setup.
        if (_lastError.value?.startsWith("cameraPermission:") == true) clearError()
    }

    fun startSession(onSuccess: () -> Unit, onError: (String) -> Unit) {
        // Debug mock bypasses DAT hardware
        if (_debugMockEnabled.value) {
            if (_deviceSessionState.value == DeviceSessionState.STARTED) { onSuccess(); return }
            val lease = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.META_CAMERA)
            if (lease == null && metaCameraLease == null) {
                onError(reportFailure("startSession", "Another glasses transport is currently active"))
                return
            }
            if (lease != null) metaCameraLease = lease
            _deviceSessionState.value = DeviceSessionState.STARTED
            recordInfo("startSession", "Debug mock session STARTED")
            onSuccess()
            return
        }
        if (!requireInitialized(onError)) return
        if (_registrationState.value != RegistrationState.REGISTERED) {
            onError(reportFailure("startSession", "Meta AI registration is required"))
            return
        }
        if (_availableDeviceCount.value == 0) {
            onError(reportFailure("startSession", "No compatible Meta wearable is available"))
            return
        }
        if (_selectedDeviceLinkState.value != LinkState.CONNECTED) {
            onError(reportFailure("startSession", "Meta glasses are not connected. Power on and unfold them, reconnect in Meta AI, then try again."))
            return
        }
        when (selectedDeviceId?.let { devicesMetadata[it]?.compatibility }) {
            DeviceCompatibility.DEVICE_UPDATE_REQUIRED -> {
                pendingGlassesUpdate = GlassesUpdate.FIRMWARE
                onError(reportFailure("startSession", "The Meta wearable requires a firmware update"))
                return
            }
            DeviceCompatibility.SDK_UPDATE_REQUIRED -> {
                onError(reportFailure("startSession", "The Meta wearable requires a newer DAT SDK"))
                return
            }
            else -> Unit
        }
        if (sessionOpening != null || session != null &&
            _deviceSessionState.value !in setOf(DeviceSessionState.IDLE, DeviceSessionState.STOPPED)
        ) {
            if (_deviceSessionState.value == DeviceSessionState.STARTED) onSuccess()
            return
        }

        val lease = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.META_CAMERA)
        if (lease == null) {
            onError(reportFailure("startSession", "Another glasses transport is currently active"))
            return
        }
        metaCameraLease = lease

        clearError()
        openSession(SessionOpening(onSuccess, onError).also { sessionOpening = it })
    }

    /** Creates and starts one DAT session for [opening]; also the retries, since a stopped session cannot restart. */
    private fun openSession(opening: SessionOpening) {
        recordInfo(
            "startSession",
            "Creating DAT session for selectedDevice=${selectedDeviceId ?: "(automatic)"}, " +
                "name=${_selectedDeviceName.value ?: "(unknown)"}, retry=${opening.retries}",
        )
        _deviceSessionState.value = DeviceSessionState.STARTING
        val selector = selectedDeviceId
            ?.let(::DeviceIdentifier)
            ?.let(::SpecificDeviceSelector)
            ?: AutoDeviceSelector()
        Wearables.createSession(selector).fold(
            onSuccess = { newSession ->
                session = newSession
                observeSession(newSession, opening)
                newSession.start()
            },
            onFailure = { error, _ -> retryOrFail(opening, "createSession", error, previous = null) },
        )
    }

    private fun observeSession(currentSession: DeviceSession, opening: SessionOpening) {
        sessionStateJob?.cancel()
        sessionErrorJob?.cancel()
        var started = false
        // This session's end was handled (error shown or retry planned).
        var settled = false
        sessionStateJob = scope.launch {
            currentSession.state.collect { state ->
                val nextState = state.toManagerState()
                val previousState = _deviceSessionState.value
                // While a new session is planned the old one's STOPPING/STOPPED is not the caller's state.
                if (!opening.retryPending) _deviceSessionState.value = nextState
                if (previousState != nextState) {
                    recordInfo("sessionState", "$previousState -> $nextState")
                }
                when (state) {
                    DatDeviceSessionState.STARTED -> {
                        if (!started) {
                            started = true
                            sessionOpening = null
                            lastSessionError = null
                            // The camera session works, so the glasses app is new enough.
                            if (pendingGlassesUpdate == GlassesUpdate.GLASSES_APP) pendingGlassesUpdate = null
                            opening.onStarted()
                        }
                    }
                    DatDeviceSessionState.STOPPED -> {
                        stopStreamInternal()
                        stopDisplayInternal()
                        session = null
                        if (started) {
                            releaseMetaCameraLease()
                            _deviceSessionState.value = DeviceSessionState.IDLE
                        } else if (!settled) {
                            // The reason comes just after STOPPED: do not hide it behind a general message.
                            launch {
                                delay(MetaSessionRecovery.STOP_REASON_WAIT_MS)
                                if (!settled && sessionOpening === opening) {
                                    settled = true
                                    failOpening(opening, reportFailure("session", SESSION_STOPPED_TEXT))
                                }
                            }
                        } else if (!opening.retryPending) {
                            releaseMetaCameraLease()
                            _deviceSessionState.value = DeviceSessionState.IDLE
                        }
                    }
                    else -> Unit
                }
            }
        }
        sessionErrorJob = scope.launch {
            currentSession.errors.collect { error ->
                if (error in NON_BLOCKING_SESSION_ERRORS) {
                    recordWarning("session", "Non-blocking DAT session warning ${error.name}: ${error.description}")
                    return@collect
                }
                if (started) {
                    lastSessionError = error
                    opening.onError(reportFailure("session", sessionErrorMessage(error)))
                    currentSession.stop()
                    return@collect
                }
                if (settled) {
                    recordWarning("session", "Later DAT session error ${error.name}: ${error.description}")
                    return@collect
                }
                settled = true
                retryOrFail(opening, "session", error, previous = currentSession)
                currentSession.stop()
            }
        }
    }

    /** A new session for a failure that can pass by itself ([MetaSessionRecovery]); every other one is reported at once. */
    private fun retryOrFail(opening: SessionOpening, operation: String, error: DeviceSessionError, previous: DeviceSession?) {
        lastSessionError = error
        val delayMs = if (opening.cancelled) null else MetaSessionRecovery.retryDelayMs(error.name, opening.retries)
        if (delayMs == null || !isRegistered()) {
            failOpening(opening, reportFailure(operation, sessionErrorMessage(error)))
            return
        }
        opening.retries++
        opening.retryPending = true
        _deviceSessionState.value = DeviceSessionState.STARTING
        recordWarning(
            operation,
            "Temporary DAT session error ${error.name}; new session ${opening.retries}/${MetaSessionRecovery.maxRetries} in $delayMs ms",
        )
        sessionRetryJob?.cancel()
        sessionRetryJob = scope.launch {
            delay(delayMs)
            withTimeoutOrNull(SESSION_CLOSE_WAIT_MS) { previous?.state?.first { it == DatDeviceSessionState.STOPPED } }
            val ready = withTimeoutOrNull(MetaSessionRecovery.LINK_WAIT_MS) { awaitGlassesWhileRegistered() } == true
            opening.retryPending = false
            // The old session's observers go first: a late STOPPED must not end the new session.
            sessionStateJob?.cancel()
            session = null
            if (ready) openSession(opening) else failOpening(opening, reportFailure(operation, sessionErrorMessage(error)))
        }
    }

    /** Ends a request that never started: the transport is free again before the caller hears about it. */
    private fun failOpening(opening: SessionOpening, message: String) {
        if (sessionOpening !== opening) return
        sessionOpening = null
        if (session == null) {
            releaseMetaCameraLease()
            _deviceSessionState.value = DeviceSessionState.IDLE
        }
        opening.onError(message)
    }

    /** The last blocking session error since a session started, for [capturePhotoOnce]'s own retry. */
    @Volatile private var lastSessionError: DeviceSessionError? = null

    /** DAT's description plus what CyanBridge can offer; update errors also arm [openGlassesUpdate]. */
    private fun sessionErrorMessage(error: DeviceSessionError): String = when (error) {
        DeviceSessionError.DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED -> {
            pendingGlassesUpdate = GlassesUpdate.GLASSES_APP
            "The glasses app needs an update in Meta AI (DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED)"
        }
        DeviceSessionError.DEVICE_NOT_WORN -> META_NOT_WORN_ERROR
        DeviceSessionError.NOT_REGISTERED -> META_REGISTRATION_LOST_ERROR
        DeviceSessionError.INSUFFICIENT_SDK_VERSION ->
            "The installed glasses firmware requires a newer Meta DAT SDK (sdk update, INSUFFICIENT_SDK_VERSION)"
        // Seen as UNEXPECTED_ERROR when Developer Mode was turned off meanwhile: the user has to register again.
        else -> if (isRegistered()) "${error.description} (${error.name})" else META_REGISTRATION_LOST_ERROR
    }

    /**
     * Opens Meta AI's update page for [update] (DAT 1.1.0 navigation); by default the one the glasses asked for.
     * Returns an error message, or null when Meta AI opened.
     */
    fun openGlassesUpdate(activity: Activity, update: GlassesUpdate = neededGlassesUpdate()): String? {
        if (!requireInitialized()) return "Meta Wearables DAT is not initialized"
        recordInfo("glassesUpdate", "Opening Meta AI for $update")
        val result = when (update) {
            GlassesUpdate.FIRMWARE -> Wearables.openFirmwareUpdate(activity)
            GlassesUpdate.GLASSES_APP -> Wearables.openDATGlassesAppUpdate(activity)
        }
        var failure: String? = null
        result.fold(
            onSuccess = { glassesUpdateOpened = true },
            onFailure = { error, _ -> failure = reportFailure("glassesUpdate", error.description) },
        )
        return failure
    }

    private fun neededGlassesUpdate(): GlassesUpdate = pendingGlassesUpdate
        ?: if (_lastError.value?.contains("firmware update") == true) GlassesUpdate.FIRMWARE else GlassesUpdate.GLASSES_APP

    /** Whether the user is back from Meta AI's update page; true once per opened page. */
    fun consumeGlassesUpdateOpened(): Boolean = glassesUpdateOpened.also { glassesUpdateOpened = false }

    /**
     * After Meta AI's update page: DAT has no "update finished" signal, so a short session tells whether the glasses
     * work now. [onResult] gets false with the reason in [lastError] (still outdated, not worn, not connected).
     */
    fun checkAfterGlassesUpdate(onResult: (Boolean) -> Unit) {
        if (_debugMockEnabled.value || !isRegistered()) { onResult(false); return }
        scope.launch {
            // Installing the glasses app can drop the link for a moment.
            if (!awaitCameraReady(GLASSES_UPDATE_LINK_WAIT_MS)) { onResult(false); return@launch }
            if (_deviceSessionState.value != DeviceSessionState.IDLE) { onResult(_deviceSessionState.value == DeviceSessionState.STARTED); return@launch }
            recordInfo("glassesUpdate", "Back from Meta AI; checking the glasses with a new session")
            startSession(onSuccess = { stopSession(); onResult(true) }, onError = { onResult(false) })
        }
    }

    fun stopSession() {
        stopStreamInternal()
        stopDisplayInternal()
        val opening = sessionOpening
        val retryWasPending = opening?.retryPending == true
        opening?.cancelled = true
        opening?.retryPending = false
        sessionRetryJob?.cancel()
        sessionRetryJob = null
        val currentSession = session
        if (currentSession == null) {
            releaseMetaCameraLease()
            _deviceSessionState.value = DeviceSessionState.IDLE
            opening?.let { failOpening(it, "session: $SESSION_STOPPED_TEXT") }
            return
        }
        _deviceSessionState.value = DeviceSessionState.STOPPING
        currentSession.stop()
        // The failed session was already handled, so nothing else would answer the caller.
        if (opening != null && retryWasPending) failOpening(opening, "session: $SESSION_STOPPED_TEXT")
    }

    fun startStreaming(
        onFrame: (Bitmap) -> Unit,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        if (_debugMockEnabled.value) {
            if (_deviceSessionState.value != DeviceSessionState.STARTED) {
                onError(reportFailure("startStreaming", "Start a Meta device session first"))
                return
            }
            if (_streamState.value == StreamState.STREAMING) { onSuccess(); return }
            clearError()
            recordInfo("startStreaming", "Debug mock stream STREAMING")
            streamFrameHandler = onFrame
            _streamState.value = StreamState.STREAMING
            _isStreaming.value = true
            // Deliver a fake frame so UI shows something
            videoJob?.cancel()
            videoJob = scope.launch(Dispatchers.Default) {
                val fake = createDebugMockBitmap()
                withContext(Dispatchers.Main.immediate) { onFrame(fake) }
            }
            onSuccess()
            return
        }
        if (!requireInitialized(onError)) return
        val currentSession = session
        if (currentSession == null || _deviceSessionState.value != DeviceSessionState.STARTED) {
            onError(reportFailure("startStreaming", "Start a Meta device session first"))
            return
        }
        if (stream != null) {
            if (_streamState.value == StreamState.STREAMING) onSuccess()
            return
        }

        clearError()
        recordInfo("startStreaming", "Adding DAT camera quality=MEDIUM frameRate=24")
        streamFrameHandler = onFrame
        streamStartedHandler = onSuccess
        _streamState.value = StreamState.STARTING

        // DAT 0.9+: the camera capability owns the hardware; its stream carries frames and photos.
        currentSession.addCamera(
            StreamConfiguration(videoQuality = VideoQuality.MEDIUM, frameRate = 24),
        ).fold(
            onSuccess = { newCamera ->
                camera = newCamera
                val newStream = newCamera.stream
                stream = newStream
                observeStream(newStream, onError)
                newStream.start().onFailure { error, _ ->
                    handleStreamFailure(error.description, onError)
                }
            },
            onFailure = { error, _ ->
                _streamState.value = StreamState.STOPPED
                onError(reportFailure("addCamera", sessionErrorMessage(error)))
            },
        )
    }

    private fun observeStream(currentStream: Stream, onError: (String) -> Unit) {
        streamStateJob?.cancel()
        streamErrorJob?.cancel()
        videoJob?.cancel()

        streamStateJob = scope.launch {
            var startedTransition = false
            currentStream.state.collect { state ->
                // DAT starts a newly added stream in STOPPED. It is not a terminal
                // event until this stream has actually begun starting; stopping it
                // here closes the stream before start() can open the camera.
                if (state == DatStreamState.STOPPED && !startedTransition) return@collect
                if (state != DatStreamState.STOPPED) startedTransition = true
                val nextState = state.toManagerState()
                val previousState = _streamState.value
                _streamState.value = nextState
                _isStreaming.value = state == DatStreamState.STREAMING
                if (previousState != nextState) {
                    recordInfo("streamState", "$previousState -> $nextState")
                }
                if (state == DatStreamState.STREAMING) {
                    streamStartedHandler?.invoke()
                    streamStartedHandler = null
                }
                if (state == DatStreamState.STOPPED || state == DatStreamState.CLOSED) {
                    val stoppedBeforeReady = streamStartedHandler != null
                    stopStreamInternal()
                    if (stoppedBeforeReady) onError(reportFailure("stream", "Meta camera stream closed before becoming ready. Reconnect the glasses in Meta AI and check camera authorization, then try again."))
                }
            }
        }
        streamErrorJob = scope.launch {
            currentStream.errorStream.collect { error ->
                val message = error.getLocalizedDescription(context)
                if (error == StreamError.STREAM_ERROR) {
                    recordWarning("stream", "Non-terminal DAT stream error: $message")
                } else if (error in STREAM_PAUSE_ERRORS) {
                    recordWarning("stream", "Glasses paused the stream (${error.name}): $message")
                } else {
                    handleStreamFailure(message, onError)
                }
            }
        }
        videoJob = scope.launch(Dispatchers.Default) {
            var firstFrame = true
            currentStream.videoStream.collect { frame ->
                if (firstFrame) {
                    recordInfo("videoFrame", "First DAT frame ${frame.width}x${frame.height}, bytes=${frame.buffer.remaining()}, compressed=${frame.isCompressed}, codecConfig=${frame.isCodecConfig}")
                    firstFrame = false
                }
                if (frame.isCompressed || frame.isCodecConfig) return@collect
                val bitmap = YuvToBitmapConverter.convert(frame)
                if (bitmap != null) {
                    withContext(Dispatchers.Main.immediate) {
                        streamFrameHandler?.invoke(bitmap)
                    }
                }
            }
        }
    }

    private fun handleStreamFailure(message: String, onError: (String) -> Unit) {
        onError(reportFailure("stream", message))
        stopStreamInternal()
    }

    fun stopStreaming() {
        stopStreamInternal()
    }

    private fun stopStreamInternal() {
        videoJob?.cancel()
        videoJob = null
        streamErrorJob?.cancel()
        streamErrorJob = null
        streamStateJob?.cancel()
        streamStateJob = null
        streamStartedHandler = null
        streamFrameHandler = null
        stream?.stop()
        stream = null
        camera?.let { attached ->
            attached.stop()
            session?.removeCamera()
        }
        camera = null
        _isStreaming.value = false
        _streamState.value = StreamState.STOPPED
    }

    private fun createDebugMockBitmap(): Bitmap {
        // 640x480 gray bitmap with "MOCK" text approximation (simple checker)
        val w = 640
        val h = 480
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if ((x / 40 + y / 40) % 2 == 0) 0xFF808080.toInt() else 0xFFB0B0B0.toInt()
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun createDebugMockPhoto(): CapturedPhoto {
        val bmp = createDebugMockBitmap()
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        bmp.recycle()
        val bytes = out.toByteArray()
        // Persist to MediaStore for gallery consistency
        return runCatching {
            // Use same MediaStore logic as real persistPhoto but inline to avoid duplication
            val displayName = "Mock_Meta_${System.currentTimeMillis()}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/CyanBridge")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
            val uri = context.contentResolver.insert(collection, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri).use { o -> o?.write(bytes) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                }
            }
            CapturedPhoto(bytes = bytes, mimeType = "image/jpeg", uri = uri)
        }.getOrElse { CapturedPhoto(bytes = bytes, mimeType = "image/jpeg", uri = null) }
    }

    fun capturePhoto(onSuccess: (CapturedPhoto) -> Unit, onError: (String) -> Unit) {
        if (_debugMockEnabled.value) {
            if (_streamState.value != StreamState.STREAMING) {
                onError(reportFailure("capturePhoto", "Camera stream is not active"))
                return
            }
            scope.launch {
                val photo = createDebugMockPhoto()
                _lastCapturedPhoto.value = photo
                recordInfo("capturePhoto", "Debug mock photo mime=${photo.mimeType}, bytes=${photo.bytes.size}")
                onSuccess(photo)
            }
            return
        }
        if (!requireInitialized(onError)) return
        val currentStream = stream
        if (currentStream == null || _streamState.value != StreamState.STREAMING) {
            onError(reportFailure("capturePhoto", "Camera stream is not active"))
            return
        }

        scope.launch {
            // DatResult.fold is not inline since DAT 0.9 (Java-visible type): persist outside its lambdas.
            var captured: PhotoData? = null
            currentStream.capturePhoto().fold(
                onSuccess = { data -> captured = data },
                onFailure = { error, _ -> onError(reportFailure("capturePhoto", error.description)) },
            )
            val data = captured ?: return@launch
            runCatching { persistPhoto(data) }
                .onSuccess { photo ->
                    _lastCapturedPhoto.value = photo
                    recordInfo(
                        "capturePhoto",
                        "Captured photo mime=${photo.mimeType}, bytes=${photo.bytes.size}, uri=${photo.uri}",
                    )
                    onSuccess(photo)
                }
                .onFailure { error ->
                    onError(reportFailure("persistPhoto", error.message ?: "Unable to save captured photo", error))
                }
        }
    }

    /**
     * Captures one fresh photo through the shared DAT session. This is intended for
     * background plugins; it never opens a second session and releases resources it
     * had to start after the one-shot completes.
     */
    suspend fun capturePhotoOnce(timeoutMs: Long = 20_000L): CapturedPhoto = captureMutex.withLock {
        val hadSession = _deviceSessionState.value == DeviceSessionState.STARTED && (session != null || _debugMockEnabled.value)
        val hadStream = _streamState.value == StreamState.STREAMING && (stream != null || _debugMockEnabled.value)
        try {
            withTimeout(timeoutMs) {
                lastSessionError = null
                if (!hadSession) awaitSession()
                try {
                    photoFromSession(hadStream)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: IllegalStateException) {
                    // The session broke off after it had started; a preview's session is its owner's to reopen.
                    val reason = lastSessionError
                    if (hadSession || !MetaSessionRecovery.isTemporary(reason?.name)) throw error
                    recordWarning("capturePhotoOnce", "Session ended (${reason?.name}); trying once more with a new one")
                    withContext(Dispatchers.Main.immediate) { stopStreaming(); stopSession() }
                    deviceSessionState.first { it == DeviceSessionState.IDLE }
                    awaitSession()
                    photoFromSession(streamRuns = false)
                }
            }
        } catch (error: Throwable) {
            reportFailure(
                "capturePhotoOnce",
                "${if (error is CancellationException) "Cancelled or timed out" else "Failed"}: " +
                    (error.message?.takeIf { it.isNotBlank() } ?: "No error message was provided"),
                error,
            )
            throw error
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) {
                if (!hadStream) stopStreaming()
                if (!hadSession) stopSession()
            }
        }
    }

    /** A photo from the running session; fails with the session's own error instead of waiting for the timeout. */
    private suspend fun photoFromSession(streamRuns: Boolean): CapturedPhoto = coroutineScope {
        val sessionEnd = launch {
            deviceSessionState.first { it == DeviceSessionState.IDLE || it == DeviceSessionState.STOPPED }
            delay(MetaSessionRecovery.STOP_REASON_WAIT_MS)
            throw IllegalStateException(_lastError.value ?: "session: The Meta session ended before the photo")
        }
        try {
            if (!streamRuns) awaitStream()
            awaitPhoto()
        } finally {
            sessionEnd.cancel()
        }
    }

    private suspend fun awaitSession() {
        suspendCancellableCoroutine<Unit> { continuation ->
            scope.launch {
                startSession(
                    onSuccess = {
                        if (continuation.isActive) continuation.resume(Unit)
                    },
                    onError = { error ->
                        if (continuation.isActive) {
                            continuation.resumeWithException(IllegalStateException(error))
                        }
                    },
                )
            }
        }
    }

    private suspend fun awaitStream() {
        suspendCancellableCoroutine<Unit> { continuation ->
            scope.launch {
                startStreaming(
                    onFrame = {},
                    onSuccess = {
                        if (continuation.isActive) continuation.resume(Unit)
                    },
                    onError = { error ->
                        if (continuation.isActive) {
                            continuation.resumeWithException(IllegalStateException(error))
                        }
                    },
                )
            }
        }
    }

    private suspend fun awaitPhoto(): CapturedPhoto {
        return suspendCancellableCoroutine { continuation ->
            scope.launch {
                capturePhoto(
                    onSuccess = { photo ->
                        if (continuation.isActive) continuation.resume(photo)
                    },
                    onError = { error ->
                        if (continuation.isActive) {
                            continuation.resumeWithException(IllegalStateException(error))
                        }
                    },
                )
            }
        }
    }

    private suspend fun persistPhoto(data: PhotoData): CapturedPhoto = withContext(Dispatchers.IO) {
        val bytes: ByteArray
        val mimeType: String
        val extension: String
        when (data) {
            is PhotoData.Bitmap -> {
                val output = ByteArrayOutputStream()
                check(data.bitmap.compress(Bitmap.CompressFormat.JPEG, 95, output)) {
                    "Unable to encode captured photo"
                }
                bytes = output.toByteArray()
                mimeType = "image/jpeg"
                extension = "jpg"
            }
            is PhotoData.HEIC -> {
                val buffer = data.data.duplicate()
                bytes = ByteArray(buffer.remaining()).also(buffer::get)
                mimeType = "image/heic"
                extension = "heic"
            }
        }

        val displayName = "Meta_${System.currentTimeMillis()}.$extension"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DCIM}/CyanBridge",
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val uri = context.contentResolver.insert(collection, values)
        if (uri != null) {
            try {
                context.contentResolver.openOutputStream(uri).use { output ->
                    checkNotNull(output) { "Unable to open MediaStore output" }
                    output.write(bytes)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                        null,
                        null,
                    )
                }
            } catch (error: Throwable) {
                context.contentResolver.delete(uri, null, null)
                throw error
            }
        } else {
            Log.w(TAG, "MediaStore did not accept captured photo")
        }
        CapturedPhoto(bytes = bytes, mimeType = mimeType, uri = uri)
    }

    /** Writes a DAT photo in a format accepted by the local and cloud vision pipelines. */
    suspend fun savePhotoForProcessing(photo: CapturedPhoto, namePrefix: String): File {
        return try {
            withContext(Dispatchers.IO) {
                val outputDirectory = context.getExternalFilesDir(Environment.DIRECTORY_DCIM) ?: context.filesDir
                outputDirectory.mkdirs()
                val safePrefix = namePrefix.replace(Regex("[^A-Za-z0-9_-]"), "_")
                val file = File(outputDirectory, "${safePrefix}_${System.currentTimeMillis()}.jpg")

                if (photo.mimeType.equals("image/heic", ignoreCase = true)) {
                    val bitmap = BitmapFactory.decodeByteArray(photo.bytes, 0, photo.bytes.size)
                        ?: error("Unable to decode Meta HEIC photo")
                    try {
                        file.outputStream().use { output ->
                            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, output)) {
                                "Unable to encode Meta photo"
                            }
                        }
                    } finally {
                        bitmap.recycle()
                    }
                } else {
                    file.writeBytes(photo.bytes)
                }
                file
            }
        } catch (error: Throwable) {
            reportFailure(
                "savePhotoForProcessing",
                error.message ?: "Unable to save Meta photo for processing",
                error,
            )
            throw error
        }
    }

    fun startDisplay(onSuccess: () -> Unit, onError: (String) -> Unit) {
        if (!requireInitialized(onError)) return
        if (!_selectedDeviceIsDisplayCapable.value) {
            onError(reportFailure("startDisplay", "Selected Meta wearable does not expose a display"))
            return
        }
        val currentSession = session
        if (currentSession == null || _deviceSessionState.value != DeviceSessionState.STARTED) {
            onError(reportFailure("startDisplay", "Start a Meta device session first"))
            return
        }
        if (display != null) {
            if (_isDisplayActive.value) onSuccess()
            return
        }

        displayStartedHandler = onSuccess
        recordInfo("startDisplay", "Adding DAT display")
        currentSession.addDisplay().fold(
            onSuccess = { newDisplay ->
                display = newDisplay
                observeDisplay(newDisplay)
            },
            onFailure = { error, _ ->
                displayStartedHandler = null
                onError(reportFailure("addDisplay", error.description))
            },
        )
    }

    private fun observeDisplay(newDisplay: Display) {
        displayStateJob?.cancel()
        displayStateJob = scope.launch {
            var startedTransition = false
            newDisplay.state.collect { state ->
                // addDisplay starts asynchronously; its initial STOPPED state
                // must not close the display before DAT begins starting it.
                if (state == DisplayState.STOPPED && !startedTransition) return@collect
                if (state != DisplayState.STOPPED) startedTransition = true
                _isDisplayActive.value = state == DisplayState.STARTED
                if (state == DisplayState.STARTED) {
                    displayStartedHandler?.invoke()
                    displayStartedHandler = null
                }
                if (state == DisplayState.STOPPED || state == DisplayState.CLOSED) {
                    stopDisplayInternal()
                }
            }
        }
    }

    fun stopDisplay() {
        stopDisplayInternal()
    }

    private fun stopDisplayInternal() {
        displayStateJob?.cancel()
        displayStateJob = null
        displayStartedHandler = null
        display?.stop()
        display = null
        _isDisplayActive.value = false
    }

    private fun requireInitialized(onError: ((String) -> Unit)? = null): Boolean {
        if (_isInitialized.value) return true
        val message = "Meta Wearables DAT is not initialized"
        val detail = reportFailure("requireInitialized", message)
        onError?.invoke(detail)
        return false
    }

    private fun clearError() {
        _lastError.value = null
        updateMetaAccessState()
    }

    private fun releaseMetaCameraLease() {
        metaCameraLease?.let { lease -> GlassesSessionCoordinator.release(lease) }
        metaCameraLease = null
    }

    fun reportExternalError(operation: String, message: String): String =
        reportFailure(operation, message)

    fun diagnosticsSnapshot(): String {
        val readiness = datReadiness()
        val events = synchronized(diagnosticsLock) {
            diagnosticEvents.joinToString(separator = "\n")
        }
        return buildString {
            appendLine("debugMockEnabled=${_debugMockEnabled.value}")
            appendLine("initialized=${_isInitialized.value}")
            appendLine("sdkDeveloperMode=${runCatching { Wearables.isDevMode }.getOrDefault(false)}")
            appendLine("developerConfiguration=${readiness.developerConfiguration}")
            appendLine("setupChoice=${runCatching { registrationStore.choice }.getOrNull()}")
            appendLine("registrationPath=${runCatching { registrationStore.path }.getOrNull()}")
            appendLine("metaAiInstalled=${readiness.metaAiInstalled}")
            appendLine("bluetoothPermissionGranted=${readiness.bluetoothPermissionGranted}")
            appendLine("bluetoothEnabled=${readiness.bluetoothEnabled}")
            appendLine("bondedDeviceCount=${readiness.bondedDeviceCount ?: "(unavailable)"}")
            appendLine("bondedMetaDeviceCount=${readiness.bondedMetaDeviceCount ?: "(unavailable)"}")
            appendLine("bondedMetaByNameOnly=${readiness.bondedMetaByNameOnly}")
            appendLine("datSdkVersion=${BuildConfig.META_DAT_SDK_VERSION}")
            appendLine("simulatedEnvironment=${simulatedEnvironment ?: "off"}")
            appendLine("registration=${_registrationState.value}")
            appendLine("metaAccessState=${_metaAccessState.value}")
            appendLine("metaAiVersion=${installedMetaAiVersion() ?: "(not installed)"}")
            appendLine("registrationFailure=${registrationFailure ?: "(none)"}")
            appendLine("registrationStalled=${_registrationStalled.value}")
            appendLine("pendingGlassesUpdate=${pendingGlassesUpdate ?: "(none)"}")
            appendLine("availableDeviceCount=${_availableDeviceCount.value}")
            appendLine("selectedDeviceId=${selectedDeviceId ?: "(none)"}")
            appendLine("selectedDeviceName=${_selectedDeviceName.value ?: "(unknown)"}")
            appendLine("selectedDeviceLinkState=${_selectedDeviceLinkState.value ?: "(unknown)"}")
            appendLine("cameraPermissionGranted=${_cameraPermissionGranted.value}")
            val compatibility = synchronized(diagnosticsLock) {
                selectedDeviceId?.let { devicesMetadata[it]?.compatibility } ?: "(unknown)"
            }
            appendLine("selectedDeviceCompatibility=$compatibility")
            appendLine("selectedDeviceDisplayCapable=${_selectedDeviceIsDisplayCapable.value}")
            appendLine("selectedDeviceCondition=${selectedDevice()?.let(::condition) ?: "(unknown)"}")
            appendLine("session=${_deviceSessionState.value}")
            appendLine("stream=${_streamState.value}")
            appendLine("displayActive=${_isDisplayActive.value}")
            appendLine("lastError=${_lastError.value ?: "(none)"}")
            appendLine("setupGuidance=${registrationGuidance(readiness) ?: "(none)"}")
            appendLine("recentEvents:")
            append(events.ifBlank { "(none)" })
        }
    }

    fun registrationGuidance(): String? = registrationGuidance(datReadiness())

    fun installedMetaAiPackageName(): String? = META_AI_PACKAGES.firstOrNull { packageName ->
        runCatching { context.packageManager.getPackageInfo(packageName, 0) }.isSuccess
    }

    /** "package versionName (versionCode)", for support reports: some registration failures depend on the version. */
    private fun installedMetaAiVersion(): String? = installedMetaAiPackageName()?.let { name ->
        runCatching { context.packageManager.getPackageInfo(name, 0) }.getOrNull()?.let { "$name ${it.versionName} (${it.longVersionCode})" }
    }

    fun isMetaAiInstalled(): Boolean = simulatedEnvironment?.metaAiInstalled ?: (installedMetaAiPackageName() != null)

    /** Whether a bonded device is Meta glasses (service UUID or default name); null without Bluetooth access. */
    fun metaGlassesBondedToPhone(): Boolean? = datReadiness().bondedMetaDeviceCount?.let { it > 0 }

    private fun registrationGuidance(readiness: MetaDatReadiness): String? {
        if (isRegistered() && _availableDeviceCount.value > 0 && _selectedDeviceLinkState.value != LinkState.CONNECTED) {
            return "Meta registration is complete, but the glasses are disconnected or still connecting. Power them on, unfold them, and confirm they are connected in Meta AI, then return here."
        }
        return metaDatSetupGuidance(
            registrationState = _registrationState.value,
            availableDeviceCount = _availableDeviceCount.value,
            readiness = readiness,
            registrationFailure = registrationFailure,
            registrationStalled = _registrationStalled.value,
        )
    }

    private fun datReadiness(): MetaDatReadiness {
        simulatedEnvironment?.let { simulated ->
            return MetaDatReadiness(
                metaAiInstalled = simulated.metaAiInstalled,
                bluetoothPermissionGranted = true,
                bluetoothEnabled = true,
                bondedDeviceCount = simulated.bondedMetaGlasses,
                bondedMetaDeviceCount = simulated.bondedMetaGlasses,
                developerConfiguration = BuildConfig.META_DAT_DEVELOPER_CONFIGURATION,
                developerModeChosen = runCatching { registrationStore.choice == MetaSetupChoice.DEVELOPER_MODE }.getOrDefault(false),
            )
        }
        val bluetoothPermissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        val bondedDevices = if (bluetoothPermissionGranted) {
            runCatching { adapter?.bondedDevices }.getOrNull()
        } else {
            null
        }
        // DAT's own check is the Meta glasses service in the bond's cached SDP list; that cache can miss it
        // (log_mx5h9t7v: 34 bonds, none counted), so default glasses names count too.
        var byNameOnly = 0
        val bondedMetaDevices = bondedDevices?.count { device ->
            val byUuid = runCatching {
                device.uuids?.any { parcelUuid ->
                    parcelUuid.uuid.toString().equals(META_DAT_SERVICE_UUID, ignoreCase = true)
                } == true
            }.getOrDefault(false)
            val byName = !byUuid && runCatching { BleDeviceClassifier.isMetaGlassesName(device.name) }.getOrDefault(false)
            if (byName) byNameOnly++
            byUuid || byName
        }
        return MetaDatReadiness(
            metaAiInstalled = isMetaAiInstalled(),
            bluetoothPermissionGranted = bluetoothPermissionGranted,
            bluetoothEnabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false),
            bondedDeviceCount = bondedDevices?.size,
            bondedMetaDeviceCount = bondedMetaDevices,
            bondedMetaByNameOnly = byNameOnly,
            developerConfiguration = BuildConfig.META_DAT_DEVELOPER_CONFIGURATION,
            developerModeChosen = runCatching { registrationStore.choice == MetaSetupChoice.DEVELOPER_MODE }.getOrDefault(false),
        )
    }

    private fun reportFailure(operation: String, message: String, throwable: Throwable? = null): String {
        val detail = "$operation: ${message.ifBlank { "Unknown DAT error" }}"
        _lastError.value = detail
        updateMetaAccessState()
        recordDiagnostic("ERROR", operation, detail)
        Log.e(TAG, detail, throwable)
        return detail
    }

    private fun recordInfo(operation: String, message: String) {
        recordDiagnostic("INFO", operation, message)
        Log.i(TAG, "$operation: $message")
    }

    private fun recordWarning(operation: String, message: String) {
        recordDiagnostic("WARN", operation, message)
        Log.w(TAG, "$operation: $message")
    }

    private fun recordDiagnostic(level: String, operation: String, message: String) {
        // Support-report buffer (its META_DAT share is capped, so DAT cannot evict other subsystems).
        // Device selection messages carry the glasses' name: keep the operation only.
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.record(
            when (level) {
                "ERROR" -> com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticLevel.ERROR
                "WARN" -> com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticLevel.WARN
                else -> com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticLevel.INFO
            },
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.META_DAT,
            if (operation == "deviceSelection") operation else "$operation: $message",
        )
        val line = "${System.currentTimeMillis()} [$level] $operation: $message"
        synchronized(diagnosticsLock) {
            diagnosticEvents.addLast(line)
            while (diagnosticEvents.size > MAX_DIAGNOSTIC_EVENTS) diagnosticEvents.removeFirst()
        }
    }

    private fun updateMetaAccessState() {
        val nextState = resolveMetaAccessState(
            initialized = _isInitialized.value,
            registrationState = _registrationState.value,
            readiness = datReadiness(),
            lastError = _lastError.value,
            registrationFailure = registrationFailure,
            registrationStalled = _registrationStalled.value,
        )
        val previousState = _metaAccessState.value
        if (previousState == nextState) return
        _metaAccessState.value = nextState
        when (nextState) {
            MetaAccessState.UNKNOWN -> Unit
            MetaAccessState.NEEDS_SETUP -> recordInfo("telemetry", "meta_setup_incomplete")
            MetaAccessState.NEEDS_META_INVITE -> {
                recordInfo("telemetry", "meta_access_required")
                recordInfo("telemetry", "meta_access_pending")
                recordWarning("telemetry", "meta_pairing_failed_release_channel")
            }
            MetaAccessState.READY -> recordInfo("telemetry", "meta_access_ready")
            MetaAccessState.FAILED -> recordWarning("telemetry", "meta_access_failed")
        }
    }

    fun destroy() {
        stopSession()
        registrationJob?.cancel()
        registrationErrorJob?.cancel()
        devicesJob?.cancel()
        registrationStallJob?.cancel()
        cancelRegistrationErrorSettle()
        deviceMetadataJobs.values.forEach(Job::cancel)
        deviceMetadataJobs.clear()
        releaseMetaCameraLease()
        scope.coroutineContext[Job]?.cancel()
        instance = null
    }

    data class CapturedPhoto(
        val bytes: ByteArray,
        val mimeType: String,
        val uri: Uri?,
    )

    enum class RegistrationState {
        UNAVAILABLE,
        AVAILABLE,
        REGISTERED,
        REGISTERING,
        UNREGISTERING,
    }

    enum class DeviceSessionState {
        IDLE,
        STARTING,
        STARTED,
        PAUSED,
        STOPPING,
        STOPPED,
    }

    enum class StreamState {
        STOPPED,
        STARTING,
        STARTED,
        STREAMING,
        STOPPING,
        PAUSED,
        CLOSED,
    }

    private fun DatRegistrationState.toManagerState(): RegistrationState = when (this) {
        DatRegistrationState.UNAVAILABLE -> RegistrationState.UNAVAILABLE
        DatRegistrationState.AVAILABLE -> RegistrationState.AVAILABLE
        DatRegistrationState.REGISTERED -> RegistrationState.REGISTERED
        DatRegistrationState.REGISTERING -> RegistrationState.REGISTERING
        DatRegistrationState.UNREGISTERING -> RegistrationState.UNREGISTERING
    }

    private fun DatDeviceSessionState.toManagerState(): DeviceSessionState = when (this) {
        DatDeviceSessionState.IDLE -> DeviceSessionState.IDLE
        DatDeviceSessionState.STARTING -> DeviceSessionState.STARTING
        DatDeviceSessionState.STARTED -> DeviceSessionState.STARTED
        DatDeviceSessionState.PAUSED -> DeviceSessionState.PAUSED
        DatDeviceSessionState.STOPPING -> DeviceSessionState.STOPPING
        DatDeviceSessionState.STOPPED -> DeviceSessionState.STOPPED
    }

    private fun DatStreamState.toManagerState(): StreamState = when (this) {
        DatStreamState.STARTING -> StreamState.STARTING
        DatStreamState.STARTED -> StreamState.STARTED
        DatStreamState.STREAMING -> StreamState.STREAMING
        DatStreamState.STOPPING -> StreamState.STOPPING
        DatStreamState.STOPPED -> StreamState.STOPPED
        DatStreamState.PAUSED -> StreamState.PAUSED
        DatStreamState.CLOSED -> StreamState.CLOSED
    }
}

/** Converts the DAT camera's raw I420 frames into Android bitmaps for shared consumers. */
private object YuvToBitmapConverter {
    fun convert(frame: VideoFrame): Bitmap? {
        val width = frame.width
        val height = frame.height
        if (width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0) return null

        val frameSize = width * height
        val expectedSize = frameSize + frameSize / 2
        if (frame.buffer.remaining() < expectedSize) return null

        val bytes = ByteArray(expectedSize)
        val source = frame.buffer.duplicate()
        source.get(bytes)
        val uOffset = frameSize
        val vOffset = frameSize + frameSize / 4
        val pixels = IntArray(frameSize)

        for (row in 0 until height) {
            val uvRowOffset = (row / 2) * (width / 2)
            for (column in 0 until width) {
                val pixelIndex = row * width + column
                val uvIndex = uvRowOffset + column / 2
                val y = (bytes[pixelIndex].toInt() and 0xff) - 16
                val u = (bytes[uOffset + uvIndex].toInt() and 0xff) - 128
                val v = (bytes[vOffset + uvIndex].toInt() and 0xff) - 128
                val yScaled = 1192 * y
                val red = ((yScaled + 1836 * v) shr 10).coerceIn(0, 255)
                val green = ((yScaled - 218 * u - 546 * v) shr 10).coerceIn(0, 255)
                val blue = ((yScaled + 2163 * u) shr 10).coerceIn(0, 255)
                pixels[pixelIndex] = (0xff shl 24) or (red shl 16) or (green shl 8) or blue
            }
        }
        return runCatching { Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888) }.getOrNull()
    }
}
