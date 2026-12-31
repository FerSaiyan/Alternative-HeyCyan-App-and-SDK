package com.fersaiyan.cyanbridge.devices.moyoung

import android.bluetooth.BluetoothGattCharacteristic
import android.util.Log
import com.fersaiyan.cyanbridge.shared.devices.moyoung.MoyoungPacket
import com.fersaiyan.cyanbridge.shared.devices.moyoung.MoyoungPacketAssembler
import com.moyoung.glasses.conn.CRPBleConnection

/**
 * Reads the packets of the glasses along with MoYoung's SDK, whose published version drops those of the display.
 * The SDK has no way in for this, so its packet reader is replaced by one that passes everything on.
 */
internal class MoyoungSdkTap private constructor(private val onPacket: (MoyoungPacket) -> Unit) : com.moyoung.i.a() {
    private val packets = MoyoungPacketAssembler()

    @Volatile private var closed = false

    @Synchronized
    override fun a(characteristic: BluetoothGattCharacteristic) {
        @Suppress("DEPRECATION") val value = characteristic.value
        // Before the SDK, which answers what waits for this packet.
        if (!closed && value != null && characteristic.uuid.toString().startsWith(NOTIFY_PREFIX, ignoreCase = true)) {
            runCatching { packets.add(value.copyOf()).forEach(onPacket) }.onFailure { Log.w(TAG, "Packet not read", it) }
        }
        super.a(characteristic)
    }

    fun close() {
        closed = true
    }

    companion object {
        private const val TAG = "MoyoungSdkTap"
        private const val NOTIFY_PREFIX = "0000fe10"

        /** Null when the SDK is built differently from the one this was written for; the display is then not used. */
        fun install(connection: CRPBleConnection, onPacket: (MoyoungPacket) -> Unit): MoyoungSdkTap? = runCatching {
            val tap = MoyoungSdkTap(onPacket)
            // The connection sets its listeners on the reader; the GATT callback feeds it. Both must be the same one.
            val reader = field(connection.javaClass, com.moyoung.i.a::class.java)
            val callback = field(connection.javaClass, com.moyoung.f.a::class.java)
            val fed = field(com.moyoung.f.a::class.java, com.moyoung.i.a::class.java)
            fed.set(callback.get(connection), tap)
            reader.set(connection, tap)
            tap
        }.onFailure { Log.w(TAG, "The display channel is not available: $it") }.getOrNull()

        private fun field(owner: Class<*>, type: Class<*>) =
            generateSequence(owner) { it.superclass }.flatMap { it.declaredFields.asSequence() }.first { it.type == type }.apply { isAccessible = true }
    }
}
