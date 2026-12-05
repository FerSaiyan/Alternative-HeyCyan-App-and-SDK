package com.fersaiyan.cyanbridge.devices

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesProtocolDetector
import com.fersaiyan.cyanbridge.shared.devices.HeyCyanDeviceInfoFrame
import com.fersaiyan.cyanbridge.shared.devices.ProtocolDetection
import com.fersaiyan.cyanbridge.shared.devices.ProtocolEvidence
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Pairing-time protocol check: a short BLE GATT connection that lists the glasses' services and reads who they are,
 * so the family chosen by name can be checked against the protocol the glasses really speak (log_mwrbx20e
 * "M89-S-0395" was set to HeyCyan by hand, had no HeyCyan service, and every command was dropped). The link is always
 * disconnected, closed and settled before the family's own manager connects.
 *
 * Besides the service list it reads the Device Information firmware/hardware revisions and, for HeyCyan-protocol
 * glasses without them, the 0x43 device-info reply: HeyCyan and AQC glasses have the same services and differ only
 * in these strings ("A02S_…" vs "AQC14M08_…").
 *
 * Field reports up to 2026-11-30: 4 of 31 checks failed as "no service list" (one try, 8 s, no reason recorded), and
 * after a 1.5 s settle one phone's next connection found an empty service list. Now: two tries, the failing stage and
 * GATT status are recorded, and the close is waited for.
 */
object GattServiceProbe {
    data class Result(
        val address: String,
        val services: List<String>,
        val detected: DeviceClass?,
        val detection: ProtocolDetection? = null,
        val disFirmware: String? = null,
        val disHardware: String? = null,
        val deviceInfo: HeyCyanDeviceInfoFrame.Info? = null,
        val attempts: Int = 1,
        val elapsedMs: Long = 0,
        /** Stage and GATT status of a failed earlier attempt, or null. */
        val failedStage: String? = null,
        val gattStatus: Int? = null,
    )

    /** The last probe in this process, for support reports. */
    @Volatile var last: Result? = null
        private set

    /** The last probe that got no service list after every attempt, for support reports. */
    @Volatile var lastFailure: Map<String, String>? = null
        private set

    /**
     * The address being probed, until its link is closed and settled. The probe's own ACL connect/disconnect must not
     * start the app's auto-connect (BluetoothReceiver): that connected the HeyCyan SDK while the pairing screen was
     * still open, the dashboard missed the connected event and showed the glasses as disconnected.
     */
    @Volatile private var probingAddress: String? = null

    fun isProbing(address: String?): Boolean = address != null && address.equals(probingAddress, ignoreCase = true)

    private const val TAG = "GattServiceProbe"
    private const val ATTEMPTS = 2
    private const val CONNECT_TIMEOUT_MS = 10_000L
    private const val DISCOVER_TIMEOUT_MS = 8_000L
    private const val OP_TIMEOUT_MS = 2_000L
    private const val DEVICE_INFO_TIMEOUT_MS = 3_000L
    private const val RETRY_DELAY_MS = 1_500L
    /** Wait until the stack reports the link down, then give it a moment before the next connect. */
    private const val CLOSE_WAIT_MS = 3_000L
    private const val SETTLE_AFTER_CLOSE_MS = 750L

