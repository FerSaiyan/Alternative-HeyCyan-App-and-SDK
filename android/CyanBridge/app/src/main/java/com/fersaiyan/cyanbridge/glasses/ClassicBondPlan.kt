package com.fersaiyan.cyanbridge.glasses

/**
 * What to try next while pairing the glasses' Classic Bluetooth (audio), kept per address for the app session.
 *
 * A pairing that ends without a bond is usually not the user saying no (field log_mx356wm8: two failures five seconds
 * after the request, then a success), so it is retried; only Android's "canceled" reason stops the automatic tries.
 */
internal class ClassicBondPlan {
    enum class Step {
        /** Ask the glasses to turn their Classic Bluetooth on, then scan for them. */
        OPEN_AND_SCAN,

        /** The scan never sees the glasses: page their address directly. */
        BOND_BY_ADDRESS,

        /** Stop trying alone; the dashboard offers "Pair audio". */
        ASK_USER,
    }

    private var canceledByUser = false
    private var failures = 0
    private var emptyScans = 0
    private var triedByAddress = false

    /** A new BLE connection: true when pairing may start without the user asking. */
    fun mayStartAutomatically(): Boolean {
        emptyScans = 0
        triedByAddress = false
        return !canceledByUser && failures < MAX_FAILURES
    }

    fun onScanEmpty(): Step {
        emptyScans++
        return when {
            emptyScans < MAX_EMPTY_SCANS -> Step.OPEN_AND_SCAN
            !triedByAddress -> Step.BOND_BY_ADDRESS.also { triedByAddress = true }
            else -> Step.ASK_USER
        }
    }

    /** [reason] is Android's unbond reason, or -1 when it sent none. */
    fun onBondFailed(reason: Int): Step {
        if (reason == UNBOND_REASON_AUTH_CANCELED) canceledByUser = true
        failures++
        return if (canceledByUser || triedByAddress || failures >= MAX_FAILURES) Step.ASK_USER else Step.OPEN_AND_SCAN
    }

    /** Bonded, or the user pressed "Pair audio". */
    fun reset() {
        canceledByUser = false
        failures = 0
        emptyScans = 0
        triedByAddress = false
    }

    companion object {
        /** BluetoothDevice.UNBOND_REASON_AUTH_CANCELED (hidden constant): pairing canceled on the phone. */
        const val UNBOND_REASON_AUTH_CANCELED = 3
        const val MAX_FAILURES = 3
        const val MAX_EMPTY_SCANS = 2
    }
}
