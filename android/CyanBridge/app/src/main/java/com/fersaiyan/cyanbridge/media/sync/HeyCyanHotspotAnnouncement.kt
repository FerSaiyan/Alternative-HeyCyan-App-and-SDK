package com.fersaiyan.cyanbridge.media.sync

import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol

/**
 * The last hotspot name and password the glasses announced in their transfer reply. The vendor SDK's
 * reply object drops these bytes, so the raw reply channel hands every complete 0x41 frame here.
 */
internal object HeyCyanHotspotAnnouncement {
    private const val TAG = "HotspotSync"
    private const val TRANSFER_CONTROL_OPCODE = 0x41

    private data class Entry(val credentials: AqcHotspotProtocol.HotspotCredentials, val atUptimeMs: Long)

    @Volatile private var last: Entry? = null

    fun onFrame(opcode: Int, payload: ByteArray) {
        if (opcode != TRANSFER_CONTROL_OPCODE) return
        val credentials = AqcHotspotProtocol.parseHotspotAnnouncement(payload) ?: return
        Log.i(TAG, "Glasses announced hotspot ${credentials.ssid}")
        last = Entry(credentials, SystemClock.uptimeMillis())
    }

    /** The announcement received after [sinceUptimeMs], if any. */
    fun since(sinceUptimeMs: Long): AqcHotspotProtocol.HotspotCredentials? =
        last?.takeIf { it.atUptimeMs >= sinceUptimeMs }?.credentials
}
