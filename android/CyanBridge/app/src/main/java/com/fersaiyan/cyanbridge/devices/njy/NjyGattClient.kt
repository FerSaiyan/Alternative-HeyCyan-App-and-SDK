package com.fersaiyan.cyanbridge.devices.njy

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.util.Log
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyFrame
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyFrameDecoder
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyProtocol
import java.util.UUID

/**
 * The BLE link to Microwear W AI glasses: one GATT connection, notifications decoded into NJY frames and writes
 * queued one at a time (the glasses take commands as writes without response).
 */
@SuppressLint("MissingPermission") // Callers connect only after the pairing screen got BLUETOOTH_CONNECT.
internal class NjyGattClient(context: Context, private val listener: Listener) {
    interface Listener {
        /** Notifications are on; commands can be sent. */
        fun onReady()

        fun onFrame(frame: NjyFrame)

        fun onDisconnected(reason: String?)
    }

    private val appContext = context.applicationContext
    private val pendingWrites = ArrayDeque<ByteArray>()
    private var decoder = NjyFrameDecoder()
    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var writeInFlight = false
    private var maxWriteSize = DEFAULT_ATT_MTU - ATT_WRITE_OVERHEAD

    @Synchronized
    fun connect(address: String) {
        close()

        val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) {
            listener.onDisconnected("Bluetooth is off")
            return
        }

        gatt = adapter.getRemoteDevice(address).connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    @Synchronized
    fun close() {
        gatt?.let { open ->
            runCatching { open.disconnect() }
            runCatching { open.close() }
        }
        gatt = null
        writeCharacteristic = null
        writeInFlight = false
        pendingWrites.clear()
        decoder = NjyFrameDecoder()
        maxWriteSize = DEFAULT_ATT_MTU - ATT_WRITE_OVERHEAD
    }

    /** Queues [frame]; false when the link is not ready. */
    @Synchronized
    fun send(frame: ByteArray): Boolean {
        if (writeCharacteristic == null) return false

        frame.asIterable().chunked(maxWriteSize).forEach { pendingWrites.addLast(it.toByteArray()) }
        writeNext()

        return true
    }

    @Synchronized
    private fun writeNext() {
        val open = gatt ?: return
        val characteristic = writeCharacteristic ?: return
        if (writeInFlight) return

        val chunk = pendingWrites.removeFirstOrNull() ?: return
        writeInFlight = write(open, characteristic, chunk)

        if (!writeInFlight) {
            Log.w(TAG, "Write refused, dropping ${pendingWrites.size + 1} queued chunk(s)")
            pendingWrites.clear()
        }
    }

    private fun write(open: BluetoothGatt, characteristic: BluetoothGattCharacteristic, chunk: ByteArray): Boolean {
        val writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return open.writeCharacteristic(characteristic, chunk, writeType) == BluetoothGatt.GATT_SUCCESS
        }

        characteristic.writeType = writeType
        @Suppress("DEPRECATION")
        characteristic.value = chunk
        @Suppress("DEPRECATION")
        return open.writeCharacteristic(characteristic)
    }

    @Synchronized
    private fun onWriteFinished() {
        writeInFlight = false
        writeNext()
    }

    @Synchronized
    private fun isCurrent(candidate: BluetoothGatt): Boolean = candidate === gatt

    private fun fail(candidate: BluetoothGatt, reason: String?) {
        if (!isCurrent(candidate)) return

        close()
        listener.onDisconnected(reason)
    }

    @Synchronized
    private fun enableNotifications(open: BluetoothGatt): Boolean {
        val service = open.getService(SERVICE_UUID) ?: return false
        val notify = service.getCharacteristic(NOTIFY_UUID) ?: return false
        val descriptor = notify.getDescriptor(CLIENT_CONFIG_UUID) ?: return false
        writeCharacteristic = service.getCharacteristic(WRITE_UUID) ?: return false

        if (!open.setCharacteristicNotification(notify, true)) return false

        val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return open.writeDescriptor(descriptor, enable) == BluetoothGatt.GATT_SUCCESS
        }

        @Suppress("DEPRECATION")
        descriptor.value = enable
        @Suppress("DEPRECATION")
        return open.writeDescriptor(descriptor)
    }

    private fun onNotification(candidate: BluetoothGatt, value: ByteArray) {
        if (!isCurrent(candidate)) return

        decoder.append(value).forEach(listener::onFrame)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                // The Wi-Fi Direct command is 71 bytes; without a larger MTU it would be split into four writes.
                if (!gatt.requestMtu(REQUESTED_ATT_MTU)) gatt.discoverServices()
                return
            }

            if (newState == BluetoothProfile.STATE_DISCONNECTED) fail(gatt, "Bluetooth link closed (status $status)")
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                synchronized(this@NjyGattClient) { maxWriteSize = mtu - ATT_WRITE_OVERHEAD }
            }
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (!isCurrent(gatt)) return

            if (status != BluetoothGatt.GATT_SUCCESS || !enableNotifications(gatt)) {
                fail(gatt, "These glasses do not expose the Microwear W AI service")
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (!isCurrent(gatt) || descriptor.uuid != CLIENT_CONFIG_UUID) return

            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(gatt, "Could not subscribe to the glasses (status $status)")
                return
            }

            listener.onReady()
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (isCurrent(gatt)) onWriteFinished()
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            onNotification(gatt, value)
        }

        @Deprecated("Android 12 and older deliver notifications through this overload")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            onNotification(gatt, characteristic.value ?: return)
        }
    }

    private companion object {
        const val TAG = "NjyGatt"
        const val DEFAULT_ATT_MTU = 23
        const val REQUESTED_ATT_MTU = 247
        const val ATT_WRITE_OVERHEAD = 3
        val SERVICE_UUID: UUID = UUID.fromString(NjyProtocol.SERVICE_UUID)
        val WRITE_UUID: UUID = UUID.fromString(NjyProtocol.WRITE_UUID)
        val NOTIFY_UUID: UUID = UUID.fromString(NjyProtocol.NOTIFY_UUID)
        val CLIENT_CONFIG_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
