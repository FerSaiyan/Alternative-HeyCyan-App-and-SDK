package com.fersaiyan.cyanbridge.glasses

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.communication.LargeDataHandler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The Classic Bluetooth (BR/EDR) bond that puts HeyCyan glasses in the phone's Bluetooth settings and lets Android
 * use them for calls and media (HFP/A2DP). CyanBridge's HeyCyan link is BLE only; without this bond there is no audio,
 * and some glasses keep dropping the link and reconnecting (log_mxdg5r6y).
 *
 * Same flow as the official app: its BLE address doubles as the Classic one (JieLi dual-mode), it starts a Classic
 * scan one second after connecting and bonds when the scan finds that address (vendor `createBondBluetoothJieLi`,
 * BR/EDR). While there is no bond it sends `openBT` three seconds after connecting, which turns the glasses' Classic
 * Bluetooth on, and scans again. [ClassicBondPlan] decides the retries; when they run out [status] asks the user.
 * An exclusive glasses workflow (media sync, firmware update) postpones everything: Classic discovery slows Wi-Fi Direct.
 */
object HeyCyanClassicBond {
    enum class Status {
        /** Bonded, not connected, or still trying quietly. */
        IDLE,

        /** The automatic tries ended without a bond: offer "Pair audio". */
        NEEDS_USER,

        /** Pairing because the user asked for it. */
        PAIRING_FOR_USER,
    }

    private const val TAG = "HeyCyanClassicBond"
    private const val SCAN_DELAY_MS = 1_000L
    private const val OPEN_BT_DELAY_MS = 3_000L
    /** Time for the glasses to become visible after `openBT`. */
    private const val OPEN_BT_SETTLE_MS = 500L
    /** Android's inquiry takes about 12 s. */
    private const val SCAN_WINDOW_MS = 14_000L
    private const val PUBLIC_BOND_DELAY_MS = 1_500L
    /** No BONDING this long after a request: Android ignored it. */
    private const val REQUEST_IGNORED_MS = 6_500L
    private const val RETRY_MS = 5_000L
    /** Android asks the user to approve the pairing; give them time once a bond request is out. */
    private const val CONSENT_WAIT_MS = 60_000L
    private const val SESSION_POLL_MS = 5_000L

    private val handler = Handler(Looper.getMainLooper())
    private val plans = mutableMapOf<String, ClassicBondPlan>()
    private val _status = MutableStateFlow(Status.IDLE)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** The connected HeyCyan glasses; null while they are disconnected. */
    @Volatile private var connected: String? = null
    /** The glasses being paired now. */
    @Volatile private var target: String? = null
    /** A bond request is out for [target]; a scan result must not send a second one. */
    private var requested = false
    /** Android started pairing (BONDING): a later BOND_NONE is this attempt's result. */
    private var sawBonding = false
    private var askedByUser = false
    private var appContext: Context? = null

    /** After a HeyCyan BLE connection to [address]: pair its Classic side unless it is bonded already. */
    fun onHeyCyanConnected(context: Context, address: String?) {
        if (address.isNullOrBlank()) return
        appContext = context.applicationContext
        connected = address.uppercase()
        if (target != null) return
        if (isBonded(context, address) == true) {
            Log.i(TAG, "$address already bonded (Classic)")
            _status.value = Status.IDLE
            return
        }
        if (!plan(address).mayStartAutomatically()) {
            Log.i(TAG, "$address: no more automatic Classic pairing this session")
            _status.value = Status.NEEDS_USER
            return
        }
        startWhenGlassesAreFree()
    }

    /** The dashboard's "Pair audio" button. */
    fun pairNow(context: Context) {
        val address = connected ?: return
        appContext = context.applicationContext
        if (isBonded(context, address) == true) {
            _status.value = Status.IDLE
            return
        }
        stop()
        plan(address).reset()
        askedByUser = true
        _status.value = Status.PAIRING_FOR_USER
        startWhenGlassesAreFree()
    }

    private fun plan(address: String) = plans.getOrPut(address.uppercase()) { ClassicBondPlan() }

