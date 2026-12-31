package com.fersaiyan.cyanbridge.ota.family

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.shared.devices.eyevue.JieliRcsp
import com.fersaiyan.cyanbridge.shared.ota.RcspLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * The JieLi update service (AE00) on a Bluetooth connection of its own, next to the one of the glasses' SDK, for
 * [com.fersaiyan.cyanbridge.shared.ota.EyevueRcspUpdate]. One operation at a time, as the update asks for them.
 */
@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
internal class JieliRcspGattLink(context: Context, private val address: String) : RcspLink {
    private val appContext = context.applicationContext
    private var gatt: BluetoothGatt? = null
    private var input: BluetoothGattCharacteristic? = null
    private var mtu = DEFAULT_MTU

    private enum class Step { CONNECT, DISCOVER, NOTIFY, MTU, WRITE }

    /** The operation in flight; [done] is true when it worked, false when it or the link failed. */
    private class Pending(val step: Step, val done: CompletableDeferred<Boolean> = CompletableDeferred())

    @Volatile private var pending: Pending? = null

    @Volatile override var isConnected = false
        private set

    @Volatile override var authenticated = false

    @Volatile override var onBytes: ((ByteArray) -> Unit)? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(source: BluetoothGatt, status: Int, state: Int) {
            if (source !== gatt && gatt != null) return
            val connected = status == BluetoothGatt.GATT_SUCCESS && state == BluetoothProfile.STATE_CONNECTED
            isConnected = connected
            if (!connected) {
                Log.i(TAG, "Update link ended (status $status)")
                authenticated = false
                input = null
            }
            pending?.takeIf { !connected || it.step == Step.CONNECT }?.done?.complete(connected)
        }

        override fun onMtuChanged(source: BluetoothGatt, value: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = value
            // Also called when the SDK's connection changed the MTU.
            finished(Step.MTU, status)
        }

        override fun onServicesDiscovered(source: BluetoothGatt, status: Int) = finished(Step.DISCOVER, status)

        override fun onDescriptorWrite(source: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = finished(Step.NOTIFY, status)

        override fun onCharacteristicWrite(source: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
            finished(Step.WRITE, status)

        @Deprecated("Android 12 and older")
        override fun onCharacteristicChanged(source: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == NOTIFY) characteristic.value?.copyOf()?.let { onBytes?.invoke(it) }
        }

        private fun finished(step: Step, status: Int) {
            pending?.takeIf { it.step == step }?.done?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }
    }

    suspend fun open(): Boolean {
        close()
        val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter ?: return false
        return operation(Step.CONNECT, CONNECT_TIMEOUT_MS) {
            gatt = adapter.getRemoteDevice(address).connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)
            gatt != null
        }.also { if (!it) close() }
    }

    fun close() {
        isConnected = false
        authenticated = false
        input = null
        mtu = DEFAULT_MTU
        gatt?.let {
            it.disconnect()
            it.close()
        }
        gatt = null
    }

    override suspend fun enable(): Boolean {
        if (!isConnected) return false
        if (input != null) return true
        val link = gatt ?: return false
        if (!operation(Step.DISCOVER) { link.discoverServices() }) return false
        val service = link.getService(SERVICE) ?: return false
        val write = service.getCharacteristic(WRITE) ?: return false
        val notify = service.getCharacteristic(NOTIFY) ?: return false
        val descriptor = notify.getDescriptor(CLIENT_CONFIG) ?: return false
        if (!link.setCharacteristicNotification(notify, true)) return false
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (!operation(Step.NOTIFY) { link.writeDescriptor(descriptor) }) return false
        // Without a larger MTU the update only takes longer.
        operation(Step.MTU) { link.requestMtu(MTU) }
        input = write
        return isConnected
    }

    override suspend fun write(data: ByteArray): Boolean {
        val link = gatt ?: return false
        val target = input ?: return false
        val piece = JieliRcsp.attWriteSize(mtu)
        for (offset in data.indices step piece) {
            val sent = operation(Step.WRITE) {
                target.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                target.value = data.copyOfRange(offset, minOf(offset + piece, data.size))
                link.writeCharacteristic(target)
            }
            if (!sent) return false
        }
        return true
    }

    override suspend fun reopen(): Boolean = open()

    private suspend fun operation(step: Step, timeoutMs: Long = OPERATION_TIMEOUT_MS, start: () -> Boolean): Boolean {
        val answer = Pending(step)
        pending = answer
        return try {
            start() && withTimeoutOrNull(timeoutMs) { answer.done.await() } == true
        } finally {
            pending = null
        }
    }

    private companion object {
        const val TAG = "JieliRcspLink"
        const val DEFAULT_MTU = 23

        /** What MoYoung's SDK asks for. */
        const val MTU = 500
        const val CONNECT_TIMEOUT_MS = 12_000L
        const val OPERATION_TIMEOUT_MS = 6_000L
        val SERVICE: UUID = UUID.fromString(JieliRcsp.SERVICE_UUID)
        val WRITE: UUID = UUID.fromString(JieliRcsp.WRITE_UUID)
        val NOTIFY: UUID = UUID.fromString(JieliRcsp.NOTIFY_UUID)
        val CLIENT_CONFIG: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
