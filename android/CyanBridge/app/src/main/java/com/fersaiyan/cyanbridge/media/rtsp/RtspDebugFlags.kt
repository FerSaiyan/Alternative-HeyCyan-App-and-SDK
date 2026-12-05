package com.fersaiyan.cyanbridge.media.rtsp

import android.util.Log

/**
 * Developer switches for glasses live streams, read from Android system properties so they can be
 * flipped over adb between runs without a new build:
 *
 *     adb shell setprop debug.cyanbridge.rtsp_udp 1   # RTP over UDP from the glasses
 *     adb shell setprop debug.cyanbridge.rtsp_udp 0   # back to TCP (the default)
 */
internal object RtspDebugFlags {
    private const val UDP_PROPERTY = "debug.cyanbridge.rtsp_udp"

    /** Receive the glasses' RTP over UDP instead of interleaved on the RTSP TCP connection. */
    fun preferUdp(): Boolean = systemProperty(UDP_PROPERTY) == "1"

    /** `debug.cyanbridge.rtsp_tracks` = `all`: set up every glasses track, also where only video is the default. */
    fun allTracks(): Boolean = systemProperty("debug.cyanbridge.rtsp_tracks") == "all"

    /** `debug.cyanbridge.rtsp_direct` = 1: the player opens the glasses' URL itself, without the relay. */
    fun direct(): Boolean = systemProperty("debug.cyanbridge.rtsp_direct") == "1"

    /** `debug.cyanbridge.tunebuds_quality` = 0..100: TuneBuds livestream quality preset; unset = the default. */
    fun tuneBudsQuality(): Int? = systemProperty("debug.cyanbridge.tunebuds_quality").toIntOrNull()?.coerceIn(0, 100)

    private fun systemProperty(name: String): String = runCatching {
        val process = ProcessBuilder("getprop", name).redirectErrorStream(true).start()
        process.inputStream.bufferedReader().use { it.readText().trim() }.also { process.waitFor() }
    }.onFailure { Log.w("RtspDebugFlags", "Could not read $name: ${it.message}") }.getOrDefault("")
}