    /** A media sync or firmware update owns the link: look again every few seconds until it ends. */
    private fun startWhenGlassesAreFree() {
        handler.removeCallbacksAndMessages(null)
        val address = connected ?: return
        val context = appContext ?: return
        val session = GlassesSessionCoordinator.currentSession()
        if (session != null) {
            handler.postDelayed(::startWhenGlassesAreFree, SESSION_POLL_MS)
            return
        }
        if (!hasPermission(context, connect = true) || !hasPermission(context, connect = false)) {
            Log.i(TAG, "Bluetooth permissions missing; no Classic bond attempt")
            _status.value = Status.IDLE
            return
        }
        if (isBonded(context, address) != false) {
            _status.value = Status.IDLE
            return
        }
        target = address
        requested = false
        sawBonding = false
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "classic bond: scanning")
        if (askedByUser) {
            openAndScan()
        } else {
            handler.postDelayed(::scan, SCAN_DELAY_MS)
            handler.postDelayed({ if (!requested) openAndScan() }, OPEN_BT_DELAY_MS)
        }
    }

    /** Official app: `openBT` (0x49 02 01) makes the glasses' Classic side discoverable, then a new scan. */
    private fun openAndScan() {
        if (target == null) return
        requested = false
        sawBonding = false
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "classic bond: open BT")
        runCatching { LargeDataHandler.getInstance().openBT() }.onFailure { Log.w(TAG, "openBT failed", it) }
        handler.postDelayed({
            stopDiscovery()
            scan()
        }, OPEN_BT_SETTLE_MS)
        handler.removeCallbacks(scanEnded)
        handler.postDelayed(scanEnded, OPEN_BT_SETTLE_MS + SCAN_WINDOW_MS)
    }

    private fun scan() {
        if (target == null || requested) return
        runCatching { BleOperateManager.getInstance().classicBluetoothStartScan() }
            .onFailure { Log.w(TAG, "Classic scan failed to start", it) }
    }

    private val scanEnded = Runnable {
        val address = target
        if (address != null && !requested) follow(plan(address).onScanEmpty(), "not found by the scan")
    }

    private fun follow(step: ClassicBondPlan.Step, reason: String) {
        val address = target ?: return
        handler.removeCallbacksAndMessages(null)
        when (step) {
            ClassicBondPlan.Step.OPEN_AND_SCAN -> openAndScan()
            ClassicBondPlan.Step.BOND_BY_ADDRESS -> {
                val adapter = appContext?.getSystemService(BluetoothManager::class.java)?.adapter
                val device = runCatching { adapter?.getRemoteDevice(address) }.getOrNull()
                if (device == null) finish(reason, needsUser = true) else requestBond(device)
            }
            ClassicBondPlan.Step.ASK_USER -> finish(reason, needsUser = true)
        }
    }

    /**
     * A Classic scan result (ACTION_FOUND). Bonds when it is the saved glasses ([savedAddress]), whether this object
     * or the user (legacy scan button, another family's pairing) started the scan. True when handled.
     */
    @SuppressLint("MissingPermission")
    fun onDeviceFound(context: Context, device: BluetoothDevice, savedAddress: String?): Boolean {
        if (savedAddress.isNullOrBlank() || !device.address.equals(savedAddress, ignoreCase = true)) return false
        if (device.bondState != BluetoothDevice.BOND_NONE) return true
        appContext = context.applicationContext
        if (target == null) target = device.address.uppercase()
        if (!requested) requestBond(device)
        return true
    }

    @SuppressLint("MissingPermission")
    private fun requestBond(device: BluetoothDevice) {
        requested = true
        handler.removeCallbacksAndMessages(null)
        stopDiscovery()  // Android can't page the glasses well while it is discovering.
        Log.i(TAG, "Bonding ${device.address} over Classic")
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "classic bond: requested")
        // The vendor call bonds over BR/EDR through a hidden API; the public createBond() is the fallback (the
        // official app's own retry) when Android refuses the hidden one.
        runCatching { BleOperateManager.getInstance().createBondBluetoothJieLi(device) }
        handler.postDelayed({
            if (!sawBonding && device.bondState == BluetoothDevice.BOND_NONE) runCatching { device.createBond() }
        }, PUBLIC_BOND_DELAY_MS)
        handler.postDelayed({
            if (!sawBonding && device.bondState == BluetoothDevice.BOND_NONE) bondFailed(device, reason = -1)
        }, REQUEST_IGNORED_MS)
        handler.postDelayed({ finish("no answer to the pairing request", needsUser = true) }, CONSENT_WAIT_MS)
    }

    /** ACTION_BOND_STATE_CHANGED; [reason] is Android's unbond reason (-1: none sent). */
    fun onBondStateChanged(device: BluetoothDevice, state: Int, reason: Int) {
        val wanted = target ?: return
        if (!device.address.equals(wanted, ignoreCase = true)) return
        when (state) {
            BluetoothDevice.BOND_BONDING -> sawBonding = true
            BluetoothDevice.BOND_BONDED -> {
                Log.i(TAG, "${device.address} bonded (Classic)")
                DiagnosticEvents.info(DiagnosticSubsystem.BLE, "classic bond: bonded")
                plan(wanted).reset()
                finish(null, needsUser = false)
            }
            BluetoothDevice.BOND_NONE -> if (sawBonding) bondFailed(device, reason)
        }
    }

    private fun bondFailed(device: BluetoothDevice, reason: Int) {
        val address = target ?: return
        Log.i(TAG, "$address: pairing ended without a bond (reason $reason)")
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "classic bond: failed", mapOf("reason" to reason.toString()))
        handler.removeCallbacksAndMessages(null)
        requested = false
        sawBonding = false
        val step = plan(address).onBondFailed(reason)
        if (address != connected) {
            // Not the connected HeyCyan glasses (a scan for another family found its own): only a request that Android
            // ignored is repeated.
            if (reason == -1 && step != ClassicBondPlan.Step.ASK_USER) requestBond(device) else finish("pairing failed", needsUser = false)
        } else if (step == ClassicBondPlan.Step.ASK_USER) {
            follow(step, "pairing failed")
        } else {
            handler.postDelayed({ follow(step, "pairing failed") }, RETRY_MS)
        }
    }

    /** A media sync is starting: stop the Classic scan and go on after it. */
    fun postpone(reason: String) {
        if (target == null) return
        finish(reason, needsUser = false)
        if (connected != null) handler.postDelayed(::startWhenGlassesAreFree, SESSION_POLL_MS)
    }

    /** The glasses' BLE link dropped. A pairing Android is already showing goes on: it does not need the BLE link. */
    fun onHeyCyanDisconnected() {
        connected = null
        if (target != null && sawBonding) return
        handler.removeCallbacksAndMessages(null)
        if (target != null) finish("glasses disconnected", needsUser = false) else _status.value = Status.IDLE
    }

    private fun finish(reason: String?, needsUser: Boolean) {
        stop()
        reason?.let {
            Log.i(TAG, "Classic bond attempt stopped: $it")
            DiagnosticEvents.info(DiagnosticSubsystem.BLE, "classic bond: stopped", mapOf("reason" to it))
        }
        _status.value = if (needsUser && connected != null) Status.NEEDS_USER else Status.IDLE
    }

    private fun stop() {
        handler.removeCallbacksAndMessages(null)
        stopDiscovery()
        target = null
        requested = false
        sawBonding = false
        askedByUser = false
    }

    private fun stopDiscovery() {
        val context = appContext ?: return
        if (!hasPermission(context, connect = false)) return
        runCatching { BleOperateManager.getInstance().classicBluetoothStopScan() }
    }

    /** Whether [address] has a Classic bond (support reports); null when unknown. */
    @SuppressLint("MissingPermission")
    fun isBonded(context: Context, address: String?): Boolean? {
        if (address.isNullOrBlank() || !hasPermission(context, connect = true)) return null
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return null
        return runCatching { adapter.getRemoteDevice(address).bondState == BluetoothDevice.BOND_BONDED }.getOrNull()
    }

    /** Outcome of clearing the phone's stored bond for the glasses (after a hardware factory reset). */
    enum class ForgetResult {
        /** removeBond started — the stale pairing is being cleared; a fresh re-pair can now form. */
        REMOVED,

        /** The phone had no bond for this address; nothing to clear (already fine to re-pair). */
        NOT_BONDED,

        /** The platform blocked the hidden removeBond API; the caller must fall back to Bluetooth settings. */
        BLOCKED,

        /** Missing BLUETOOTH_CONNECT. */
        NO_PERMISSION,

        /** No adapter / bad address. */
        UNAVAILABLE,
    }

    /**
     * Clear the phone's stored Bluetooth bond for [address].
     *
     * A glasses hardware factory reset wipes the glasses' link key, but the phone keeps its bond entry, and
     * [onHeyCyanConnected] skips re-pairing while it still reports [BluetoothDevice.BOND_BONDED] — so the glasses
     * won't reconnect cleanly until the stale bond is gone. This removes it so the next connection pairs fresh,
     * without sending the user to Bluetooth settings. [BluetoothDevice.removeBond] is a hidden API (same lane as
     * [BleOperateManager.createBondBluetoothJieLi]); when the platform blocks the reflection call this returns
     * [ForgetResult.BLOCKED] and the caller opens Bluetooth settings instead.
     *
     * Call this only once the glasses are disconnected (after the reset) — on a live, correctly-bonded link it would
     * tear down the connection.
     */
    @SuppressLint("MissingPermission")
    fun forgetBond(context: Context, address: String?): ForgetResult {
        if (address.isNullOrBlank()) return ForgetResult.UNAVAILABLE
        if (!hasPermission(context, connect = true)) return ForgetResult.NO_PERMISSION
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return ForgetResult.UNAVAILABLE
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return ForgetResult.UNAVAILABLE
        if (device.bondState == BluetoothDevice.BOND_NONE) return ForgetResult.NOT_BONDED
        // If we were mid-bond for this address, stop following it first.
        if (address.equals(target, ignoreCase = true)) finish("forgetBond requested", needsUser = false)
        return runCatching {
            val started = BluetoothDevice::class.java.getMethod("removeBond").invoke(device) as? Boolean ?: false
            if (started) {
                Log.i(TAG, "removeBond started for $address")
                DiagnosticEvents.info(DiagnosticSubsystem.BLE, "classic bond: removeBond")
                ForgetResult.REMOVED
            } else {
                Log.w(TAG, "removeBond returned false for $address")
                ForgetResult.BLOCKED
            }
        }.getOrElse {
            Log.w(TAG, "removeBond reflection blocked", it)
            ForgetResult.BLOCKED
        }
    }

    private fun hasPermission(context: Context, connect: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val permission = if (connect) Manifest.permission.BLUETOOTH_CONNECT else Manifest.permission.BLUETOOTH_SCAN
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }
}
