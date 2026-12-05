package com.fersaiyan.cyanbridge.devices.tunebuds

import com.fersaiyan.cyanbridge.BuildConfig

/**
 * TuneBuds AI-photo A/B switches, debug builds only (release builds always use the defaults). Read
 * on every photo, so they switch live:
 * - `debug.cyanbridge.tunebuds_order` = `parallel` opens the question microphone (SCO) while the
 *   photo transfers (the old order); default photo first.
 * - `debug.cyanbridge.tunebuds_chunks` = `1` logs one line per photo chunk; default summary only.
 * - `debug.cyanbridge.tunebuds_tail` = `strict` accepts a photo only when its final chunk ends the
 *   JPEG (the old behaviour); default also accepts a final chunk that carries the total length.
 * - `debug.cyanbridge.tunebuds_retry` = `0` turns off the single retry after a failed transfer;
 *   default retry once.
 */
object TuneBudsLinkTuning {
    fun photoFirst(): Boolean = debugProp("tunebuds_order") != "parallel"
    fun chunkLog(): Boolean = debugProp("tunebuds_chunks") == "1"
    fun strictTail(): Boolean = debugProp("tunebuds_tail") == "strict"
    fun retryOnFail(): Boolean = debugProp("tunebuds_retry") != "0"

    private fun debugProp(name: String): String {
        if (!BuildConfig.DEBUG) return ""
        return runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.$name"))
                .inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("")
    }

    /**
     * Off by default: opening the question window (and so the headset route) at the first photo
     * packet stalled the photo transfer for seconds in field tests, so the window opens when the
     * photo is complete. `debug.cyanbridge.tunebuds_early_sco` = 1 opens it at the first packet.
     */
    fun earlySco(): Boolean = debugProp("tunebuds_early_sco") == "1"

    /** Debug trial: `debug.cyanbridge.tunebuds_mic` = `glasses` records questions over 0xB0 [02] / 0xB2 instead of SCO. */
    fun glassesMicrophone(): Boolean = debugProp("tunebuds_mic") == "glasses"
}
