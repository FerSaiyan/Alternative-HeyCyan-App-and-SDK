package com.fersaiyan.cyanbridge.devices.meizumyvu

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.ai.questions.GlassesButtonQuestions
import com.fersaiyan.cyanbridge.bridge.core.BridgeError
import com.fersaiyan.cyanbridge.bridge.core.DeviceInfo
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridge
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridgeState
import com.fersaiyan.cyanbridge.bridge.core.GlassesCapability
import com.fersaiyan.cyanbridge.bridge.core.GlassesDeviceAdapter
import com.fersaiyan.cyanbridge.bridge.core.InputEvent
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.display.DisplayRenderer
import com.myvu.client.core.LogBus
import com.myvu.client.service.ConnectionManager
import com.myvu.client.service.ConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

data class MeizuMyvuFailure(
    val stage: String,
    val reason: String,
)

/**
 * CyanBridge facade around the hardware-verified MYVU StarryNet client.
 *
 * The upstream client owns the non-optional order of BLE ECDH bonding, relay UUID
 * discovery, RFCOMM session setup, init burst, heartbeat, and HFP/A2DP profile
 * connection. This facade exposes that live transport to CyanBridge's dashboard
 * and native display bridge without reimplementing or bypassing its protocol.
 */
class MeizuMyvuManager private constructor(context: Context) : ConnectionManager.Listener {
    companion object {
        private const val TAG = "MeizuMyvu"
        private const val ADAPTER_ID = "meizu_myvu"
        private const val MAX_PROMPTER_TEXT = 8_000
        private const val MAX_TITLE_LENGTH = 80
        private const val RELAY_FAILURE_PROMPT_DELAY_MS = 90_000L
        private const val AI_TRIGGER_REPEAT_MS = 1_500L

        /** Longest time from the assistant button to an answer. */
        private const val ASSISTANT_WAIT_MS = 60_000L
        private val MAC_ADDRESS_REGEX = Regex("(?i)(?:[0-9a-f]{2}:){5}[0-9a-f]{2}")

        @Volatile private var instance: MeizuMyvuManager? = null

        fun getInstance(context: Context): MeizuMyvuManager =
            instance ?: synchronized(this) {
                instance ?: MeizuMyvuManager(context.applicationContext).also { instance = it }
            }
    }

    private val appContext = context.applicationContext
    private val connection = ConnectionManager(appContext, this)
    private val _state = MutableStateFlow(MeizuMyvuUiState())
    val state: StateFlow<MeizuMyvuUiState> = _state.asStateFlow()
    private val _failurePrompt = MutableStateFlow<MeizuMyvuFailure?>(null)
    val failurePrompt: StateFlow<MeizuMyvuFailure?> = _failurePrompt.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _voiceQuestionRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The wearer pressed the assistant button or said the glasses' wake word. */
    val voiceQuestionRequests: SharedFlow<Unit> = _voiceQuestionRequests.asSharedFlow()

    private val myvuDisplay = MyvuDisplay(
        send = { json, target, source ->
            if (!isReady()) throw BridgeError.NotConnected()
            connection.sendAction(json, target, source)
        },
        openPrompter = { text, title ->
            if (!isReady()) throw BridgeError.NotConnected()
            connection.openTeleprompter(text.take(MAX_PROMPTER_TEXT), title)
        },
    )
    private var lastAiTriggerMs = 0L
    private var assistantWait: Job? = null

    // After the state flows: the adapter reads [state] while it is constructed.
    private val adapter = MyvuDisplayAdapter(this)
    private val connectionRequestLock = Any()
    @Volatile
    private var failureReportedForCycle = false
    @Volatile
    private var lastFailureElapsedMs = 0L
    /** The last failure showed HeyCyan glasses, not MYVU: no automatic retries until the user connects again. */
    @Volatile
    private var wrongGlassesDetected = false
    @Volatile
    private var relayUnavailableSinceMs = 0L
    private val relayFailureTimeout = Runnable {
        if (connection.state() != ConnectionState.READY || connection.isAppRelayReady) return@Runnable
        reportFailureOnce(
            MeizuMyvuFailure(
                stage = "APP_RELAY",
                reason = "BLE connected, but the RFCOMM app relay did not become ready within 90 seconds. " +
                    "Force-stop the official MYVU app and toggle Bluetooth off and on if the relay remains stuck.",
            ),
        )
    }

    init {
        GlassesBridge.registerAdapter(adapter)
        // Instead of the client's own assistant, which would need an account of its own.
        connection.inboundRouter().setAiTriggerListener { _, payload -> onAiTrigger(released = payload?.optInt("control", 1) == 0) }
        com.fersaiyan.cyanbridge.glasses.GlassesLinkState.follow(
            com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.MYVU,
            _state.map { it.protocolState == ConnectionState.READY.name && it.relayReady },
        )
    }

