package com.fersaiyan.cyanbridge.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager
import com.fersaiyan.cyanbridge.devices.meizumyvu.MeizuMyvuManager
import com.fersaiyan.cyanbridge.devices.memomind.MemoMindManager
import com.fersaiyan.cyanbridge.devices.mentra.MentraLiveManager
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager
import com.fersaiyan.cyanbridge.devices.njy.NjyManager
import com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsManager
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraSdkModel
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.hjq.permissions.Permission
import com.hjq.permissions.XXPermissions
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.bluetooth.DeviceManager
import com.oudmon.ble.base.communication.LargeDataHandler
import com.oudmon.ble.base.communication.utils.ByteUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the BLE side of the glasses connected while the app process is alive.
 *
 * The official HeyCyan app aggressively reconnects in the background; this is a
 * lightweight version that:
 * - reconnects to the last bound device address if present
 * - otherwise tries a best-effort fallback using already-bonded devices
 * - reapplies user-hidden maximum capture-duration defaults after reconnect
 */
object AutoPairManager {
    private const val TAG = "AutoPair"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var started = false

    /**
     * When true, automatic reconnect attempts are disabled until the user manually
     * initiates pairing/reconnect again (or the app process is restarted).
     */
    @Volatile
    private var suppressAutoReconnect: Boolean = false

