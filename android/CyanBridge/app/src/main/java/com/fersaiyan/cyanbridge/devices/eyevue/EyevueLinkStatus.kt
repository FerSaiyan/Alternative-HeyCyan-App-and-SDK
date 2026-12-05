package com.fersaiyan.cyanbridge.devices.eyevue

/**
 * Where the EyeVue link stands. The dashboard shows [label] as the connection headline, so it is also
 * what TalkBack reads; glasses that are off or out of range are a normal state, not an error.
 */
enum class EyevueLinkPhase(val protocolState: String) {
    /** Not asked to connect, or the user pressed Disconnect: no reconnect runs. */
    IDLE("DISCONNECTED"),

    /** An active connection attempt, or the link is up and being set up. */
    CONNECTING("CONNECTING"),

    CONNECTED("CONNECTED"),

    /** Off or out of range: Android connects in the background once the glasses advertise again. */
    WAITING("WAITING"),

    BLUETOOTH_OFF("ERROR"),

    PERMISSION_MISSING("ERROR"),

    /** The glasses are advertising nearby but several connection attempts in a row failed. */
    FAILING("ERROR"),
    ;

    val label: String
        get() = when (this) {
            IDLE -> "Eyevue disconnected"
            CONNECTING -> "Connecting to Eyevue"
            CONNECTED -> "Eyevue connected"
            WAITING -> "Eyevue disconnected — will reconnect when the glasses are on and nearby"
            BLUETOOTH_OFF -> "Bluetooth is off — turn it on to connect Eyevue"
            PERMISSION_MISSING -> "Eyevue needs the Nearby devices permission to connect"
            FAILING -> "Eyevue is nearby but not connecting — still trying. Turning the glasses off and on may help"
        }

    /** A reconnect is still running in this phase. */
    val reconnecting: Boolean
        get() = this == WAITING || this == FAILING
}

/**
 * Pacing for direct connection attempts made because the glasses were seen advertising (a scan hit,
 * or their Classic link came up). Only these attempts count towards [failing]: an attempt made
 * while the glasses may simply be off proves nothing.
 */
internal class EyevueReconnectBackoff(
    private val delaysMs: LongArray = longArrayOf(3_000L, 10_000L, 30_000L, 60_000L),
    private val failuresBeforeError: Int = 3,
) {
    var failures: Int = 0
        private set

    val failing: Boolean get() = failures >= failuresBeforeError

    /** Records a failed attempt and returns how long to wait before the next one. */
    fun onFailure(): Long {
        failures++
        return delaysMs[(failures - 1).coerceAtMost(delaysMs.lastIndex)]
    }

    fun reset() {
        failures = 0
    }
}

/**
 * When no scan can run (permission or location off on older Android), a direct attempt every so
 * often backs up Android's background connection. Grows to [maxMs].
 */
internal class EyevueProbeSchedule(
    private val firstMs: Long = 60_000L,
    private val maxMs: Long = 300_000L,
) {
    private var next = firstMs

    fun nextDelayMs(): Long = next.also { next = (next * 2).coerceAtMost(maxMs) }

    fun reset() {
        next = firstMs
    }
}
