package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.bridge.core.DisplayOnlyAdapter
import com.fersaiyan.cyanbridge.shared.devices.moyoung.MoyoungDisplay
import com.fersaiyan.cyanbridge.shared.devices.moyoung.MoyoungDisplayPort
import com.fersaiyan.cyanbridge.shared.devices.moyoung.MoyoungPacket
import com.fersaiyan.cyanbridge.shared.devices.moyoung.MoyoungPacketExchange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The display of MoYoung glasses on iPhone. MoYoung's SDK keeps its connection to itself, so the display's commands go
 * through a second one to the same glasses ([IosFamilyOtaLink]); iOS shares the radio link between both. It only
 * stays open for glasses that say they have a display.
 */
internal class IosMoyoungDisplay(private val scope: CoroutineScope) {
    private val link = IosFamilyOtaLink(SERVICE_UUID, WRITE_UUID, NOTIFY_UUID)
    private val display: MoyoungDisplay = MoyoungDisplay(object : MoyoungDisplayPort {
        override suspend fun send(packet: MoyoungPacket) = exchange.send(packet)
    })
    private val exchange = MoyoungPacketExchange(onPacket = { display.onPacket(it) }) { bytes ->
        // The link belongs to the main thread; the display session runs beside it.
        withContext(Dispatchers.Main) { link.isOpen && link.write(bytes) }
    }
    private var job: Job? = null

    val adapter = DisplayOnlyAdapter("moyoung_w620", "MoYoung / W620", display)

    init {
        link.onBytes = exchange::onBytes
        link.onLost = ::onLost
    }

    /** The SDK is connected to the glasses with the CoreBluetooth [identifier]. */
    fun connect(identifier: suspend () -> String?) {
        job?.cancel()
        job = scope.launch {
            // The SDK's connect-time reads come first.
            delay(START_DELAY_MS)
            val id = identifier() ?: return@launch
            if (!link.open(id, OPEN_TIMEOUT_MS)) return@launch
            display.onConnected()
            val available = display.available.value
            PlatformLogger.i(TAG, "Display: $available")
            if (available) adapter.setReady(true) else link.close()
        }
    }

    fun disconnect() {
        job?.cancel()
        job = null
        link.close()
        onLost()
    }

    private fun onLost() {
        exchange.reset()
        display.onDisconnected()
        adapter.setReady(false)
    }

    private companion object {
        const val TAG = "IosMoyoungDisplay"
        const val SERVICE_UUID = "FEA8"
        const val WRITE_UUID = "FE11"
        const val NOTIFY_UUID = "FE10"
        const val START_DELAY_MS = 7_000L
        const val OPEN_TIMEOUT_MS = 15_000L
    }
}
