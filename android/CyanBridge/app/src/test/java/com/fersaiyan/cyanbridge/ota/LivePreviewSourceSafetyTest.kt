package com.fersaiyan.cyanbridge.ota

import java.io.File
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanCommands
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePreviewSourceSafetyTest {
    @Test
    fun `live preview uses only the validated realtime control path`() {
        val source = File(
            "src/main/java/com/fersaiyan/cyanbridge/ota/LivePreviewManager.kt",
        ).readText()

        // Start and stop only go through HeyCyanLive, which keeps their order (HeyCyanLiveMode).
        assertArrayEquals(byteArrayOf(0x02, 0x01, 0x14, 0x01), HeyCyanCommands.LIVE_START_WIFI_DIRECT)
        assertArrayEquals(byteArrayOf(0x02, 0x01, 0x15, 0x01), HeyCyanCommands.LIVE_STOP)
        val senders = File("src/main/java").walkTopDown().filter { it.extension == "kt" }.filter { file ->
            file.readText().let { "LIVE_START_WIFI_DIRECT" in it || "HeyCyanCommands.LIVE_STOP" in it || "0x02, 0x01, 0x14" in it || "0x02, 0x01, 0x15" in it }
        }.map { it.name }.toList()
        assertEquals(listOf("HeyCyanLive.kt"), senders)
        assertTrue(source.contains("RTSP_PORTS = intArrayOf(8554, 554)"))
        assertTrue(source.contains("\"ch0\","))
        assertTrue(source.contains("\"testH264VideoStreamer\","))
        assertTrue(source.contains("manager.startPeerDiscovery(allowDeviceResetOnTimeout = false)"))
        assertFalse(source.contains("byteArrayOf(0x02, 0x01, 0x0A)"))
        assertFalse(source.contains("byteArrayOf(0x02, 0x01, 0x0F)"))
        assertFalse(source.contains("PASSIVE MODE"))
        // Acquisition and teardown moved to the shared session; it must not reset the V821 either.
        assertTrue(source.contains("GlassesLinkClient.HEYCYAN_LIVE_PREVIEW"))
        val sessionSource = File(
            "src/main/java/com/fersaiyan/cyanbridge/network/GlassesNetworkSessionCoordinator.kt",
        ).readText()
        assertFalse(sessionSource.contains("byteArrayOf(0x02, 0x01, 0x0F)"))
        assertFalse(sessionSource.contains("resetDeviceP2p"))
        assertFalse(sessionSource.contains("startPeerDiscovery"))
    }
}
