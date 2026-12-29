package com.fersaiyan.cyanbridge.devices.moyoung

import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungMediaTransfer
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungSyncFolders
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
class MoyoungW620ManagerTest {
    @Test
    fun `core sdk adapter initializes without optional ota components`() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        assertNotNull(MoyoungW620Manager.getInstance(context))
    }

    /**
     * Glasses without a speech licence ask for one after every "set time"; the SDK's licence library is not in the app,
     * which crashed it on the Bluetooth thread.
     */
    @Test
    fun `no frame of the glasses reaches a class the app does not have`() {
        MoyoungW620Manager.getInstance(ApplicationProvider.getApplicationContext())
        // Translated speech (3, 6) needs a decoder the app does not have; the glasses only send it after startTranslation.
        val translatedSpeech = 3 to 6
        val missing = (1..4).flatMap { group -> (0..20).map { group to it } }.filter { it != translatedSpeech }.filter { (group, command) ->
            linkageErrorFor(COMMAND_UUID, byteArrayOf('M'.code.toByte(), 'Y'.code.toByte(), 0, 0, group.toByte(), command.toByte()))
        }
        assertEquals(emptyList<Pair<Int, Int>>(), missing)
        assertFalse(linkageErrorFor(LICENCE_UUID, byteArrayOf(1, 2, 3)))
    }

    /** A meeting reopens its stream after silence: that must fail, so that it moves to the phone's microphone. */
    @Test
    fun `the glasses microphone opens only while they send it`() {
        val manager = MoyoungW620Manager.getInstance(ApplicationProvider.getApplicationContext())
        val refused = assertThrows(IOException::class.java) { runBlocking { MoyoungMicrophone(manager).open("test") {} } }
        assertEquals("The glasses are not sending their microphone", refused.message)
    }

    /** The manager's own files and downloads: what glasses A owe must survive a sync of glasses B. */
    @Test
    fun `two pairs of glasses keep separate notes and copies`() = runBlocking {
        val manager = MoyoungW620Manager.getInstance(ApplicationProvider.getApplicationContext())
        val stored = mutableListOf<String>()
        var storing = false
        val folders = manager.syncFolders(store = { file -> storing.also { if (it) stored += file.readText() } })
        fun transfer(address: String) =
            MoyoungMediaTransfer(folders.phone(checkNotNull(MoyoungSyncFolders.nameFor(address)))) { it.endsWith(".jpg") }

        // A's recording is downloaded but not stored.
        withFiles("a/1.opus" to "A's recording") { base ->
            transfer("C8:05:04:03:02:01").run("$base/a/", "1.opus\n2.mp4\n3.jpg") { true }
        }
        // As after a video that was sent but never arrived.
        folders.phone(checkNotNull(MoyoungSyncFolders.nameFor("C8:05:04:03:02:01"))).saveNotes("? 1.opus\n? 2.mp4")

        storing = true
        withFiles("b/1.opus" to "B's recording", "b/9.jpg" to "B's photo") { base ->
            assertEquals(2, transfer("C8:05:04:03:02:02").run("$base/b/", "1.opus\n9.jpg") { true }.stored)
        }
        assertEquals(listOf("B's recording", "B's photo"), stored)

        assertEquals(1, manager.storeKeptMedia { file -> stored.add(file.readText()) })
        assertEquals("A's recording", stored.last())
        withFiles("a/2.mp4" to "A's video") { base -> transfer("c8:05:04:03:02:01").run("$base/a/", "") { true } }
        assertEquals("A's video", stored.last())
    }

    /** A file server like the glasses': `folder//name` is the same file, anything else is 404. */
    private suspend fun withFiles(vararg files: Pair<String, String>, block: suspend (String) -> Unit) {
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            while (true) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                client.use {
                    val request = it.getInputStream().bufferedReader()
                    val path = request.readLine().split(' ')[1].trim('/').replace("//", "/")
                    while (request.readLine().isNotEmpty()) Unit
                    val body = files.toMap()[path]
                    val status = if (body == null) "404 Not Found" else "200 OK"
                    it.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: ${body?.length ?: 0}\r\nConnection: close\r\n\r\n${body.orEmpty()}".encodeToByteArray())
                }
            }
        }
        server.use { block("http://127.0.0.1:${it.localPort}") }
    }

    private fun linkageErrorFor(uuid: String, value: ByteArray): Boolean {
        val characteristic = BluetoothGattCharacteristic(UUID.fromString(uuid), 0, 0)
        @Suppress("DEPRECATION")
        characteristic.value = value
        return try {
            com.moyoung.i.a().a(characteristic)
            false
        } catch (error: LinkageError) {
            true
        }
    }

    private companion object {
        const val COMMAND_UUID = "0000fe10-0000-1000-8000-00805f9b34fb"
        const val LICENCE_UUID = "00004a02-0000-1000-8000-00805f9b34fb"
    }
}
