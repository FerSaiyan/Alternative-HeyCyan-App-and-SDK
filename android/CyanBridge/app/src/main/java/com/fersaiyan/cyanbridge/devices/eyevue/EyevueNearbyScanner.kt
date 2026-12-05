package com.fersaiyan.cyanbridge.devices.eyevue

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

/**
 * A low-power BLE scan filtered to the saved glasses, used while they are off or out of range. The
 * filter runs in the Bluetooth controller on most phones, so it also works with the screen off.
 */
internal class EyevueNearbyScanner(private val context: Context) {
    private companion object {
        const val TAG = "EyevueScan"

        /** Android blocks an app's scans after five starts within 30 s. */
        const val MIN_START_SPACING_MS = 6_500L
    }

    private var lastStartAt = 0L

    /**
     * Suspends until the glasses advertise and returns true. Returns false at once when no scan can
     * run (permission, adapter or the scan itself refused); the caller then relies on Android's
     * background connection alone.
     */
    @SuppressLint("MissingPermission")
    suspend fun awaitAdvertising(address: String, name: String?): Boolean {
        if (!canScan()) return false
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return false
        if (!adapter.isEnabled) return false
        val scanner = adapter.bluetoothLeScanner ?: return false
        val filters = buildList {
            val upper = address.trim().uppercase()
            if (BluetoothAdapter.checkBluetoothAddress(upper)) add(ScanFilter.Builder().setDeviceAddress(upper).build())
            name?.trim()?.takeIf { it.isNotEmpty() }?.let { add(ScanFilter.Builder().setDeviceName(it).build()) }
        }
        if (filters.isEmpty()) return false
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build()
        val seen = CompletableDeferred<Boolean>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (seen.complete(true)) Log.i(TAG, "Eyevue glasses advertising (rssi=${result.rssi})")
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                if (results.isNotEmpty() && seen.complete(true)) Log.i(TAG, "Eyevue glasses advertising")
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "Eyevue nearby scan failed: $errorCode")
                seen.complete(false)
            }
        }
        val wait = lastStartAt + MIN_START_SPACING_MS - SystemClock.elapsedRealtime()
        if (wait > 0) delay(wait)
        lastStartAt = SystemClock.elapsedRealtime()
        val started = runCatching { scanner.startScan(filters, settings, callback) }
        if (started.isFailure) {
            Log.w(TAG, "Eyevue nearby scan did not start: ${started.exceptionOrNull()?.message}")
            return false
        }
        return try {
            seen.await()
        } finally {
            runCatching { if (adapter.isEnabled) scanner.stopScan(callback) }
        }
    }

    private fun canScan(): Boolean {
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
    }
}
