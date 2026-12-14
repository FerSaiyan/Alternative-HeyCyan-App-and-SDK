package com.fersaiyan.cyanbridge.glasses

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Whether any glasses are connected, process-wide and for every family. The main screen's status
 * (DeviceConnectionCoordinator) only exists while MainActivity does; this follows each family's own link, which runs
 * in the background too:
 * - HeyCyan SDK families (HeyCyan, AQC Prism Pro and the other HeyCyan-protocol glasses): MyBluetoothReceiver
 * - EyeVue (GATT), TuneBuds (SPP), MemoMind (SPP), MYVU, Mentra Live / display glasses (Mentra SDK: Even G1/G2,
 *   Nimo, ...), Meta DAT, MoYoung, Microwear W AI (NJY): their managers' state flows ([follow])
 *
 * Model residency and the glasses foreground service ([com.fersaiyan.cyanbridge.glasses.GlassesConnectionService])
 * listen to it ([listener]).
 */
object GlassesLinkState {
    private const val TAG = "GlassesLinkState"

    /** Where a link report comes from; [ownsForegroundService]: the family already runs a connection service. */
    enum class Source(val ownsForegroundService: Boolean) {
        HEYCYAN(false), EYEVUE(false), TUNEBUDS(false), MEMOMIND(false), MOYOUNG(false), META(false), NJY(false),
        MYVU(true), MENTRA(true),

        /** Instrumentation (simulated connect on Device Run). */
        TEST(false),
    }

    private val links = GlassesLinks()
    private val _connected = MutableStateFlow(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Any glasses connected. */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    /** Called on every change of [connected] or of the connected sources (any thread). */
    @Volatile var listener: ((GlassesLinks.Snapshot) -> Unit)? = null

    fun snapshot(): GlassesLinks.Snapshot = links.snapshot()

    /** One family's link came up or went down. */
    fun report(source: Source, connected: Boolean) {
        val change = links.report(source, connected) ?: return
        _connected.value = change.anyConnected
        Log.i(TAG, "${source.name} ${if (connected) "connected" else "disconnected"} -> $change")
        runCatching { listener?.invoke(change) }.onFailure { Log.w(TAG, "Link listener failed", it) }
    }

    /** Reports [source] from a family manager's state (collected for the process lifetime). */
    fun follow(source: Source, connected: Flow<Boolean>) {
        scope.launch { connected.distinctUntilChanged().collect { report(source, it) } }
    }
}

/** The pure part of [GlassesLinkState] (unit-tested). */
class GlassesLinks {
    data class Snapshot(val connectedSources: Set<GlassesLinkState.Source>) {
        val anyConnected: Boolean get() = connectedSources.isNotEmpty()

        /** Glasses are connected through a family that does not run its own connection service. */
        val needsConnectionService: Boolean get() = connectedSources.any { !it.ownsForegroundService }
    }

    private val connected = mutableSetOf<GlassesLinkState.Source>()

    @Synchronized fun snapshot() = Snapshot(connected.toSet())

    /** The new snapshot, or null when nothing changed. */
    @Synchronized fun report(source: GlassesLinkState.Source, up: Boolean): Snapshot? {
        val changed = if (up) connected.add(source) else connected.remove(source)
        return if (changed) Snapshot(connected.toSet()) else null
    }
}
