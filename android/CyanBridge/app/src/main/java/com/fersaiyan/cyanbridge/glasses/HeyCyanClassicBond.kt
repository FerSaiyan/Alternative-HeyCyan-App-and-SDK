package com.fersaiyan.cyanbridge.glasses

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.oudmon.ble.base.bluetooth.BleOperateManager

/**
 * The Classic Bluetooth (BR/EDR) bond that puts HeyCyan glasses in the phone's Bluetooth settings and lets Android
 * use them for calls and media (HFP/A2DP). CyanBridge's HeyCyan link is BLE only; the official app creates the bond
 * right after each BLE connection: its address doubles as the Classic one (JieLi dual-mode), it starts a Classic
 * scan one second later, and when the scan finds that address it bonds (vendor `createBondBluetoothJieLi`, BR/EDR),
 * retrying every 5 s until Android reports it bonded. Without this, glasses never paired with the official app had no
 * bond, so no audio. A media sync cancels the scan (Classic discovery slows Wi-Fi Direct).
 */
object HeyCyanClassicBond {
    private const val TAG = "HeyCyanClassicBond"
    private const val SCAN_DELAY_MS = 1_000L
    private const val SCAN_WINDOW_MS = 20_000L
    private const val RETRY_MS = 5_000L
    private const val MAX_BOND_ATTEMPTS = 3
    /** Android asks the user to approve the pairing; give them time once a bond request is out. */
    private const val CONSENT_WAIT_MS = 60_000L

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var target: String? = null
    private var attempts = 0
    /** Android started pairing (BONDING): a later BOND_NONE is the user declining, not a request to repeat. */
    private var sawBonding = false
    /** Addresses whose Classic pairing the user declined this session: don't auto-retry on every reconnect. */
    private val declined = mutableSetOf<String>()
    private var appContext: Context? = null

    private val stopScan = Runnable {
        if (attempts == 0) {
            finish("scan window ended")
        } else {
            // A bond request is out (Android's "Pair?" prompt may be waiting): stop discovering, keep following it.
            appContext?.takeIf { hasPermission(it, connect = false) }
                ?.let { runCatching { BleOperateManager.getInstance().classicBluetoothStopScan() } }
            handler.postDelayed({ finish("no bond within ${CONSENT_WAIT_MS / 1000} s of the request") }, CONSENT_WAIT_MS)
        }
    }

    /** After a HeyCyan BLE connection to [address]: start the Classic scan once if the glasses are not bonded. */
    @SuppressLint("MissingPermission")
    fun onHeyCyanConnected(context: Context, address: String?) {
        if (address.isNullOrBlank() || target != null) return
        if (address.uppercase() in declined) {
            Log.i(TAG, "$address Classic pairing was declined this session; not retrying automatically")
            return
        }
        // A media sync owns the link: a Classic scan/pairing now slows Wi-Fi Direct and churns the BLE link
        // (field log 2026-11-24: repeated connect/declined/disconnect during a sync). Bond after the sync instead.
        if (GlassesSessionCoordinator.currentSession() == GlassesSession.MEDIA_SYNC) {
            Log.i(TAG, "media sync in progress; deferring the Classic bond")
            return
        }
        if (!hasPermission(context, connect = true) || !hasPermission(context, connect = false)) {
            Log.i(TAG, "Bluetooth permissions missing; no Classic bond attempt")
            return
        }
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            Log.i(TAG, "$address already bonded (Classic)")
            return
        }
        appContext = context.applicationContext
        target = address.uppercase()
        attempts = 0
        Log.i(TAG, "$address not bonded; Classic scan in ${SCAN_DELAY_MS} ms")
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "classic bond: scanning")
        handler.postDelayed({
            if (target != null) runCatching { BleOperateManager.getInstance().classicBluetoothStartScan() }
                .onFailure { Log.w(TAG, "Classic scan failed to start", it) }
        }, SCAN_DELAY_MS)
        handler.postDelayed(stopScan, SCAN_DELAY_MS + SCAN_WINDOW_MS)
    }

    /**
     * A Classic scan result (ACTION_FOUND). Bonds when it is the saved HeyCyan glasses ([savedAddress]), whether this
     * object or the user (legacy scan button) started the scan. True when handled.
     */
    @SuppressLint("MissingPermission")
    fun onDeviceFound(context: Context, device: BluetoothDevice, savedAddress: String?): Boolean {
        if (savedAddress.isNullOrBlank() || !device.address.equals(savedAddress, ignoreCase = true)) return false
        if (device.bondState != BluetoothDevice.BOND_NONE) return true
        appContext = context.applicationContext
        if (target == null) target = device.address.uppercase()
        requestBond(device)
        return true
    }

    @SuppressLint("MissingPermission")
    private fun requestBond(device: BluetoothDevice) {
        if (attempts >= MAX_BOND_ATTEMPTS) {
            finish("no bond after $attempts attempts")
            return
        }
        attempts++
        Log.i(TAG, "Bonding ${device.address} over Classic (attempt $attempts/$MAX_BOND_ATTEMPTS)")
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "classic bond: requested", mapOf("attempt" to attempts.toString()))
        // The vendor call bonds over BR/EDR through a hidden API; the public createBond() is the fallback (the
        // official app's own retry) when Android refuses the hidden one.
        runCatching { BleOperateManager.getInstance().createBondBluetoothJieLi(device) }
        handler.postDelayed({
            if (target == null || sawBonding || device.bondState == BluetoothDevice.BOND_BONDED) return@postDelayed
            if (device.bondState == BluetoothDevice.BOND_NONE) runCatching { device.createBond() }
            handler.postDelayed({
                if (target != null && !sawBonding && device.bondState == BluetoothDevice.BOND_NONE) requestBond(device)
            }, RETRY_MS)
        }, 1_500L)
    }

    /** ACTION_BOND_STATE_CHANGED: stop scanning once the glasses are bonded. */
    fun onBondStateChanged(device: BluetoothDevice, state: Int) {
        val wanted = target ?: return
        if (!device.address.equals(wanted, ignoreCase = true)) return
        when (state) {
            BluetoothDevice.BOND_BONDING -> sawBonding = true
            BluetoothDevice.BOND_BONDED -> {
                Log.i(TAG, "${device.address} bonded (Classic)")
                DiagnosticEvents.info(DiagnosticSubsystem.BLE, "classic bond: bonded")
                finish(null)
            }
            BluetoothDevice.BOND_NONE -> if (sawBonding) {
                target?.let { declined += it.uppercase() }
                finish("pairing declined or failed")
            }
        }
    }

    /** A media sync is starting, or the glasses disconnected: stop the Classic scan now. */
    fun cancel(reason: String) {
        if (target != null) finish(reason)
    }

    @SuppressLint("MissingPermission")
    private fun finish(reason: String?) {
        handler.removeCallbacksAndMessages(null)
        val context = appContext
        if (context != null && hasPermission(context, connect = false)) {
            runCatching { BleOperateManager.getInstance().classicBluetoothStopScan() }
        }
        reason?.let {
            Log.i(TAG, "Classic bond attempt stopped: $it")
            DiagnosticEvents.info(DiagnosticSubsystem.BLE, "classic bond: stopped", mapOf("reason" to it))
        }
        target = null
        attempts = 0
        sawBonding = false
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
        if (address.equals(target, ignoreCase = true)) finish("forgetBond requested")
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