    fun setAutoReconnectSuppressed(suppressed: Boolean, reason: String) {
        suppressAutoReconnect = suppressed
        Log.i(TAG, "autoReconnectSuppressed=$suppressed ($reason)")
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.BLE,
            if (suppressed) "auto-reconnect off" else "auto-reconnect on",
            mapOf("reason" to reason),
        )
    }

    fun start(context: Context) {
        if (started) return
        started = true

        val appContext = context.applicationContext
        Log.i(TAG, "AutoPairManager started")

        // Immediate attempt on app startup.
        requestConnect(appContext, reason = "startup")

        // Periodic reconnect loop (only while process stays alive).
        scope.launch {
            var backoffMs = 5_000L
            while (isActive) {
                if (suppressAutoReconnect) {
                    // User explicitly disconnected; keep the list stable until manual reconnect.
                    // Recorded (folds into one event) so a report shows why nothing reconnects.
                    com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
                        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.BLE,
                        "auto-pair skipped",
                        mapOf(
                            "family" to DeviceProfileStore.selectedClass(appContext).name,
                            "reason" to "loop",
                            "suppressed" to "true",
                        ),
                    )
                    delay(10_000L)
                    continue
                }

                val selectedClass = DeviceProfileStore.selectedClass(appContext)
                // The Mentra SDK runs its own link-loss and Bluetooth-on reconnects.
                if (MentraSdkModel.usesMentraSdk(selectedClass) || selectedClass == DeviceClass.META_RAYBAN) {
                    delay(20_000L)
                    continue
                }
                val connected = BleOperateManager.getInstance().isConnected
                if (selectedClass == DeviceClass.EYEVUE) {
                    // EyevueManager reconnects on its own (background connection plus a filtered
                    // scan); this only makes sure its loop runs. No direct attempts from here.
                    ensureEyevue(appContext, reason = "loop")
                    backoffMs = 5_000L
                    delay(20_000L)
                    continue
                }
                if (selectedClass == DeviceClass.MEMOMIND) {
                    if (MemoMindManager.getInstance(appContext).isConnected()) {
                        backoffMs = 5_000L
                        delay(20_000L)
                        continue
                    }
                }
                if (selectedClass == DeviceClass.TUNEBUDS) {
                    if (TuneBudsManager.getInstance(appContext).isConnected()) {
                        backoffMs = 5_000L
                        delay(20_000L)
                        continue
                    }
                }
                if (selectedClass == DeviceClass.MOYOUNG_W620) {
                    if (MoyoungW620Manager.getInstance(appContext).isConnected()) {
                        backoffMs = 5_000L
                        delay(20_000L)
                        continue
                    }
                }
                if (selectedClass == DeviceClass.NJY) {
                    if (NjyManager.getInstance(appContext).isConnected()) {
                        backoffMs = 5_000L
                        delay(20_000L)
                        continue
                    }
                }
                if (connected && selectedClass == DeviceClass.HEY_CYAN) {
                    scheduleHeyCyanMaximumDurations()
                    backoffMs = 5_000L
                    delay(20_000L)
                    continue
                }
                if (!connected) heyCyanDurationsApplied.set(false)

                val attempted = tryConnectOnce(appContext, reason = "loop")
                if (!attempted) {
                    // Nothing to connect to (no saved MAC / no permissions)
                    delay(30_000L)
                    continue
                }

                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
            }
        }
    }

    fun requestConnect(context: Context, reason: String) {
        if (suppressAutoReconnect) {
            Log.d(TAG, "Skipping auto-pair ($reason): suppressed")
            return
        }
        val appContext = context.applicationContext
        if (MentraSdkModel.usesMentraSdk(DeviceProfileStore.selectedClass(appContext))) {
            scope.launch { reconnectMentraLive(appContext, reason) }
            return
        }
        scope.launch {
            tryConnectOnce(appContext, reason)
        }
    }

    /**
     * Glasses on the Mentra SDK reconnect the SDK's way: restore the saved device as the SDK
     * default and call connectDefault (see MentraLiveManager.reconnectSaved and
     * reconnectSavedDisplay).
     */
    private fun reconnectMentraLive(context: Context, reason: String) {
        val profile = DeviceProfileStore.loadLastSelected(context) ?: return
        val model = MentraSdkModel.forClass(profile.selectedClass) ?: return
        val manager = MentraLiveManager.getInstance(context)
        if (model == MentraSdkModel.LIVE) {
            manager.reconnectSaved(profile.advertisedName, profile.macAddress, reason)
        } else {
            manager.reconnectSavedDisplay(model, reason)
        }
    }

    fun requestConnectToMac(context: Context, mac: String, reason: String) {
        if (MentraSdkModel.usesMentraSdk(DeviceProfileStore.selectedClass(context))) {
            if (!suppressAutoReconnect) {
                val appContext = context.applicationContext
                scope.launch { reconnectMentraLive(appContext, reason) }
            }
            return
        }
        if (DeviceProfileStore.selectedClass(context) == DeviceClass.EYEVUE) {
            if (suppressAutoReconnect) {
                Log.d(TAG, "Skipping Eyevue reconnect ($reason): suppressed")
                return
            }
            // The saved glasses' link came up: they are on and nearby.
            if (ensureEyevue(context, reason)) EyevueManager.getInstance(context).onGlassesNearby(mac)
            return
        }
        if (DeviceProfileStore.selectedClass(context) == DeviceClass.TUNEBUDS) {
            if (suppressAutoReconnect) {
                Log.d(TAG, "Skipping TuneBuds reconnect ($reason): suppressed")
                return
            }
            TuneBudsManager.getInstance(context).connect(mac)
            return
        }
        if (DeviceProfileStore.selectedClass(context) == DeviceClass.MOYOUNG_W620) {
            if (suppressAutoReconnect) {
                Log.d(TAG, "Skipping MoYoung reconnect ($reason): suppressed")
                return
            }
            MoyoungW620Manager.getInstance(context).connect(mac)
            return
        }
        if (DeviceProfileStore.selectedClass(context) == DeviceClass.NJY) {
            if (suppressAutoReconnect) {
                Log.d(TAG, "Skipping Microwear W AI reconnect ($reason): suppressed")
                return
            }
            NjyManager.getInstance(context).connect(mac)
            return
        }
        if (DeviceProfileStore.selectedClass(context) == DeviceClass.MEMOMIND) {
            if (suppressAutoReconnect) {
                Log.d(TAG, "Skipping MemoMind reconnect ($reason): suppressed")
                return
            }
            MemoMindManager.getInstance(context).connect(mac)
            return
        }
        if (DeviceProfileStore.isMetaSelected(context) || DeviceProfileStore.isMeizuMyvuSelected(context)) {
            Log.d(TAG, "Skipping vendor reconnect for selected non-HeyCyan glasses ($reason)")
            return
        }
        if (suppressAutoReconnect) {
            Log.d(TAG, "Skipping auto-pair ($reason): suppressed")
            return
        }
        val appContext = context.applicationContext
        scope.launch {
            tryConnectToMacOnce(appContext, mac, reason)
        }
    }

    private fun canReadBluetoothState(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
    }

    private fun isBluetoothEnabled(): Boolean {
        return try {
            BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
        } catch (e: Exception) {
            false
        }
    }

    private fun looksLikeGlasses(context: Context, device: BluetoothDevice): Boolean {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val name = device.name ?: return false
        return name.contains("HeyCyan", ignoreCase = true) ||
            name.contains("Cyan", ignoreCase = true) ||
            name.startsWith("O_") ||
            name.startsWith("Q_") ||
            name.contains("W620", ignoreCase = true) ||
            name.contains("MoYoung", ignoreCase = true)
    }

    private fun getTargetMac(context: Context): String? {
        // Pairing persists the user's explicit selection independently of the vendor SDK.
        // Prefer it so devices with names outside our fallback heuristics still reconnect.
        val profile = DeviceProfileStore.loadLastSelected(context)
        if (profile?.selectedClass == DeviceClass.MOYOUNG_W620) {
            profile.macAddress.takeIf { it.isNotBlank() }?.let {
                MoyoungW620Manager.getInstance(context).connect(it, profile.advertisedName)
            }
            return null
        }
        if (profile?.selectedClass == DeviceClass.META_RAYBAN) {
            // Meta owns its transport through DAT. Never hand its Bluetooth identity to
            // the Oudmon connector, even when the device is also visible to Android BLE.
            Log.d(TAG, "Skipping vendor reconnect for selected Meta Ray-Ban")
            return null
        }
        val profileMac = profile
            ?.macAddress
            ?.trim()
            ?.takeIf { it.isNotBlank() }
        if (profileMac != null) {
            updateSdkReconnectMac(profileMac)
            return profileMac
        }

        val saved = DeviceManager.getInstance().deviceAddress
        if (!saved.isNullOrBlank()) return saved

        if (!canReadBluetoothState(context)) return null
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return null
        val bonded = try {
            adapter.bondedDevices
        } catch (e: SecurityException) {
            null
        } ?: return null

        val candidate = bonded.firstOrNull { looksLikeGlasses(context, it) } ?: return null
        val mac = candidate.address

        updateSdkReconnectMac(mac)

        return mac
    }

    /** Best-effort bridge for SDK builds where the saved address is writable. */
    private fun updateSdkReconnectMac(mac: String) {
        try {
            val dm = DeviceManager.getInstance()
            val method = dm.javaClass.methods.firstOrNull {
                it.name == "setDeviceAddress" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == String::class.java
            }
            method?.invoke(dm, mac)
        } catch (_: Throwable) {
            // Some vendor SDK builds expose the address as read-only.
        }
    }

    /**
     * @return true if we attempted a connection.
     */
    private fun tryConnectOnce(context: Context, reason: String): Boolean =
        tryConnectOnceInner(context, reason).also { attempted ->
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.BLE,
                if (attempted) "auto-pair attempt" else "auto-pair skipped",
                mapOf(
                    "family" to DeviceProfileStore.selectedClass(context).name,
                    "reason" to reason,
                    "suppressed" to suppressAutoReconnect.toString(),
                ),
            )
        }

    private fun tryConnectOnceInner(context: Context, reason: String): Boolean {
        if (MentraSdkModel.usesMentraSdk(DeviceProfileStore.selectedClass(context))) return false
        if (suppressAutoReconnect) {
            Log.d(TAG, "Skipping auto-pair ($reason): suppressed")
            return false
        }
        // Before the Bluetooth check: EyevueManager shows "Bluetooth is off" and resumes on its own.
        if (DeviceProfileStore.selectedClass(context) == DeviceClass.EYEVUE) return ensureEyevue(context, reason)
        if (!isBluetoothEnabled()) {
            Log.d(TAG, "Skipping auto-pair ($reason): Bluetooth disabled")
            return false
        }

        val profile = DeviceProfileStore.loadLastSelected(context)
        if (profile?.selectedClass == DeviceClass.MEIZU_MYVU) {
            val address = profile.macAddress.takeIf { it.isNotBlank() } ?: return false
            val manager = MeizuMyvuManager.getInstance(context)
            if (manager.isReady()) return true
            if (!manager.shouldRequestConnection()) {
                Log.d(TAG, "Auto-pair ($reason): MYVU transport or upstream retry already active")
                return true
            }
            Log.i(TAG, "Auto-pair ($reason): starting MYVU foreground connection")
            manager.connect(address)
            return true
        }
        if (profile?.selectedClass == DeviceClass.MEMOMIND) {
            val address = profile.macAddress.takeIf { it.isNotBlank() } ?: return false
            val manager = MemoMindManager.getInstance(context)
            if (manager.isConnected()) return true
            Log.i(TAG, "Auto-pair ($reason): MemoMind SPP")
            manager.connect(address, profile.advertisedName)
            return true
        }
        if (profile?.selectedClass == DeviceClass.TUNEBUDS) {
            val address = profile.macAddress.takeIf { it.isNotBlank() } ?: return false
            Log.i(TAG, "Auto-pair ($reason): TuneBuds RFCOMM $address")
            TuneBudsManager.getInstance(context).connect(address, profile.advertisedName)
            return true
        }
        if (profile?.selectedClass == DeviceClass.MOYOUNG_W620) {
            val address = profile.macAddress.takeIf { it.isNotBlank() } ?: return false
            Log.i(TAG, "Auto-pair ($reason): MoYoung BLE $address")
            MoyoungW620Manager.getInstance(context).connect(address, profile.advertisedName)
            return true
        }
        if (profile?.selectedClass == DeviceClass.NJY) {
            val address = profile.macAddress.takeIf { it.isNotBlank() } ?: return false
            Log.i(TAG, "Auto-pair ($reason): Microwear W AI BLE $address")
            NjyManager.getInstance(context).connect(address, profile.advertisedName)
            return true
        }

        val mac = getTargetMac(context)
        if (mac.isNullOrBlank()) {
            Log.d(TAG, "Skipping auto-pair ($reason): no saved/bonded glasses MAC")
            return false
        }

        val mgr = BleOperateManager.getInstance()
        if (mgr.isConnected) {
            if (profile?.selectedClass == DeviceClass.HEY_CYAN) scheduleHeyCyanMaximumDurations()
            return true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !XXPermissions.isGranted(context, Permission.BLUETOOTH_CONNECT)
        ) {
            Log.d(TAG, "Skipping auto-pair ($reason): missing BLUETOOTH_CONNECT")
            return false
        }

        Log.i(TAG, "Auto-pair ($reason): connectDirectly($mac)")
        try {
            mgr.reConnectMac = mac
        } catch (_: Throwable) {
            // Optional; some SDK builds may not expose this.
        }
        mgr.connectDirectly(mac)
        if (profile?.selectedClass == DeviceClass.HEY_CYAN) scheduleHeyCyanMaximumDurations()
        return true
    }

    private fun tryConnectToMacOnce(context: Context, mac: String, reason: String): Boolean {
        if (MentraSdkModel.usesMentraSdk(DeviceProfileStore.selectedClass(context))) return false
        if (suppressAutoReconnect) {
            Log.d(TAG, "Skipping auto-pair ($reason): suppressed")
            return false
        }
        if (mac.isBlank()) return false
        if (!isBluetoothEnabled()) return false

        if (DeviceProfileStore.selectedClass(context) == DeviceClass.EYEVUE) {
            return ensureEyevue(context, reason)
        }
        if (DeviceProfileStore.selectedClass(context) == DeviceClass.TUNEBUDS) {
            TuneBudsManager.getInstance(context).connect(mac)
            return true
        }
        if (DeviceProfileStore.selectedClass(context) == DeviceClass.MOYOUNG_W620) {
            MoyoungW620Manager.getInstance(context).connect(mac)
            return true
        }
        if (DeviceProfileStore.selectedClass(context) == DeviceClass.NJY) {
            NjyManager.getInstance(context).connect(mac)
            return true
        }

        val mgr = BleOperateManager.getInstance()
        if (mgr.isConnected) {
            if (DeviceProfileStore.selectedClass(context) == DeviceClass.HEY_CYAN) {
                scheduleHeyCyanMaximumDurations()
            }
            return true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !XXPermissions.isGranted(context, Permission.BLUETOOTH_CONNECT)
        ) {
            return false
        }

        Log.i(TAG, "Auto-pair ($reason): connectDirectly($mac)")
        try {
            mgr.reConnectMac = mac
        } catch (_: Throwable) {
        }
        mgr.connectDirectly(mac)
        if (DeviceProfileStore.selectedClass(context) == DeviceClass.HEY_CYAN) {
            scheduleHeyCyanMaximumDurations()
        }
        return true
    }

    /**
     * Starts EyevueManager's link loop for the saved EyeVue glasses unless it already runs (never a
     * second attempt). The maximum recording length is re-sent on every connection.
     * @return false when no EyeVue glasses are saved.
     */
    private fun ensureEyevue(context: Context, reason: String): Boolean {
        val profile = DeviceProfileStore.loadLastSelected(context)
            ?.takeIf { it.selectedClass == DeviceClass.EYEVUE && it.macAddress.isNotBlank() }
        if (profile == null) {
            Log.d(TAG, "Skipping Eyevue auto-connect ($reason): no saved EyeVue glasses")
            return false
        }
        val manager = EyevueManager.getInstance(context)
        manager.recordingSecondsOnConnect = EYEVUE_MAX_RECORDING_SECONDS
        manager.ensureConnection(profile.macAddress, profile.advertisedName)
        return true
    }

    /**
     * The maximum capture durations are a setting on the glasses, so they are sent once per connection. They
     * use the same command type as the media-sync Wi-Fi start, and the vendor SDK keeps one pending reply per
     * command type: re-sending them during a sync took the Wi-Fi start's reply (false "did not acknowledge
     * transfer mode" errors).
     */
    private val heyCyanDurationsApplied = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The HeyCyan link went down: the next connection gets the durations again. */
    fun onHeyCyanDisconnected() {
        heyCyanDurationsApplied.set(false)
    }

    private fun scheduleHeyCyanMaximumDurations() {
        if (!heyCyanDurationsApplied.compareAndSet(false, true)) return
        scope.launch {
            val manager = BleOperateManager.getInstance()
            repeat(60) {
                if (manager.isConnected) {
                    if (GlassesSessionCoordinator.isOwnedBy(GlassesSession.MEDIA_SYNC)) {
                        // Never during a sync; a later loop tick applies them.
                        heyCyanDurationsApplied.set(false)
                        return@launch
                    }
                    setHeyCyanCaptureDuration(dataType = 0x02, seconds = HEY_CYAN_MAX_VIDEO_SECONDS)
                    delay(150L)
                    setHeyCyanCaptureDuration(dataType = 0x06, seconds = HEY_CYAN_MAX_AUDIO_SECONDS)
                    return@launch
                }
                delay(100L)
            }
            heyCyanDurationsApplied.set(false)
            Log.w(TAG, "HeyCyan maximum capture durations were not applied: connection timed out")
        }
    }

    private fun setHeyCyanCaptureDuration(dataType: Int, seconds: Int) {
        if (!BleOperateManager.getInstance().isConnected) return
        val command = byteArrayOf(
            0x02,
            dataType.toByte(),
            0x00,
            ByteUtil.loword(seconds).toByte(),
            ByteUtil.hiword(seconds).toByte(),
        )
        LargeDataHandler.getInstance().glassesControl(command) { _, response ->
            Log.i(TAG, "Applied HeyCyan maximum capture duration type=$dataType seconds=$seconds response=${response.dataType}")
        }
    }

    private const val HEY_CYAN_MAX_VIDEO_SECONDS = 720
    private const val HEY_CYAN_MAX_AUDIO_SECONDS = 7_200
    private const val EYEVUE_MAX_RECORDING_SECONDS = 600
}
