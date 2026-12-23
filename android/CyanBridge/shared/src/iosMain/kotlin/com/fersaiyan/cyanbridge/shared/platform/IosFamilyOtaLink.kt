package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.devices.eyevue.JieliRcsp
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreBluetooth.CBCentralManager
import platform.CoreBluetooth.CBCentralManagerDelegateProtocol
import platform.CoreBluetooth.CBCharacteristic
import platform.CoreBluetooth.CBCharacteristicPropertyWriteWithoutResponse
import platform.CoreBluetooth.CBCharacteristicWriteWithResponse
import platform.CoreBluetooth.CBCharacteristicWriteWithoutResponse
import platform.CoreBluetooth.CBManagerStatePoweredOn
import platform.CoreBluetooth.CBPeripheral
import platform.CoreBluetooth.CBPeripheralDelegateProtocol
import platform.CoreBluetooth.CBPeripheralStateConnected
import platform.CoreBluetooth.CBService
import platform.CoreBluetooth.CBUUID
import platform.Foundation.NSError
import platform.Foundation.NSNumber
import platform.Foundation.NSUUID
import platform.darwin.NSObject

/**
 * A firmware update's own CoreBluetooth connection to one service of the glasses, next to the app's normal one
 * (IosBleManager). iOS shares the radio link between both. The update needs its own because the glasses restart in the
 * middle of it, sometimes with nothing but the update service: the normal connection would run the family's whole
 * setup each time, and its automatic reconnect stays off while the update holds the glasses. Writes wait until iOS
 * has room; without that it drops them silently. Main thread only.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosFamilyOtaLink(serviceUuid: String, writeUuid: String, notifyUuid: String) {
    private val service = CBUUID.UUIDWithString(serviceUuid)
    private val writeId = BleDeviceClassifier.normalizeUuid(writeUuid)
    private val notifyId = BleDeviceClassifier.normalizeUuid(notifyUuid)

    var onBytes: ((ByteArray) -> Unit)? = null

    /** Called when a link ends, whoever ended it. */
    var onLost: () -> Unit = {}

    private val delegate = Delegate()
    private val central: CBCentralManager by lazy { CBCentralManager(delegate = delegate, queue = null) }
    private var peripheral: CBPeripheral? = null
    private var writeCharacteristic: CBCharacteristic? = null
    private var opening: CompletableDeferred<Boolean>? = null
    private var pendingWrite: CompletableDeferred<Boolean>? = null

    val isOpen: Boolean get() = writeCharacteristic != null && peripheral?.state == CBPeripheralStateConnected

    /** Bytes per write that iOS and the glasses accept, at most one attribute (512). */
    val maxWriteLength: Int
        get() = JieliRcsp.attWriteSize((peripheral?.maximumWriteValueLengthForType(writeType())?.toInt() ?: 20) + 3)

    /** Connects, finds the service and turns its notifications on. */
    suspend fun open(identifier: String, timeoutMs: Long): Boolean {
        if (isOpen && peripheral?.identifier?.UUIDString == identifier) return true
        close()
        val ready = withTimeoutOrNull(timeoutMs) {
            while (central.state != CBManagerStatePoweredOn) delay(POLL_MS)
            val target = central.retrievePeripheralsWithIdentifiers(listOf(NSUUID(uUIDString = identifier)))
                .filterIsInstance<CBPeripheral>().firstOrNull() ?: return@withTimeoutOrNull false
            val result = CompletableDeferred<Boolean>()
            opening = result
            peripheral = target
            target.delegate = delegate
            central.connectPeripheral(target, options = null)
            result.await()
        } ?: false
        opening = null
        if (!ready) close()
        PlatformLogger.i(TAG, "Update link ${service.UUIDString}: open=$ready write=$maxWriteLength bytes")
        return ready
    }

    fun close() {
        val target = peripheral ?: return
        forget()
        central.cancelPeripheralConnection(target)
    }

    private fun forget() {
        val wasOpen = writeCharacteristic != null
        peripheral = null
        writeCharacteristic = null
        opening?.complete(false)
        pendingWrite?.complete(false)
        if (wasOpen) onLost()
    }

    private fun writeType() =
        if ((writeCharacteristic?.properties ?: 0uL) and CBCharacteristicPropertyWriteWithoutResponse != 0uL) {
            CBCharacteristicWriteWithoutResponse
        } else {
            CBCharacteristicWriteWithResponse
        }

    /** Writes [data] in order, cut to the link's size; false as soon as a piece could not be handed over. */
    suspend fun write(data: ByteArray): Boolean {
        val size = maxWriteLength
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + size, data.size)
            if (!writePiece(data.copyOfRange(offset, end))) return false
            offset = end
        }
        return true
    }

    private suspend fun writePiece(piece: ByteArray): Boolean {
        val target = peripheral ?: return false
        val characteristic = writeCharacteristic ?: return false
        if (writeType() == CBCharacteristicWriteWithResponse) {
            val written = CompletableDeferred<Boolean>()
            pendingWrite = written
            target.writeValue(piece.toNSData(), forCharacteristic = characteristic, type = CBCharacteristicWriteWithResponse)
            return (withTimeoutOrNull(WRITE_TIMEOUT_MS) { written.await() } ?: false).also { pendingWrite = null }
        }
        val room = withTimeoutOrNull(WRITE_TIMEOUT_MS) {
            while (isOpen && !target.canSendWriteWithoutResponse) delay(ROOM_POLL_MS)
            isOpen
        } ?: false
        if (!room) return false
        target.writeValue(piece.toNSData(), forCharacteristic = characteristic, type = CBCharacteristicWriteWithoutResponse)
        return true
    }

    private inner class Delegate : NSObject(), CBCentralManagerDelegateProtocol, CBPeripheralDelegateProtocol {
        override fun centralManagerDidUpdateState(central: CBCentralManager) {
            if (central.state != CBManagerStatePoweredOn) forget()
        }

        override fun centralManager(central: CBCentralManager, didConnectPeripheral: CBPeripheral) {
            if (!isCurrent(didConnectPeripheral)) return
            didConnectPeripheral.discoverServices(listOf(service))
        }

        @ObjCSignatureOverride
        override fun centralManager(central: CBCentralManager, didFailToConnectPeripheral: CBPeripheral, error: NSError?) {
            if (isCurrent(didFailToConnectPeripheral)) opening?.complete(false)
        }

        @ObjCSignatureOverride
        override fun centralManager(central: CBCentralManager, didDisconnectPeripheral: CBPeripheral, error: NSError?) {
            if (!isCurrent(didDisconnectPeripheral)) return
            PlatformLogger.i(TAG, "Update link ended: ${error?.localizedDescription ?: "requested"}")
            forget()
        }

        override fun peripheral(peripheral: CBPeripheral, didDiscoverServices: NSError?) {
            if (!isCurrent(peripheral)) return
            val found = peripheral.services?.filterIsInstance<CBService>()?.firstOrNull { it.UUID == service }
            if (didDiscoverServices != null || found == null) opening?.complete(false) else peripheral.discoverCharacteristics(null, forService = found)
        }

        @ObjCSignatureOverride
        override fun peripheral(peripheral: CBPeripheral, didDiscoverCharacteristicsForService: CBService, error: NSError?) {
            if (!isCurrent(peripheral)) return
            val found = didDiscoverCharacteristicsForService.characteristics.orEmpty().filterIsInstance<CBCharacteristic>()
            val write = found.firstOrNull { id(it) == writeId }
            val notify = found.firstOrNull { id(it) == notifyId }
            if (error != null || write == null || notify == null) {
                opening?.complete(false)
                return
            }
            writeCharacteristic = write
            peripheral.setNotifyValue(true, forCharacteristic = notify)
        }

        @ObjCSignatureOverride
        override fun peripheral(peripheral: CBPeripheral, didUpdateNotificationStateForCharacteristic: CBCharacteristic, error: NSError?) {
            if (isCurrent(peripheral) && id(didUpdateNotificationStateForCharacteristic) == notifyId) {
                opening?.complete(error == null && didUpdateNotificationStateForCharacteristic.isNotifying)
            }
        }

        @ObjCSignatureOverride
        override fun peripheral(peripheral: CBPeripheral, didUpdateValueForCharacteristic: CBCharacteristic, error: NSError?) {
            if (error != null || !isCurrent(peripheral) || id(didUpdateValueForCharacteristic) != notifyId) return
            didUpdateValueForCharacteristic.value?.toKotlinBytes()?.let { onBytes?.invoke(it) }
        }

        @ObjCSignatureOverride
        override fun peripheral(peripheral: CBPeripheral, didWriteValueForCharacteristic: CBCharacteristic, error: NSError?) {
            pendingWrite?.complete(error == null)
        }

        /** The glasses changed their services under this link (restart into the update mode): start over cleanly. */
        override fun peripheral(peripheral: CBPeripheral, didModifyServices: List<*>) {
            if (isCurrent(peripheral) && didModifyServices.filterIsInstance<CBService>().any { it.UUID == service }) close()
        }
    }

    private fun isCurrent(other: CBPeripheral) = peripheral?.identifier == other.identifier

    private fun id(characteristic: CBCharacteristic) = BleDeviceClassifier.normalizeUuid(characteristic.UUID.UUIDString)

    private companion object {
        const val TAG = "IosFamilyOtaLink"
        const val POLL_MS = 100L
        const val ROOM_POLL_MS = 5L
        const val WRITE_TIMEOUT_MS = 5_000L
    }
}
