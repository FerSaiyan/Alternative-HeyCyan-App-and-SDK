package com.fersaiyan.cyanbridge.shared.ble

/**
 * Decides when a host must (re)connect the chosen glasses by itself (iOS; Android: AutoPairManager). The host reports
 * what happened and asks [next] afterwards; the policy holds no timers.
 *
 * The wish to be connected starts with [select] (a pairing, Reconnect, the saved glasses at launch) and ends with
 * [stop] (the user's Disconnect) or another [select]. While [isHeld] (a firmware update owns the link) or Bluetooth
 * is off nothing is asked for.
 *
 * With [waitsInSystem] an attempt stays pending until the glasses appear (CoreBluetooth): a drop is answered at once,
 * also in the background. Otherwise (SDKs that scan for a few seconds) attempts are spaced out and end after
 * [MAX_TIMED_ATTEMPTS] until [wake].
 */
class GlassesReconnectPolicy(
    private val waitsInSystem: Boolean = true,
    private val isHeld: () -> Boolean = { false },
    private val nowMs: () -> Long,
) {
    sealed interface Step {
        /** Nothing to do now. */
        data object None : Step

        /** Ask again in [delayMs]: the link is wanted but held (firmware update). */
        data class CheckAgain(val delayMs: Long) : Step

        data class Connect(val identifier: String, val delayMs: Long) : Step
    }

    private enum class Link { DOWN, PENDING, UP }

    /** The glasses that should be connected; kept after [stop] so it can say whose link is allowed. */
    var target: String? = null
        private set

    private var wanted = false
    private var bluetoothOn = false
    private var link = Link.DOWN
    private var upSinceMs = 0L

    /** Attempts that failed, or links that dropped right after connecting, since the last stable link. */
    private var troubles = 0

    val isPending: Boolean get() = link == Link.PENDING

    /** True while the glasses should come back by themselves. */
    val isWaiting: Boolean get() = wanted && link != Link.UP

    /** The user chose [identifier]; it is the only link wanted from now on, and it is made anew. */
    fun select(identifier: String) {
        link = Link.DOWN
        target = identifier
        wanted = true
        troubles = 0
    }

    /** The user disconnected (or chose glasses this host does not connect). */
    fun stop() {
        wanted = false
        link = Link.DOWN
        troubles = 0
    }

    fun onBluetooth(on: Boolean) {
        if (on && !bluetoothOn) troubles = 0
        bluetoothOn = on
        // Bluetooth off ends links and pending attempts alike.
        if (!on) link = Link.DOWN
    }

    /** An attempt to [target] was handed to the system or the SDK. */
    fun onAttempt() {
        if (link == Link.DOWN) link = Link.PENDING
    }

    fun onConnected() {
        link = Link.UP
        upSinceMs = nowMs()
    }

    /** The attempt failed, or the link ended. */
    fun onLost() {
        troubles = when {
            link == Link.UP && nowMs() - upSinceMs >= STABLE_LINK_MS -> 0
            else -> troubles + 1
        }
        link = Link.DOWN
    }

    /** The app came to the front: no more waiting between attempts. */
    fun wake() {
        troubles = 0
    }

    /** True when a link to [identifier] may stay. */
    fun allows(identifier: String): Boolean = wanted && identifier == target

    fun next(): Step {
        val identifier = target
        if (!wanted || identifier == null || !bluetoothOn || link != Link.DOWN) return Step.None
        if (isHeld()) return Step.CheckAgain(HELD_CHECK_MS)
        if (!waitsInSystem && troubles > MAX_TIMED_ATTEMPTS) return Step.None
        val delays = if (waitsInSystem) PENDING_DELAYS_MS else TIMED_DELAYS_MS
        return Step.Connect(identifier, delays[troubles.coerceAtMost(delays.lastIndex)])
    }

    companion object {
        /** A link this old was a working one: the next drop is answered at once. */
        const val STABLE_LINK_MS = 10_000L
        const val HELD_CHECK_MS = 5_000L
        const val MAX_TIMED_ATTEMPTS = 8

        /** By [troubles]. The first ones fit in the ~10 s iOS gives a woken background app. */
        val PENDING_DELAYS_MS = listOf(0L, 1_000L, 4_000L, 15_000L, 30_000L, 60_000L)
        val TIMED_DELAYS_MS = listOf(2_000L, 5_000L, 10_000L, 20_000L, 40_000L, 60_000L)
    }
}
