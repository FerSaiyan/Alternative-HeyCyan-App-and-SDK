package com.fersaiyan.cyanbridge.media.sync

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The hotspot download queue against a small server that fails the way the glasses' server does: a broken file is answered 200 with a body shorter than its Content-Length, a missing one 404.
 */
class HotspotFileQueueTest {
    @get:Rule val folder = TemporaryFolder()

    private lateinit var server: ServerSocket
    private val requests = CopyOnWriteArrayList<String>()
    private val stored = linkedMapOf<String, ByteArray>()

    @Before
    fun startServer() {
        server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    socket.use {
                        val reader = it.getInputStream().bufferedReader()
                        val name = reader.readLine().split(' ')[1].substringAfterLast('/')
                        while (reader.readLine().isNotEmpty()) Unit
                        requests += name
                        val body = name.toByteArray()
                        val out = it.getOutputStream()
                        when {
                            name.startsWith("missing") ->
                                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            name.startsWith("broken") -> {
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: 5000\r\nConnection: close\r\n\r\n".toByteArray())
                                out.write(body)
                            }
                            else -> {
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                out.write(body)
                            }
                        }
                        out.flush()
                    }
                }
            }
        }
    }

    @After
    fun stopServer() = server.close()

    private fun files(vararg names: String) = names.map {
        HotspotMediaFile("http://127.0.0.1:${server.localPort}/files/$it", it, VendorMediaType.VIDEO)
    }

    private fun queue(
        linkLost: () -> Boolean = { false },
        hasRoom: (HotspotMediaFile) -> Boolean = { true },
        store: (String) -> Boolean = { true },
    ) = HotspotFileQueue(
        client = OkHttpClient(),
        directory = folder.root,
        linkLost = linkLost,
        hasRoom = hasRoom,
        onBytes = { _, _, _ -> },
        onFile = { file, local -> store(file.fileName).also { if (it) stored[file.fileName] = local.readBytes() } },
        settleAfterFailureMs = 0L,
        warn = { _, _ -> },
    )

    private fun failureOf(block: suspend () -> Unit): HotspotSyncException {
        try {
            runBlocking { block() }
        } catch (error: HotspotSyncException) {
            return error
        }
        fail("the queue should have stopped")
        throw IllegalStateException()
    }

    @Test
    fun `a broken and a missing file are left out and the rest is stored`() {
        val tally = runBlocking { queue().run(files("1.mp4", "broken.mp4", "2.mp4", "missing.mp4", "3.mp4")) }

        assertEquals(3, tally.imported)
        assertEquals(listOf("broken.mp4", "missing.mp4"), tally.skipped)
        assertEquals(listOf("1.mp4", "2.mp4", "3.mp4"), stored.keys.toList())
        assertArrayEquals("2.mp4".toByteArray(), stored["2.mp4"])
        // Each bad file is asked for twice, and no partial copy is left on the phone.
        assertEquals(2, requests.count { it == "missing.mp4" })
        assertEquals(emptyList<File>(), folder.root.listFiles().orEmpty().toList())
    }

    @Test
    fun `three failures in a row stop the sync`() {
        val error = failureOf { queue().run(files("1.mp4", "missing1.mp4", "missing2.mp4", "missing3.mp4", "2.mp4")) }

        assertEquals("download_failed", error.stage)
        assertEquals(listOf("1.mp4"), stored.keys.toList())
        assertTrue("2.mp4" !in requests)
    }

    @Test
    fun `the only file failing is a failed sync`() {
        val error = failureOf { queue().run(files("broken.mp4")) }

        assertEquals("download_failed", error.stage)
        assertTrue(error.message.orEmpty().startsWith("Could not download broken.mp4"))
    }

    @Test
    fun `a lost hotspot stops at once and is not taken for a bad file`() {
        val error = failureOf { queue(linkLost = { requests.contains("missing.mp4") }).run(files("1.mp4", "missing.mp4", "2.mp4")) }

        assertEquals("connection_lost", error.stage)
        assertTrue("2.mp4" !in requests)
    }

    @Test
    fun `a full phone stops the sync before the next file is asked for`() {
        val error = failureOf { queue(hasRoom = { stored.size < 1 }).run(files("1.mp4", "2.mp4", "3.mp4")) }

        assertEquals(HotspotFileQueue.STAGE_PHONE_FULL, error.stage)
        assertEquals(listOf("1.mp4"), stored.keys.toList())
        // Not asked for: the glasses drop a file from their list once they sent it.
        assertEquals(listOf("1.mp4"), requests.toList())
    }

    @Test
    fun `files the phone cannot store are named too`() {
        val tally = runBlocking { queue(store = { it != "2.mp4" }).run(files("1.mp4", "2.mp4", "3.mp4")) }

        assertEquals(2, tally.imported)
        assertEquals(listOf("2.mp4"), tally.skipped)
    }
}