    private val DIS_SERVICE = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
    private val DIS_FIRMWARE = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
    private val DIS_HARDWARE = UUID.fromString("00002a27-0000-1000-8000-00805f9b34fb")
    private val HEY_CYAN_SERVICE = UUID.fromString(BleDeviceClassifier.HEY_CYAN_GATT_SERVICE_UUID)
    private val HEY_CYAN_WRITE = UUID.fromString(HeyCyanDeviceInfoFrame.WRITE_UUID)
    private val HEY_CYAN_NOTIFY = UUID.fromString(HeyCyanDeviceInfoFrame.NOTIFY_UUID)
    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** Null when the glasses could not be reached or listed (the caller then connects as chosen). */
    @SuppressLint("MissingPermission")
    suspend fun probe(context: Context, address: String): Result? {
        val manager = context.getSystemService(BluetoothManager::class.java) ?: return null
        val device = runCatching { manager.adapter.getRemoteDevice(address) }.getOrNull() ?: return null
        probingAddress = address
        val started = SystemClock.elapsedRealtime()
        var failure: Attempt.Failed? = null
        try {
            for (attempt in 1..ATTEMPTS) {
                when (val outcome = Attempt(context, manager, device).run()) {
                    is Attempt.Listed -> {
                        val evidence = ProtocolEvidence(outcome.services, outcome.disFirmware, outcome.disHardware, outcome.deviceInfo)
                        val detection = GlassesProtocolDetector.detect(evidence)
                        val result = Result(
                            address, outcome.services, detection?.family, detection, outcome.disFirmware,
                            outcome.disHardware, outcome.deviceInfo, attempt, SystemClock.elapsedRealtime() - started,
                            failure?.stage, failure?.status,
                        )
                        Log.i(TAG, "Glasses $address services=${outcome.services} detected=${detection ?: "none"} attempt=$attempt")
                        last = result
                        return result
                    }
                    is Attempt.Failed -> {
                        failure = outcome
                        Log.w(TAG, "Attempt $attempt for $address failed at ${outcome.stage} status=${outcome.status}")
                        if (attempt < ATTEMPTS) delay(RETRY_DELAY_MS)
                    }
                }
            }
        } finally {
            probingAddress = null
        }
        val fields = mapOf(
            "reason" to "no service list",
            "stage" to (failure?.stage ?: "unknown"),
            "status" to (failure?.status?.toString() ?: ""),
            "attempts" to ATTEMPTS.toString(),
            "ms" to (SystemClock.elapsedRealtime() - started).toString(),
            "bonded" to (device.bondState == BluetoothDevice.BOND_BONDED).toString(),
            "device_type" to device.type.toString(),
        )
        lastFailure = fields
        DiagnosticEvents.warn(DiagnosticSubsystem.BLE, "pairing protocol check failed", fields)
        return null
    }

    /** One connect -> discover -> identify -> close cycle. */
    @SuppressLint("MissingPermission")
    private class Attempt(val context: Context, val manager: BluetoothManager, val device: BluetoothDevice) {
        sealed interface Outcome
        class Listed(
            val services: List<String>,
            val disFirmware: String?,
            val disHardware: String?,
            val deviceInfo: HeyCyanDeviceInfoFrame.Info?,
        ) : Outcome
        class Failed(val stage: String, val status: Int?) : Outcome

        private val connected = CompletableDeferred<Boolean>()
        private val discovered = CompletableDeferred<Int>()
        @Volatile private var op: CompletableDeferred<Pair<Int, ByteArray?>>? = null
        private val notified = ByteArrayOutputStream()
        @Volatile private var notifiedSignal: CompletableDeferred<Unit>? = null
        @Volatile private var lastStatus: Int? = null

