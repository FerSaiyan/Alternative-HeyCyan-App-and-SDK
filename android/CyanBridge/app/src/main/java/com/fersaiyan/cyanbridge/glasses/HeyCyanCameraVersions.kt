package com.fersaiyan.cyanbridge.glasses

import android.content.Context
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.ui.MyApplication
import com.oudmon.ble.base.bluetooth.DeviceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The camera chip version of each pair of HeyCyan glasses, remembered between connections: a video that starts right
 * after connecting knows it without asking. Read again on every connection, also without a screen.
 */
internal object HeyCyanCameraVersions {
    private const val READ_DELAY_MS = 4_000L // The connect-time reads come first.

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var readJob: Job? = null

    /** What the glasses reported before a camera update; they may repeat it until they connect again. */
    @Volatile private var replaced: String? = null

    @Synchronized
    fun onConnected(context: Context) {
        replaced = null
        readJob?.cancel()
        readJob = scope.launch {
            delay(READ_DELAY_MS)
            // The reader hands the reply to onRead.
            if (DeviceProfileStore.selectedClass(context) == DeviceClass.HEY_CYAN) GlassesDeviceInfoReader.readGlassesDeviceInfo()
        }
    }

    @Synchronized
    fun onDisconnected() {
        readJob?.cancel()
        GlassesWifiChipInfo.clear()
    }

    fun onRead(version: String?, address: String? = connectedAddress(), context: Context? = app()) {
        val read = version?.trim().orEmpty()
        if (context == null || address == null || read.isEmpty() || read.equals(replaced, ignoreCase = true)) return
        AppPrefs.DeviceProfile.cameraFirmware[key(address)][context] = read
    }

    /** Null: not known, or a camera update ran since. */
    fun known(context: Context, address: String? = connectedAddress() ?: AppPrefs.DeviceProfile.lastMac[context]): String? =
        address?.let { AppPrefs.DeviceProfile.cameraFirmware[key(it)][context].orEmpty().ifEmpty { null } }

    /** A camera update is about to be sent. */
    fun forget(context: Context, address: String? = connectedAddress()) {
        if (address == null) return
        replaced = known(context, address) ?: replaced
        AppPrefs.DeviceProfile.cameraFirmware[key(address)][context] = ""
    }

    private fun key(address: String) = address.trim().uppercase().replace(':', '_')

    private fun connectedAddress(): String? =
        runCatching { DeviceManager.getInstance().deviceAddress }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    private fun app(): Context? = runCatching { MyApplication.getInstance() as Context? }.getOrNull()
}