    /** The button (its release too, which the glasses also send when their assistant page closes) or the wake word. */
    private fun onAiTrigger(released: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (released) {
            // The release follows the press within moments; only a later one is the page closing.
            if (now - lastAiTriggerMs > AI_TRIGGER_REPEAT_MS) myvuDisplay.onAssistantClosed()
            return
        }
        // The same press arrives over BLE and over the relay.
        if (now - lastAiTriggerMs < AI_TRIGGER_REPEAT_MS) return
        lastAiTriggerMs = now
        Log.i(TAG, "Assistant button")
        runCatching { myvuDisplay.openAssistant() }.onFailure { Log.w(TAG, "Assistant page not opened: ${it.message}") }
        assistantWait?.cancel()
        assistantWait = scope.launch {
            delay(ASSISTANT_WAIT_MS)
            runCatching { myvuDisplay.giveUpWaiting() }
        }
        _voiceQuestionRequests.tryEmit(Unit)
        // Without the main screen (which collects the requests above) the question starts here.
        GlassesButtonQuestions.onVoiceButton(appContext, DeviceClass.MEIZU_MYVU, "myvu")
    }

    fun connect(
        macAddress: String,
        requestContext: Context = appContext,
        userInitiated: Boolean = false,
    ) {
        if (userInitiated) {
            wrongGlassesDetected = false
            failureReportedForCycle = false
            _failurePrompt.value = null
            cancelRelayFailureTimeout()
        }
        Log.i(TAG, "Requesting MYVU connection through foreground service")
        MeizuMyvuConnectionService.start(requestContext, macAddress, forceRestart = userInitiated)
    }

    internal fun connectTransport(macAddress: String, forceRestart: Boolean = false) {
        val address = macAddress.trim()
        if (address.isBlank()) {
            _state.value = _state.value.copy(lastError = "No MYVU Bluetooth address was selected")
            return
        }
        synchronized(connectionRequestLock) {
            val currentState = connection.state()
            if (forceRestart && currentState != ConnectionState.IDLE) {
                Log.i(TAG, "Restarting the upstream MYVU connection at the user's request")
                connection.stop()
            } else if (!shouldRequestConnection()) {
                Log.d(TAG, "MYVU connect ignored: already $currentState")
                return
            }
            GlassesBridge.setActiveAdapter(ADAPTER_ID)
            _state.value = _state.value.copy(lastError = null, selectedAddress = address)
            Log.i(TAG, "Starting upstream MYVU connection from state=$currentState")
            connection.start(address)
        }
    }

    fun disconnect() {
        stopTransport()
        appContext.stopService(MeizuMyvuConnectionService.intent(appContext))
    }

    internal fun stopTransport() {
        synchronized(connectionRequestLock) {
            failureReportedForCycle = false
            _failurePrompt.value = null
            cancelRelayFailureTimeout()
            connection.stop()
        }
        _state.value = _state.value.copy(connectionLabel = "Disconnected", lastError = null)
    }

    fun diagnosticsSnapshot(): String = buildString {
        appendLine("State: ${connection.state()}")
        appendLine("App relay ready: ${_state.value.relayReady}")
        appendLine("Selected address: ${redactMacAddresses(_state.value.selectedAddress ?: "none")}")
        appendLine("SPP UUID: ${connection.sppUuid() ?: "not received"}")
        _failurePrompt.value?.let { failure ->
            appendLine("Failure stage: ${failure.stage}")
            appendLine("Failure reason: ${failure.reason}")
        }
        appendLine("Transport history:")
        LogBus.history().takeLast(150).forEach { line ->
            val safeLine = when {
                line.contains("-> action msgId=") -> line.substringBefore("-> action msgId=") + "-> application payload redacted"
                line.contains("<- msgId=") -> line.substringBefore("<- msgId=") + "<- application payload redacted"
                line.contains("mirrored notification", ignoreCase = true) -> "notification payload redacted"
                else -> line
            }
            appendLine(redactMacAddresses(safeLine))
        }
    }.trimEnd()

    private fun redactMacAddresses(value: String): String = value.replace(MAC_ADDRESS_REGEX) { match ->
        val parts = match.value.split(':')
        "XX:XX:XX:XX:${parts[4]}:${parts[5]}"
    }

    fun isReady(): Boolean = MeizuMyvuConnectionPolicy.isFeatureReady(
        connection.state(),
        _state.value.relayReady,
    )