        private val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                lastStatus = status
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> connected.complete(status == BluetoothGatt.GATT_SUCCESS)
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        connected.complete(false)
                        discovered.complete(-1)
                        op?.complete(-1 to null)
                        notifiedSignal?.complete(Unit)
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                lastStatus = status
                discovered.complete(status)
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                @Suppress("DEPRECATION")
                op?.complete(status to characteristic.value)
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) {
                op?.complete(status to value)
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                op?.complete(status to null)
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                op?.complete(status to null)
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                onNotify(characteristic.uuid, characteristic.value)
            }

            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                onNotify(characteristic.uuid, value)
            }
        }

        private fun onNotify(uuid: UUID, value: ByteArray?) {
            if (uuid != HEY_CYAN_NOTIFY || value == null) return
            synchronized(notified) { notified.write(value) }
            notifiedSignal?.complete(Unit)
        }

        suspend fun run(): Outcome {
            val gatt = try {
                device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            } catch (error: Exception) {
                Log.w(TAG, "connectGatt failed for ${device.address}", error)
                null
            } ?: return Failed("connect", null)
            try {
                if (withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connected.await() } != true) return Failed("connect", lastStatus)
                if (!gatt.discoverServices()) return Failed("discover", null)
                if (withTimeoutOrNull(DISCOVER_TIMEOUT_MS) { discovered.await() } != BluetoothGatt.GATT_SUCCESS) {
                    return Failed("discover", lastStatus)
                }
                val services = gatt.services.map { it.uuid.toString().lowercase() }
                // An empty list is a stale stack cache (seen right after another connection), not glasses without services.
                if (services.isEmpty()) return Failed("discover_empty", lastStatus)
                val disFirmware = readString(gatt, DIS_FIRMWARE)
                val disHardware = readString(gatt, DIS_HARDWARE)
                val deviceInfo = if (disFirmware == null && gatt.getService(HEY_CYAN_SERVICE) != null) readHeyCyanDeviceInfo(gatt) else null
                return Listed(services, disFirmware, disHardware, deviceInfo)
            } finally {
                runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
                settle()
            }
        }

        private suspend fun settle() {
            val deadline = SystemClock.elapsedRealtime() + CLOSE_WAIT_MS
            while (SystemClock.elapsedRealtime() < deadline &&
                runCatching { manager.getConnectionState(device, BluetoothProfile.GATT) }.getOrNull() != BluetoothProfile.STATE_DISCONNECTED
            ) {
                delay(100)
            }
            delay(SETTLE_AFTER_CLOSE_MS)
        }

        private suspend fun gattOp(start: () -> Boolean): Pair<Int, ByteArray?>? {
            val pending = CompletableDeferred<Pair<Int, ByteArray?>>()
            op = pending
            if (!start()) return null
            return withTimeoutOrNull(OP_TIMEOUT_MS) { pending.await() }.also { op = null }
        }

        private suspend fun readString(gatt: BluetoothGatt, uuid: UUID): String? {
            val characteristic = gatt.getService(DIS_SERVICE)?.getCharacteristic(uuid) ?: return null
            val (status, value) = gattOp { gatt.readCharacteristic(characteristic) } ?: return null
            if (status != BluetoothGatt.GATT_SUCCESS || value == null) return null
            return value.decodeToString().trim('\u0000', ' ').takeIf { it.isNotEmpty() }
        }

        /**
         * 0x43 device info: notifications on de5bf729, then one 8-byte write on de5bf72a. Read-only on the glasses and
         * answered before authentication.
         */
        @Suppress("DEPRECATION")
        private suspend fun readHeyCyanDeviceInfo(gatt: BluetoothGatt): HeyCyanDeviceInfoFrame.Info? {
            val service = gatt.getService(HEY_CYAN_SERVICE) ?: return null
            val notify = service.getCharacteristic(HEY_CYAN_NOTIFY) ?: return null
            val write = service.getCharacteristic(HEY_CYAN_WRITE) ?: return null
            val cccd = notify.getDescriptor(CCCD) ?: return null
            if (!gatt.setCharacteristicNotification(notify, true)) return null
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            gattOp { gatt.writeDescriptor(cccd) } ?: return null
            write.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            write.value = HeyCyanDeviceInfoFrame.REQUEST
            gattOp { gatt.writeCharacteristic(write) } ?: return null
            return withTimeoutOrNull(DEVICE_INFO_TIMEOUT_MS) {
                var info: HeyCyanDeviceInfoFrame.Info? = null
                while (info == null) {
                    val signal = CompletableDeferred<Unit>()
                    notifiedSignal = signal
                    info = HeyCyanDeviceInfoFrame.parse(synchronized(notified) { notified.toByteArray() })
                    if (info == null) signal.await()
                }
                info
            }
        }
    }
}
