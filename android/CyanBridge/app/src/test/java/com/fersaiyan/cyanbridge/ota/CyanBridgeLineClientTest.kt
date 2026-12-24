package com.fersaiyan.cyanbridge.ota

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.set
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The offer requests and the download against a real HTTP server; every call blocks until it is answered. */
@RunWith(RobolectricTestRunner::class)
class CyanBridgeLineClientTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val installed = FirmwareIdentity("WIFIAM01G1_V9.2", "WIFIAM01G1_1.00.28_2603031800")
    private val image = "camera image".toByteArray()
    private val dir = File(context.filesDir, "test")

    private val requests = CopyOnWriteArrayList<String>()
    @Volatile private var servedSha = sha(image)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val base = "http://127.0.0.1:${server.localPort}"

    @Before
    fun serve() {
        AppPrefs.RelayServer.baseUrl[context] = base
        thread(isDaemon = true) {
            while (!server.isClosed) runCatching {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    val target = reader.readLine().split(' ')[1]
                    while (reader.readLine().isNotEmpty()) Unit
                    requests += target
                    val body = if (target == "/image") image else """{"available":true,"wifi_hardware_version":"${installed.hardwareVersion}",
                        "base_wifi_firmware_version":"${installed.firmwareVersion}","target_wifi_firmware_version":"WIFIAM01G1_1.00.91_2603031800",
                        "filename":"a.swu","sha256":"$servedSha","size_bytes":${image.size},"download_url":"$base/image"}""".toByteArray()
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray() + body)
                        flush()
                    }
                }
            }
        }
    }

    @After
    fun tearDown() = server.close()

    private var progress: Pair<Long, Long>? = null

    private fun download() =
        CompletableFuture.supplyAsync { CyanBridgeLineClient(context).download(CyanBridgeLineChip.CAMERA, installed, dir) { done, total -> progress = done to total } }.get()

    @Test
    fun `asks for the installed build and stores the verified image`() {
        val file = download()!!
        assertEquals("a.swu", file.name)
        assertTrue(file.readBytes().contentEquals(image))
        assertEquals(image.size.toLong() to image.size.toLong(), progress)
        assertTrue(requests.first(), "wifiFirmwareVersion=${installed.firmwareVersion}" in requests.first() && "download=1" in requests.first())
    }

    @Test
    fun `an image with a wrong hash is thrown away`() {
        servedSha = "0".repeat(64)
        assertNull(download())
        assertTrue(dir.listFiles().orEmpty().none { it.isFile })
    }

    private fun sha(bytes: ByteArray) =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