    fun shouldRequestConnection(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean =
        MeizuMyvuConnectionPolicy.shouldRequestConnection(
            state = connection.state(),
            lastFailureElapsedMs = lastFailureElapsedMs,
            nowElapsedMs = nowElapsedMs,
            wrongGlasses = wrongGlassesDetected,
        )

    fun consumeFailurePrompt() {
        _failurePrompt.value = null
    }

    fun sendTestNotification() {
        if (!requireReady("send a notification")) return
        connection.sendTestNotification("CyanBridge", "MYVU connection is working")
    }

    fun syncClock() {
        if (!requireReady("sync the clock")) return
        connection.syncTime()
    }

    fun setBrightness(levelPercent: Int) {
        if (!requireReady("set brightness")) return
        connection.setBrightness((levelPercent.coerceIn(0, 100) + 5) / 10)
    }

    fun showTeleprompter(title: String, text: String) {
        if (!requireReady("show content")) return
        connection.openTeleprompter(text.take(MAX_PROMPTER_TEXT), title.take(MAX_TITLE_LENGTH))
    }

    fun queryBattery() {
        if (!requireReady("request battery status")) return
        connection.query("get_device_info")
    }

    private fun requireReady(operation: String): Boolean {
        if (isReady()) return true
        val message = "MYVU must finish connecting before it can $operation"
        Log.w(TAG, message)
        _state.value = _state.value.copy(lastError = message)
        return false
    }

    override fun onStateChanged(connectionState: ConnectionState) {
        val info = connection.glassesInfo()
        val previousState = _state.value.protocolState
        val failureReason = if (connectionState == ConnectionState.FAILED) {
            LogBus.history().asReversed()
                .firstOrNull { it.contains("!!") }
                ?.substringAfter("!!")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?.let(::redactMacAddresses)
        } else {
            null
        }
        val relayReady = connectionState == ConnectionState.READY && connection.isAppRelayReady
        val label = when (connectionState) {
            ConnectionState.IDLE -> "Disconnected"
            ConnectionState.CONNECTING -> "Connecting to MYVU over BLE"
            ConnectionState.BONDING -> "Pairing MYVU - accept Android's Bluetooth pairing request"
            ConnectionState.PAIRING -> "Exchanging MYVU encryption keys"
            ConnectionState.SESSION -> "Starting MYVU display session"
            ConnectionState.READY -> if (relayReady) "MYVU connected" else "BLE connected - starting MYVU app relay"
            ConnectionState.FAILED -> "MYVU connection failed"
        }
        _state.value = MeizuMyvuUiState(
            connectionLabel = label,
            protocolState = connectionState.name,
            selectedAddress = _state.value.selectedAddress,
            deviceName = info?.name?.takeIf { it.isNotBlank() },
            batteryPercent = info?.battery,
            lastError = if (connectionState == ConnectionState.FAILED) failureReason ?: label else null,
            relayReady = relayReady,
        )
        adapter.updateBridgeState(_state.value)
        Log.i(
            TAG,
            "MYVU state $previousState -> ${connectionState.name}" +
                if (failureReason != null) ": $failureReason" else "",
        )
        if (connectionState == ConnectionState.READY) {
            if (relayReady) updateRelayReadiness(true) else scheduleRelayFailureTimeout()
        } else if (connectionState == ConnectionState.FAILED) {
            lastFailureElapsedMs = SystemClock.elapsedRealtime()
            cancelRelayFailureTimeout()
            val failure = MeizuMyvuFailure(
                stage = previousState,
                reason = failureReason ?: "The MYVU connection ended without a detailed protocol error.",
            )
            if (MeizuMyvuConnectionPolicy.looksLikeHeyCyan(failure.reason)) {
                wrongGlassesDetected = true
                Log.w(TAG, "MYVU connection reached HeyCyan glasses; automatic retries stop until the user connects")
            }
            Log.w(TAG, "MYVU connection failed at ${failure.stage}: ${failure.reason}")
            val retry = connection.autoReconnectAttempt()
            if (MeizuMyvuConnectionPolicy.shouldPromptFailure(retry, wrongGlassesDetected)) {
                reportFailureOnce(failure)
            } else {
                Log.i(TAG, "MYVU retrying automatically ($retry); no prompt yet")
            }
        } else {
            cancelRelayFailureTimeout()
        }
    }

    override fun onRelayStateChanged(ready: Boolean) {
        updateRelayReadiness(ready)
    }

    private fun updateRelayReadiness(ready: Boolean) {
        if (connection.state() != ConnectionState.READY) return
        val current = _state.value
        val label = if (ready) "MYVU connected" else "BLE connected - reconnecting MYVU app relay"
        if (current.relayReady != ready || current.connectionLabel != label) {
            _state.value = current.copy(connectionLabel = label, relayReady = ready)
            adapter.updateBridgeState(_state.value)
            Log.i(TAG, "MYVU app relay ready=$ready")
        }
        if (ready) {
            cancelRelayFailureTimeout()
            failureReportedForCycle = false
            _failurePrompt.value = null
            GlassesBridge.setActiveAdapter(ADAPTER_ID)
        } else {
            scheduleRelayFailureTimeout()
        }
    }

    private fun scheduleRelayFailureTimeout() {
        if (relayUnavailableSinceMs != 0L) return
        relayUnavailableSinceMs = SystemClock.elapsedRealtime()
        connection.connHandler().removeCallbacks(relayFailureTimeout)
        connection.connHandler().postDelayed(relayFailureTimeout, RELAY_FAILURE_PROMPT_DELAY_MS)
    }

    private fun cancelRelayFailureTimeout() {
        relayUnavailableSinceMs = 0L
        connection.connHandler().removeCallbacks(relayFailureTimeout)
    }

    private fun reportFailureOnce(failure: MeizuMyvuFailure) {
        if (failureReportedForCycle) return
        failureReportedForCycle = true
        _failurePrompt.value = failure
    }

    private class MyvuDisplayAdapter(private val manager: MeizuMyvuManager) : GlassesDeviceAdapter {
        override val adapterId: String = ADAPTER_ID
        override val displayName: String = "Meizu MYVU / Star Air"
        override val display: DisplayRenderer get() = manager.myvuDisplay
        override val capabilities = setOf(
            GlassesCapability.TEXT_DISPLAY,
            GlassesCapability.LINE_DISPLAY,
            GlassesCapability.CARD_DISPLAY,
            GlassesCapability.CLEAR_DISPLAY,
            GlassesCapability.BATTERY_STATUS,
            GlassesCapability.BRIGHTNESS_CONTROL,
            GlassesCapability.MICROPHONE_AUDIO,
            GlassesCapability.SPEAKER_AUDIO,
            GlassesCapability.NOTIFICATIONS,
        )
        private val _bridgeState = MutableStateFlow<GlassesBridgeState>(GlassesBridgeState.Disconnected)
        override val state: StateFlow<GlassesBridgeState> = _bridgeState.asStateFlow()
        private val _events = MutableSharedFlow<InputEvent>(extraBufferCapacity = 16)
        override val events: Flow<InputEvent> = _events.asSharedFlow()

        init {
            manager.state.value.let(::updateBridgeState)
        }

        override suspend fun scan(): List<DeviceInfo> = manager.state.value.selectedAddress?.let { address ->
            listOf(DeviceInfo(address, manager.state.value.deviceName ?: "MYVU", address, adapterId))
        }.orEmpty()

        override suspend fun connect(device: DeviceInfo) = manager.connect(device.address)
        override suspend fun disconnect() = manager.disconnect()

        override suspend fun setBrightness(level: Int): Result<Unit> = runCommand { manager.setBrightness(level) }

        override suspend fun requestBattery(): Result<Int> {
            if (!manager.isReady()) return Result.failure(BridgeError.NotConnected())
            manager.queryBattery()
            return manager.state.value.batteryPercent?.let { Result.success(it) }
                ?: Result.failure(BridgeError.ProtocolError("MYVU did not report battery information"))
        }

        // The upstream transport brings HFP up after its relay is ready. Android
        // voice plugins then select that Bluetooth communication device themselves.
        override suspend fun startMic(): Result<Unit> =
            if (manager.isReady()) Result.success(Unit) else Result.failure(BridgeError.NotConnected())

        override suspend fun stopMic(): Result<Unit> = Result.success(Unit)

        private fun runCommand(block: () -> Unit): Result<Unit> {
            if (!manager.isReady()) return Result.failure(BridgeError.NotConnected())
            block()
            return Result.success(Unit)
        }

        fun updateBridgeState(ui: MeizuMyvuUiState) {
            _bridgeState.value = when (ui.protocolState) {
                ConnectionState.READY.name -> if (ui.relayReady) {
                    GlassesBridgeState.Connected
                } else {
                    GlassesBridgeState.Connecting
                }
                ConnectionState.FAILED.name -> GlassesBridgeState.Error(ui.lastError ?: "MYVU connection failed")
                ConnectionState.IDLE.name -> GlassesBridgeState.Disconnected
                else -> GlassesBridgeState.Connecting
            }
        }
    }

    data class MeizuMyvuUiState(
        val connectionLabel: String = "Disconnected",
        val protocolState: String = ConnectionState.IDLE.name,
        val selectedAddress: String? = null,
        val deviceName: String? = null,
        val batteryPercent: Int? = null,
        val lastError: String? = null,
        val relayReady: Boolean = false,
    )

}
