package com.fersaiyan.cyanbridge.shared.ble

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.readBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreBluetooth.CBCentralManager
import platform.CoreBluetooth.CBCentralManagerDelegateProtocol
import platform.CoreBluetooth.CBCentralManagerOptionRestoreIdentifierKey
import platform.CoreBluetooth.CBCentralManagerRestoredStatePeripheralsKey
import platform.CoreBluetooth.CBAdvertisementDataLocalNameKey
import platform.CoreBluetooth.CBCharacteristic
import platform.CoreBluetooth.CBCharacteristicPropertyIndicate
import platform.CoreBluetooth.CBCharacteristicPropertyNotify
import platform.CoreBluetooth.CBCharacteristicPropertyWrite
import platform.CoreBluetooth.CBCharacteristicPropertyWriteWithoutResponse
import platform.CoreBluetooth.CBCharacteristicWriteWithResponse
import platform.CoreBluetooth.CBCharacteristicWriteWithoutResponse
import platform.CoreBluetooth.CBConnectPeripheralOptionEnableTransportBridgingKey
import platform.CoreBluetooth.CBManagerStatePoweredOn
import platform.CoreBluetooth.CBPeripheral
import platform.CoreBluetooth.CBPeripheralDelegateProtocol
import platform.CoreBluetooth.CBPeripheralStateConnected
import platform.CoreBluetooth.CBService
import platform.CoreBluetooth.CBUUID
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSNumber
import platform.Foundation.NSUUID
import platform.darwin.NSObject
import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.devices.HeyCyanDeviceInfoFrame
import com.fersaiyan.cyanbridge.shared.devices.ProtocolEvidence
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import com.fersaiyan.cyanbridge.shared.platform.toIosNSData
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * CoreBluetooth implementation for the shared BLE contract.
 *
 * The glasses vendor UUIDs are not part of the public iOS headers, so this
 * adapter discovers all services and selects writable/notifying characteristics
 * by properties. The vendor command bytes remain in common callers, exactly as
 * they are on Android.
 */
@OptIn(ExperimentalForeignApi::class)
class IosBleManager : BleManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val peripherals = mutableMapOf<String, CBPeripheral>()
    private val notifyCharacteristics = mutableMapOf<String, CBCharacteristic>()
    private var writeCharacteristic: CBCharacteristic? = null
    private var connectedPeripheral: CBPeripheral? = null
    private val pendingCommands = mutableListOf<ByteArray>()
    private var scanJob = null as kotlinx.coroutines.Job?
    private var activeScan: ProducerScope<BleScannedDevice>? = null
    private var isScanning = false
    private var pendingConnect: kotlin.coroutines.Continuation<Unit>? = null
    private var pendingBattery: kotlin.coroutines.Continuation<Int?>? = null
    private var pendingFirmware: kotlin.coroutines.Continuation<String?>? = null
    private var characteristicsReady = CompletableDeferred<Unit>()

    /** Keeps the chosen glasses connected; every connection attempt goes through it ([reconcile]). */
    private val reconnect = GlassesReconnectPolicy(
        isHeld = { GlassesSessionCoordinator.isOwnedBy(GlassesSession.OTA) },
        nowMs = ::platformElapsedRealtimeMillis,
    )
    private var retryJob: kotlinx.coroutines.Job? = null

    /** The glasses CoreBluetooth is asked to connect as soon as they appear (no time limit). */
    private var waitingPeripheral: CBPeripheral? = null

    /** The pairing check's own short link ([probe]); its events never reach the glasses session. */
    private var probe: GattProbe? = null

    /** Counts links, so a late vendor answer never completes a newer one. */
    private var linkNumber = 0

    /** Peripherals iOS handed back after it had ended the app ([CentralDelegate.centralManager] willRestoreState). */
    private val restoredPeripherals = mutableMapOf<String, CBPeripheral>()

    /** What restored glasses sent before their session was set up again: the event that relaunched the app. */
    private val earlyNotifications = mutableListOf<EarlyNotification>()

    private class EarlyNotification(val characteristicId: String, val data: ByteArray, val atMs: Long)

    private val _isBluetoothEnabled = MutableStateFlow(false)
    override val isBluetoothEnabled: StateFlow<Boolean> = _isBluetoothEnabled.asStateFlow()

    private val _connectedDeviceMac = MutableStateFlow<String?>(null)
    override val connectedDeviceMac: StateFlow<String?> = _connectedDeviceMac.asStateFlow()

    private val _connectionState = MutableStateFlow(BleConnectionState.DISCONNECTED)
    override val connectionState: Flow<BleConnectionState> = _connectionState.asStateFlow()

    /** The connected peripheral's Bluetooth name (e.g. `M08T_A95F`), or null; iOS never exposes its address. */
    val connectedDeviceName: String? get() = connectedPeripheral?.name

    private val listeners = mutableListOf<BleNotificationListener>()

    /** QCSDK bridge from the Swift host; HeyCyan sessions hand the peripheral to it. */
    var vendorBridge: VendorGlassesBridge? = null
    var attachVendorOnConnect: Boolean = false

    /** Protocols with a known command characteristic (e.g. Eyevue AA13) write only to it. */
    var preferredWriteCharacteristicUuid: String? = null

    /** False for glasses whose protocol is not known: nothing is written to them. */
    var commandsAllowed: Boolean = true

    /** True while the chosen glasses are out of reach and connect by themselves once they are back. */
    val isWaitingForGlasses: Boolean get() = reconnect.isWaiting

    private val _isVendorAttached = MutableStateFlow(false)
    val isVendorAttached: StateFlow<Boolean> = _isVendorAttached.asStateFlow()
    private val centralDelegate = CentralDelegate()

    /**
     * Created on first use: creating it shows iOS's Bluetooth prompt, which first-run setup asks
     * for in context (glasses step) instead of over the welcome card. See [activate].
     */
    private val central: CBCentralManager by lazy {
        CBCentralManager(
            delegate = centralDelegate,
            queue = null,
            // iOS keeps the connection (or the wait for the glasses) when it ends the app to free memory, and starts
            // the app again in the background for the next glasses event (restoreGlassesAfterRelaunch).
            options = mapOf(CBCentralManagerOptionRestoreIdentifierKey to RESTORE_IDENTIFIER),
        )
    }

    /** Starts Bluetooth (and the permission prompt while iOS has not asked yet). */
    fun activate() {
        central
    }

    override fun startScan(timeoutMs: Long?): Flow<BleScannedDevice> = callbackFlow {
        val emitter = this
        activeScan?.close()
        activeScan = emitter
        isScanning = true
        if (central.state == CBManagerStatePoweredOn) {
            central.scanForPeripheralsWithServices(serviceUUIDs = null, options = null)
        }
        scanJob?.cancel()
        timeoutMs?.takeIf { it > 0L }?.let { timeout ->
            scanJob = scope.launch {
                delay(timeout)
                stopScan()
            }
        }
        awaitClose {
            if (activeScan === emitter) {
                activeScan = null
                stopScan()
            }
        }
    }

    override fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        if (isScanning) {
            central.stopScan()
            isScanning = false
        }
        val emitter = activeScan
        activeScan = null
        emitter?.close()
    }

    /**
     * Connects now and keeps the glasses connected from here on: when the caller stops waiting (a time limit) the
     * request stays with iOS, which connects once the glasses appear. [disconnect] or other glasses end that.
     */
    override suspend fun connect(identifier: String) {
        // First, so the glasses also connect once the user turns Bluetooth on.
        select(identifier)
        check(central.state == CBManagerStatePoweredOn) { "Bluetooth is not powered on" }
        val peripheral = peripheralFor(identifier)
            ?: throw IllegalArgumentException("iOS BLE peripheral was not discovered: $identifier")

        suspendCancellableCoroutine<Unit> { continuation ->
            pendingConnect = continuation
            _connectionState.value = BleConnectionState.CONNECTING
            open(peripheral)
            continuation.invokeOnCancellation {
                // A timed-out connect must not leave the manager stuck in "pending".
                if (pendingConnect === continuation) {
                    pendingConnect = null
                    if (_connectionState.value == BleConnectionState.CONNECTING) {
                        _connectionState.value = BleConnectionState.DISCONNECTED
                    }
                }
            }
        }
    }

    /** Connects [identifier] whenever it is in reach, without waiting for it here. */
    fun keepConnected(identifier: String) {
        select(identifier)
        reconcile()
    }

    override suspend fun disconnect() {
        stopReconnecting()
        val peripheral = connectedPeripheral ?: run {
            _connectionState.value = BleConnectionState.DISCONNECTED
            return
        }
        _connectionState.value = BleConnectionState.DISCONNECTING
        central.cancelPeripheralConnection(peripheral)
    }

    /** No more automatic connections until the next [connect] or [keepConnected]; an open link stays. */
    fun stopReconnecting() {
        retryJob?.cancel()
        if (reconnect.isWaiting) DiagnosticEvents.info(DiagnosticSubsystem.BLE, "auto-reconnect off")
        reconnect.stop()
        failPendingConnect("The connection was cancelled")
        cancelWaiting(except = null)
    }

    /** [identifier] is the only link wanted from now on; a link or a wait for other glasses ends. */
    private fun select(identifier: String) {
        retryJob?.cancel()
        failPendingConnect("Replaced by a new connection")
        cancelWaiting(except = identifier)
        connectedPeripheral?.let { current ->
            // Also for the same glasses: they may have been chosen again as another family.
            clearLink()
            if (current.identifier.UUIDString != identifier) central.cancelPeripheralConnection(current)
        }
        reconnect.select(identifier)
    }

    private fun cancelWaiting(except: String?) {
        val others = restoredPeripherals.values + listOfNotNull(waitingPeripheral)
        others.filter { it.identifier.UUIDString != except && it.identifier.UUIDString != connectedPeripheral?.identifier?.UUIDString }
            .forEach { central.cancelPeripheralConnection(it) }
        restoredPeripherals.keys.retainAll { it == except }
        if (waitingPeripheral?.identifier?.UUIDString != except) waitingPeripheral = null
    }

    /** Known from a scan, or from an earlier run of the app (the saved profile's identifier). */
    private fun peripheralFor(identifier: String): CBPeripheral? {
        peripherals[identifier]?.let { return it }
        // NSUUID has no value for text that is not a UUID (a profile without a Bluetooth identifier).
        if (!UUID_TEXT.matches(identifier)) return null
        return central.retrievePeripheralsWithIdentifiers(listOf(NSUUID(uUIDString = identifier)))
            .filterIsInstance<CBPeripheral>()
            .firstOrNull()
            ?.also { peripherals[identifier] = it }
    }

    private fun open(peripheral: CBPeripheral) {
        waitingPeripheral = peripheral
        reconnect.onAttempt()
        val restored = restoredPeripherals.remove(peripheral.identifier.UUIDString)
        if (restored != null && restored.state == CBPeripheralStateConnected) {
            // Still connected from before iOS ended the app: there is no new didConnect.
            PlatformLogger.i(TAG, "Glasses link restored by iOS")
            onLinkUp(peripheral)
            return
        }
        // Lets iOS bring up the glasses' Classic side (calls, media) over this link when they support it, as the
        // vendor's sample app does. Without it only Settings > Bluetooth connects their audio.
        central.connectPeripheral(peripheral, options = mapOf(CBConnectPeripheralOptionEnableTransportBridgingKey to true))
    }

    /**
     * The pairing check, before the real connection (Android GattServiceProbe): a short link that lists the glasses'
     * services and reads who they are, closed again before this returns. Null when they could not be reached or listed.
     */
    suspend fun probe(identifier: String): ProtocolEvidence? {
        if (central.state != CBManagerStatePoweredOn) return null
        // The same glasses under an earlier choice: that link (or the wait for it) would share the check's.
        if (reconnect.target == identifier) {
            val linked = connectedPeripheral?.identifier?.UUIDString == identifier
            disconnect()
            if (linked) {
                withTimeoutOrNull(PROBE_CLOSE_TIMEOUT_MS) { connectionState.first { it == BleConnectionState.DISCONNECTED } }
                delay(PROBE_SETTLE_MS)
            }
        }
        var evidence: ProtocolEvidence? = null
        for (attempt in 1..PROBE_ATTEMPTS) {
            val peripheral = peripheralFor(identifier) ?: break
            val current = GattProbe(peripheral)
            probe = current
            try {
                evidence = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                    central.connectPeripheral(peripheral, options = null)
                    current.read()
                }
            } finally {
                // Also when the caller was cancelled: a check never leaves a link behind.
                withContext(NonCancellable) {
                    central.cancelPeripheralConnection(peripheral)
                    if (current.isLinkUp) withTimeoutOrNull(PROBE_CLOSE_TIMEOUT_MS) { current.closed.await() }
                    if (probe === current) probe = null
                    peripheral.delegate = null
                    delay(PROBE_SETTLE_MS)
                }
            }
            if (evidence != null) break
            PlatformLogger.w(TAG, "Pairing check attempt $attempt got no service list")
        }
        return evidence
    }

    private fun probeOf(peripheral: CBPeripheral): GattProbe? =
        probe?.takeIf { it.identifier == peripheral.identifier.UUIDString }

    /** The app came to the front: glasses that kept failing are asked for again at once. */
    fun retryNow() {
        reconnect.wake()
        reconcile()
    }

    /** Asks for the connection the policy wants now, or later. */
    private fun reconcile() {
        retryJob?.cancel()
        when (val step = reconnect.next()) {
            GlassesReconnectPolicy.Step.None -> Unit
            is GlassesReconnectPolicy.Step.CheckAgain -> retryJob = scope.launch {
                delay(step.delayMs)
                reconcile()
            }
            is GlassesReconnectPolicy.Step.Connect -> if (step.delayMs == 0L) {
                openAgain(step.identifier)
            } else {
                retryJob = scope.launch {
                    delay(step.delayMs)
                    if (reconnect.next() is GlassesReconnectPolicy.Step.Connect) openAgain(step.identifier) else reconcile()
                }
            }
        }
    }

    private fun openAgain(identifier: String) {
        val peripheral = peripheralFor(identifier)
            ?: return PlatformLogger.w(TAG, "The saved glasses are not known to this iPhone; pair them again")
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "waiting for the glasses to connect")
        open(peripheral)
    }

    private fun failPendingConnect(message: String) {
        val waiting = pendingConnect ?: return
        pendingConnect = null
        waiting.resumeWithException(IllegalStateException(message))
    }

    private fun onLinkUp(peripheral: CBPeripheral) {
        val identifier = peripheral.identifier.UUIDString
        waitingPeripheral = null
        if (!reconnect.allows(identifier)) {
            PlatformLogger.i(TAG, "Dropping a link that is no longer wanted")
            central.cancelPeripheralConnection(peripheral)
            return
        }
        // Already being set up: QCSDK must never get the same link twice.
        if (connectedPeripheral?.identifier?.UUIDString == identifier) return
        reconnect.onConnected()
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "glasses link up", mapOf("name" to peripheral.name.orEmpty()))
        val link = ++linkNumber
        connectedPeripheral = peripheral
        writeCharacteristic = null
        characteristicsReady = CompletableDeferred()
        _connectedDeviceMac.value = identifier
        _connectionState.value = BleConnectionState.CONNECTING
        val bridge = vendorBridge?.takeIf { attachVendorOnConnect }
        if (bridge == null) {
            centralDelegate.completeGenericConnection(peripheral)
            return
        }
        scope.launch {
            delay(VENDOR_ATTACH_TIMEOUT_MS)
            if (linkNumber != link || connectedPeripheral == null || isConnected()) return@launch
            PlatformLogger.w(TAG, "QCSDK did not answer in $VENDOR_ATTACH_TIMEOUT_MS ms; connecting again")
            clearLink()
            central.cancelPeripheralConnection(peripheral)
        }
        // QCSDK installs its own peripheral delegate, so the generic discovery is skipped.
        bridge.attach(peripheral) { success ->
            scope.launch {
                if (linkNumber != link || connectedPeripheral == null) return@launch
                if (success) {
                    _isVendorAttached.value = true
                    _connectionState.value = BleConnectionState.CONNECTED
                    pendingConnect?.resume(Unit)
                    pendingConnect = null
                    PlatformLogger.i(TAG, "QCSDK attached to ${peripheral.name ?: identifier}")
                } else {
                    PlatformLogger.w(TAG, "QCSDK could not attach; using the generic BLE path")
                    centralDelegate.completeGenericConnection(peripheral)
                }
            }
        }
    }

    /** Forgets the current link (it ended, or is about to be set up again). */
    private fun clearLink() {
        connectedPeripheral?.let(::detachVendor)
        connectedPeripheral = null
        writeCharacteristic = null
        characteristicsReady.cancel()
        pendingBattery?.resume(null)
        pendingBattery = null
        pendingFirmware?.resume(null)
        pendingFirmware = null
        pendingCommands.clear()
        notifyCharacteristics.clear()
        batteryCharacteristic = null
        firmwareCharacteristic = null
        _connectedDeviceMac.value = null
        _connectionState.value = BleConnectionState.DISCONNECTED
    }

    /** The link to the wanted glasses ended or could not be made. */
    private fun onLinkLost(peripheral: CBPeripheral, reason: String) {
        val identifier = peripheral.identifier.UUIDString
        if (connectedPeripheral?.identifier?.UUIDString == identifier) clearLink()
        if (identifier != reconnect.target) return
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "glasses link ended", mapOf("reason" to reason, "wanted" to reconnect.allows(identifier).toString()))
        waitingPeripheral = null
        reconnect.onLost()
        if (pendingConnect != null) {
            _connectionState.value = BleConnectionState.DISCONNECTED
            failPendingConnect(reason)
        }
        reconcile()
    }

    /** The notifications restored glasses sent before their session was ready, newest [EARLY_NOTIFICATION_MS] only. */
    fun takeEarlyNotifications(): List<Pair<String, ByteArray>> {
        val since = platformElapsedRealtimeMillis() - EARLY_NOTIFICATION_MS
        return earlyNotifications.filter { it.atMs >= since }.map { it.characteristicId to it.data }
            .also { earlyNotifications.clear() }
    }

    override suspend fun sendCommand(command: ByteArray) {
        if (command.isEmpty()) return
        check(commandsAllowed) { "The type of these glasses is not known, so nothing was sent to them" }
        val peripheral = connectedPeripheral
            ?: throw IllegalStateException("No iOS BLE peripheral is connected")
        val characteristic = writeCharacteristic ?: run {
            check(awaitCommandReady()) { "BLE command channel is not ready" }
            writeCharacteristic ?: throw IllegalStateException("BLE write characteristic is unavailable")
        }
        writeCommand(peripheral, characteristic, command)
    }

    override suspend fun awaitCommandReady(timeoutMs: Long): Boolean {
        if (!isConnected()) return false
        if (writeCharacteristic != null) return true
        return runCatching {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                characteristicsReady.await()
                true
            } ?: false
        }.getOrDefault(false)
    }

    private fun writeCommand(
        peripheral: CBPeripheral,
        characteristic: CBCharacteristic,
        command: ByteArray,
    ) {
        if (command.isEmpty()) return
        val data = command.toIosNSData()
        val writeType = if (characteristic.hasProperty(CBCharacteristicPropertyWrite)) {
            CBCharacteristicWriteWithResponse
        } else {
            CBCharacteristicWriteWithoutResponse
        }
        peripheral.writeValue(data, forCharacteristic = characteristic, type = writeType)
    }

    /** Largest single write the connected peripheral accepts (ATT MTU minus 3); 20 before connecting. */
    fun maximumWriteLength(): Int =
        connectedPeripheral?.maximumWriteValueLengthForType(CBCharacteristicWriteWithoutResponse)?.toInt()
            ?.takeIf { it > 0 } ?: 20

    /** True once notifications are enabled on the connected peripheral's [characteristicUuid]. */
    fun isNotifying(characteristicUuid: String): Boolean =
        notifyCharacteristic(characteristicUuid)?.isNotifying == true

    /** The connected peripheral's discovered GATT services (CBUUID strings), or null before discovery. */
    fun discoveredServiceUuids(): List<String>? =
        connectedPeripheral?.services?.filterIsInstance<CBService>()?.map { it.UUID.UUIDString }

    /** The service the discovered [characteristicUuid] belongs to, for diagnostics. */
    fun serviceUuidOf(characteristicUuid: String): String? =
        notifyCharacteristic(characteristicUuid)?.service?.UUID?.UUIDString

    private fun notifyCharacteristic(characteristicUuid: String): CBCharacteristic? {
        val wanted = BleDeviceClassifier.normalizeUuid(characteristicUuid)
        return notifyCharacteristics.values.firstOrNull { BleDeviceClassifier.normalizeUuid(it.UUID.UUIDString) == wanted }
    }

    /**
     * Peripherals with one of [serviceUuids] that are already connected to iOS (for example by
     * another app) and therefore no longer advertise; they become connectable by identifier.
     */
    fun connectedPeripherals(serviceUuids: List<String>): List<BleScannedDevice> {
        if (central.state != CBManagerStatePoweredOn) return emptyList()
        return central.retrieveConnectedPeripheralsWithServices(serviceUuids.map { CBUUID.UUIDWithString(it) })
            .filterIsInstance<CBPeripheral>()
            .map { peripheral ->
                val identifier = peripheral.identifier.UUIDString
                peripherals[identifier] = peripheral
                BleScannedDevice(identifier = identifier, name = peripheral.name, rssi = 0, advertisementData = emptyMap())
            }
    }

    override fun addNotificationListener(listener: BleNotificationListener) {
        if (!listeners.contains(listener)) listeners += listener
    }

    override fun removeNotificationListener(listener: BleNotificationListener) {
        listeners -= listener
    }

    override fun isConnected(): Boolean = _connectionState.value == BleConnectionState.CONNECTED

    override suspend fun requestBatteryLevel(): Int? {
        val characteristic = batteryCharacteristic ?: return null
        val peripheral = connectedPeripheral ?: return null
        return suspendCancellableCoroutine { continuation ->
            pendingBattery?.resume(null)
            pendingBattery = continuation
            peripheral.readValueForCharacteristic(characteristic)
            continuation.invokeOnCancellation { pendingBattery = null }
        }
    }

    override suspend fun requestFirmwareVersion(): String? {
        val characteristic = firmwareCharacteristic ?: return null
        val peripheral = connectedPeripheral ?: return null
        return suspendCancellableCoroutine { continuation ->
            pendingFirmware?.resume(null)
            pendingFirmware = continuation
            peripheral.readValueForCharacteristic(characteristic)
            continuation.invokeOnCancellation { pendingFirmware = null }
        }
    }

    private var batteryCharacteristic: CBCharacteristic? = null
    private var firmwareCharacteristic: CBCharacteristic? = null

    /** Explicit hooks used by host tests or a future Swift integration layer. */
    fun onDeviceDiscovered(identifier: String, name: String?, rssi: Int) {
        PlatformLogger.i(TAG, "Device discovered: $name ($identifier) RSSI=$rssi")
    }

    fun onNotificationReceived(characteristicId: String, data: ByteArray) {
        listeners.toList().forEach { listener ->
            runCatching { listener.onNotification(characteristicId, data) }
                .onFailure { PlatformLogger.e(TAG, "Notification listener failed", it) }
        }
    }

    fun onBluetoothStateChanged(enabled: Boolean) {
        _isBluetoothEnabled.value = enabled
        reconnect.onBluetooth(enabled)
        if (enabled) {
            reconcile()
            return
        }
        retryJob?.cancel()
        waitingPeripheral = null
        clearLink()
        failPendingConnect("Bluetooth was disabled")
        // iOS invalidates its peripheral objects while Bluetooth is down; they are looked up again.
        peripherals.clear()
        restoredPeripherals.clear()
    }

    private fun detachVendor(peripheral: CBPeripheral) {
        if (_isVendorAttached.value) {
            vendorBridge?.detach(peripheral)
            _isVendorAttached.value = false
        }
    }

    private inner class CentralDelegate : NSObject(), CBCentralManagerDelegateProtocol, CBPeripheralDelegateProtocol {
        override fun centralManagerDidUpdateState(central: CBCentralManager) {
            val enabled = central.state == CBManagerStatePoweredOn
            onBluetoothStateChanged(enabled)
            PlatformLogger.i(TAG, "Bluetooth state: ${central.state}")
            if (!enabled) stopScan()
            if (enabled && isScanning) {
                central.scanForPeripheralsWithServices(serviceUUIDs = null, options = null)
            }
        }

        override fun centralManager(
            central: CBCentralManager,
            didDiscoverPeripheral: CBPeripheral,
            advertisementData: Map<Any?, *>,
            RSSI: NSNumber,
        ) {
            val identifier = didDiscoverPeripheral.identifier.UUIDString
            peripherals[identifier] = didDiscoverPeripheral
            val name = didDiscoverPeripheral.name
                ?: advertisementData[CBAdvertisementDataLocalNameKey]?.toString()
            val data = buildMap<String, Any> {
                advertisementData.forEach { (key, value) ->
                    val stringKey = key?.toString()
                    if (stringKey != null && value != null) put(stringKey, value)
                }
            }
            val device = BleScannedDevice(
                identifier = identifier,
                name = name,
                rssi = RSSI.intValue,
                advertisementData = data,
            )
            onDeviceDiscovered(identifier, name, RSSI.intValue)
            activeScan?.trySend(device)
        }

        /** iOS starts the app again with the links it kept; before the first state update. */
        override fun centralManager(central: CBCentralManager, willRestoreState: Map<Any?, *>) {
            val restored = (willRestoreState[CBCentralManagerRestoredStatePeripheralsKey] as? List<*>).orEmpty()
                .filterIsInstance<CBPeripheral>()
            PlatformLogger.i(TAG, "iOS restored ${restored.size} glasses link(s)")
            DiagnosticEvents.info(DiagnosticSubsystem.BLE, "links restored by iOS", mapOf("count" to restored.size.toString()))
            restored.forEach { peripheral ->
                val identifier = peripheral.identifier.UUIDString
                peripherals[identifier] = peripheral
                restoredPeripherals[identifier] = peripheral
                peripheral.delegate = this
            }
        }

        override fun centralManager(central: CBCentralManager, didConnectPeripheral: CBPeripheral) {
            probeOf(didConnectPeripheral)?.onConnected() ?: onLinkUp(didConnectPeripheral)
        }

        fun completeGenericConnection(peripheral: CBPeripheral) {
            peripheral.delegate = this
            _connectionState.value = BleConnectionState.CONNECTED
            pendingConnect?.resume(Unit)
            pendingConnect = null
            peripheral.discoverServices(null)
            PlatformLogger.i(TAG, "Connected to ${peripheral.name ?: peripheral.identifier.UUIDString}")
        }

        @ObjCSignatureOverride
        override fun centralManager(
            central: CBCentralManager,
            didFailToConnectPeripheral: CBPeripheral,
            error: NSError?,
        ) {
            probeOf(didFailToConnectPeripheral)?.let { return it.onClosed() }
            PlatformLogger.w(TAG, "Connection failed: ${error?.localizedDescription ?: "no reason given"}")
            onLinkLost(didFailToConnectPeripheral, error?.localizedDescription ?: "iOS BLE connection failed")
        }

        @ObjCSignatureOverride
        override fun centralManager(
            central: CBCentralManager,
            didDisconnectPeripheral: CBPeripheral,
            error: NSError?,
        ) {
            probeOf(didDisconnectPeripheral)?.let { return it.onClosed() }
            PlatformLogger.i(TAG, "Disconnected from ${didDisconnectPeripheral.identifier.UUIDString}: ${error?.localizedDescription ?: "requested"}")
            onLinkLost(didDisconnectPeripheral, error?.localizedDescription ?: "iOS BLE peripheral disconnected")
        }

        override fun peripheral(peripheral: CBPeripheral, didDiscoverServices: NSError?) {
            didDiscoverServices?.let {
                PlatformLogger.e(TAG, "Service discovery failed: ${it.localizedDescription}")
                characteristicsReady.cancel()
                return
            }
            peripheral.services.orEmpty().filterIsInstance<CBService>().forEach { service ->
                peripheral.discoverCharacteristics(null, forService = service)
            }
        }

        @ObjCSignatureOverride
        override fun peripheral(
            peripheral: CBPeripheral,
            didDiscoverCharacteristicsForService: CBService,
            error: NSError?,
        ) {
            error?.let {
                PlatformLogger.e(TAG, "Characteristic discovery failed: ${it.localizedDescription}")
                characteristicsReady.cancel()
                return
            }
            didDiscoverCharacteristicsForService.characteristics.orEmpty()
                .filterIsInstance<CBCharacteristic>()
                .forEach { characteristic ->
                if (characteristic.hasProperty(CBCharacteristicPropertyNotify) ||
                    characteristic.hasProperty(CBCharacteristicPropertyIndicate)
                ) {
                    notifyCharacteristics[characteristic.UUID.UUIDString] = characteristic
                    peripheral.setNotifyValue(true, forCharacteristic = characteristic)
                }
                val writable = characteristic.hasProperty(CBCharacteristicPropertyWrite) ||
                    characteristic.hasProperty(CBCharacteristicPropertyWriteWithoutResponse)
                val preferred = preferredWriteCharacteristicUuid
                if (writable && if (preferred == null) {
                        writeCharacteristic == null
                    } else {
                        BleDeviceClassifier.normalizeUuid(characteristic.UUID.UUIDString) ==
                            BleDeviceClassifier.normalizeUuid(preferred)
                    }
                ) {
                    writeCharacteristic = characteristic
                }
                when (characteristic.UUID.UUIDString.uppercase()) {
                    BATTERY_CHARACTERISTIC_UUID -> batteryCharacteristic = characteristic
                    FIRMWARE_CHARACTERISTIC_UUID -> firmwareCharacteristic = characteristic
                }
                }
            PlatformLogger.i(
                TAG,
                "Characteristics ready: write=${writeCharacteristic?.UUID?.UUIDString}, " +
                    "notify=${notifyCharacteristics.keys.joinToString()}",
            )
            val queued = pendingCommands.toList()
            pendingCommands.clear()
            val writable = writeCharacteristic
            if (writable != null) {
                characteristicsReady.complete(Unit)
                queued.forEach { command -> writeCommand(peripheral, writable, command) }
                takeEarlyNotifications().forEach { (id, data) -> onNotificationReceived(id, data) }
            }
        }

        @ObjCSignatureOverride
        override fun peripheral(
            peripheral: CBPeripheral,
            didUpdateValueForCharacteristic: CBCharacteristic,
            error: NSError?,
        ) {
            error?.let {
                pendingBattery?.resume(null)
                pendingBattery = null
                pendingFirmware?.resume(null)
                pendingFirmware = null
                PlatformLogger.e(TAG, "Characteristic read/notify failed: ${it.localizedDescription}")
                return
            }
            val data = didUpdateValueForCharacteristic.value?.toByteArray() ?: ByteArray(0)
            val id = didUpdateValueForCharacteristic.UUID.UUIDString
            // Restored glasses can speak before their session is set up again.
            if (connectedPeripheral?.identifier?.UUIDString != peripheral.identifier.UUIDString || !isConnected()) {
                if (earlyNotifications.size < MAX_EARLY_NOTIFICATIONS) {
                    earlyNotifications += EarlyNotification(id, data, platformElapsedRealtimeMillis())
                }
                return
            }
            onNotificationReceived(id, data)
            when (id.uppercase()) {
                BATTERY_CHARACTERISTIC_UUID -> {
                    pendingBattery?.resume(data.firstOrNull()?.toInt()?.and(0xFF))
                    pendingBattery = null
                }
                FIRMWARE_CHARACTERISTIC_UUID -> {
                    pendingFirmware?.resume(data.decodeToString())
                    pendingFirmware = null
                }
            }
        }

        /** Only for writes the glasses confirm; a refused one was silent before. */
        @ObjCSignatureOverride
        override fun peripheral(
            peripheral: CBPeripheral,
            didWriteValueForCharacteristic: CBCharacteristic,
            error: NSError?,
        ) {
            error?.let { reportGattError("write refused", didWriteValueForCharacteristic, it) }
        }

        @ObjCSignatureOverride
        override fun peripheral(
            peripheral: CBPeripheral,
            didUpdateNotificationStateForCharacteristic: CBCharacteristic,
            error: NSError?,
        ) {
            error?.let { reportGattError("subscription refused", didUpdateNotificationStateForCharacteristic, it) }
        }

        private fun reportGattError(what: String, characteristic: CBCharacteristic, error: NSError) {
            val id = characteristic.UUID.UUIDString
            PlatformLogger.e(TAG, "$what on $id: ${error.localizedDescription}")
            DiagnosticEvents.warn(
                DiagnosticSubsystem.BLE,
                what,
                mapOf("characteristic" to id, "error" to "${error.domain} ${error.code}: ${error.localizedDescription}"),
            )
        }
    }

    /** One link of the pairing check: connect, list the services, read the version strings. Writes only HeyCyan's info request. */
    private class GattProbe(private val peripheral: CBPeripheral) : NSObject(), CBPeripheralDelegateProtocol {
        val identifier: String = peripheral.identifier.UUIDString
        val closed = CompletableDeferred<Unit>()
        var isLinkUp = false
            private set
        private val connected = CompletableDeferred<Boolean>()
        private val listed = CompletableDeferred<List<CBService>?>()
        private val characteristics = mutableMapOf<String, CBCharacteristic>()
        private val awaitingCharacteristics = mutableMapOf<String, CompletableDeferred<Unit>>()
        private val reads = mutableMapOf<String, CompletableDeferred<ByteArray?>>()
        private val subscribed = CompletableDeferred<Boolean>()
        private val deviceInfo = CompletableDeferred<HeyCyanDeviceInfoFrame.Info?>()
        private var infoStream = ByteArray(0)

        fun onConnected() {
            isLinkUp = true
            connected.complete(true)
        }

        fun onClosed() {
            connected.complete(false)
            listed.complete(null)
            awaitingCharacteristics.values.forEach { it.complete(Unit) }
            reads.values.forEach { it.complete(null) }
            subscribed.complete(false)
            deviceInfo.complete(null)
            closed.complete(Unit)
        }

        suspend fun read(): ProtocolEvidence? {
            if (!connected.await()) return null
            peripheral.delegate = this
            peripheral.discoverServices(null)
            val services = listed.await()?.takeIf { it.isNotEmpty() } ?: return null
            val byId = services.associateBy { BleDeviceClassifier.normalizeUuid(it.UUID.UUIDString) }
            byId[DEVICE_INFORMATION]?.let { discover(it) }
            val firmware = readText(FIRMWARE_REVISION)
            val hardware = readText(HARDWARE_REVISION)
            // HeyCyan and AQC list the same services: only the firmware tells them apart.
            val info = byId[BleDeviceClassifier.HEY_CYAN_GATT_SERVICE_UUID]?.takeIf { firmware == null }?.let { readDeviceInfo(it) }
            return ProtocolEvidence(byId.keys.toList(), firmware, hardware, info)
        }

        private suspend fun discover(service: CBService) {
            val done = CompletableDeferred<Unit>()
            awaitingCharacteristics[service.UUID.UUIDString] = done
            peripheral.discoverCharacteristics(null, forService = service)
            withTimeoutOrNull(PROBE_STEP_TIMEOUT_MS) { done.await() }
        }

        private suspend fun readText(uuid: String): String? {
            val characteristic = characteristics[uuid] ?: return null
            val value = CompletableDeferred<ByteArray?>()
            reads[uuid] = value
            peripheral.readValueForCharacteristic(characteristic)
            return withTimeoutOrNull(PROBE_STEP_TIMEOUT_MS) { value.await() }
                ?.decodeToString()?.trim('\u0000', ' ')?.takeIf { it.isNotEmpty() }
        }

        /** Answered before authentication, so locked glasses say it too. */
        private suspend fun readDeviceInfo(service: CBService): HeyCyanDeviceInfoFrame.Info? {
            discover(service)
            val notify = characteristics[HeyCyanDeviceInfoFrame.NOTIFY_UUID] ?: return null
            val write = characteristics[HeyCyanDeviceInfoFrame.WRITE_UUID] ?: return null
            return withTimeoutOrNull(PROBE_STEP_TIMEOUT_MS) {
                peripheral.setNotifyValue(true, forCharacteristic = notify)
                if (!subscribed.await()) return@withTimeoutOrNull null
                val type = if (write.hasProperty(CBCharacteristicPropertyWrite)) CBCharacteristicWriteWithResponse else CBCharacteristicWriteWithoutResponse
                peripheral.writeValue(HeyCyanDeviceInfoFrame.REQUEST.toIosNSData(), forCharacteristic = write, type = type)
                deviceInfo.await()
            }
        }

        override fun peripheral(peripheral: CBPeripheral, didDiscoverServices: NSError?) {
            listed.complete(if (didDiscoverServices == null) peripheral.services.orEmpty().filterIsInstance<CBService>() else null)
        }

        @ObjCSignatureOverride
        override fun peripheral(peripheral: CBPeripheral, didDiscoverCharacteristicsForService: CBService, error: NSError?) {
            didDiscoverCharacteristicsForService.characteristics.orEmpty().filterIsInstance<CBCharacteristic>().forEach {
                characteristics[BleDeviceClassifier.normalizeUuid(it.UUID.UUIDString)] = it
            }
            awaitingCharacteristics[didDiscoverCharacteristicsForService.UUID.UUIDString]?.complete(Unit)
        }

        @ObjCSignatureOverride
        override fun peripheral(peripheral: CBPeripheral, didUpdateValueForCharacteristic: CBCharacteristic, error: NSError?) {
            val id = BleDeviceClassifier.normalizeUuid(didUpdateValueForCharacteristic.UUID.UUIDString)
            val value = didUpdateValueForCharacteristic.value?.toByteArray()?.takeIf { error == null }
            if (id == HeyCyanDeviceInfoFrame.NOTIFY_UUID && value != null) {
                infoStream += value
                HeyCyanDeviceInfoFrame.parse(infoStream)?.let(deviceInfo::complete)
            }
            reads.remove(id)?.complete(value)
        }

        @ObjCSignatureOverride
        override fun peripheral(peripheral: CBPeripheral, didUpdateNotificationStateForCharacteristic: CBCharacteristic, error: NSError?) {
            subscribed.complete(error == null)
        }
    }

    companion object {
        private const val TAG = "IosBleManager"

        // The pairing check, with Android's limits (GattServiceProbe).
        private const val PROBE_ATTEMPTS = 2
        private const val PROBE_TIMEOUT_MS = 18_000L
        private const val PROBE_STEP_TIMEOUT_MS = 3_000L
        private const val PROBE_CLOSE_TIMEOUT_MS = 3_000L
        private const val PROBE_SETTLE_MS = 750L
        private val DEVICE_INFORMATION = BleDeviceClassifier.normalizeUuid("180A")
        private val FIRMWARE_REVISION = BleDeviceClassifier.normalizeUuid("2A26")
        private val HARDWARE_REVISION = BleDeviceClassifier.normalizeUuid("2A27")

        private const val BATTERY_CHARACTERISTIC_UUID = "2A19"
        private const val FIRMWARE_CHARACTERISTIC_UUID = "2A26"

        /** Must stay the same between app versions: iOS finds the kept links by it. */
        private const val RESTORE_IDENTIFIER = "cyanbridge.glasses.central"
        private const val VENDOR_ATTACH_TIMEOUT_MS = 25_000L
        private const val EARLY_NOTIFICATION_MS = 15_000L
        private const val MAX_EARLY_NOTIFICATIONS = 32
        private val UUID_TEXT = Regex("[0-9A-Fa-f]{8}(-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}")
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray {
    val pointer = bytes ?: return ByteArray(0)
    return pointer.readBytes(length.toInt())
}

private fun CBCharacteristic.hasProperty(property: ULong): Boolean =
    (properties and property) != 0UL
