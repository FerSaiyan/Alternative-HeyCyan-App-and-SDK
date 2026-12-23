package com.fersaiyan.cyanbridge.shared.live.video

import com.fersaiyan.cyanbridge.shared.media.rtmp.IncomingConnection
import com.fersaiyan.cyanbridge.shared.media.rtmp.IncomingServer
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import platform.posix.AF_INET
import platform.posix.EINTR
import platform.posix.POLLIN
import platform.posix.POLLOUT
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_REUSEADDR
import platform.posix.accept
import platform.posix.bind
import platform.posix.errno
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import kotlin.concurrent.Volatile

/**
 * A listening TCP port on one of the phone's own addresses ([address], IPv4), for glasses that connect to the phone. The
 * waits are short polls, so closing or cancelling ends them within [POLL_MS].
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosIncomingServer(address: String, preferredPort: Int) : IncomingServer {
    private val socket: Descriptor
    val port: Int

    init {
        val octets = address.split('.').map { it.toInt() }
        require(octets.size == 4) { "not an IPv4 address" }
        // In memory the first octet comes first.
        val networkOrder = octets.foldIndexed(0u) { index, all, octet -> all or (octet.toUInt() shl (8 * index)) }
        var bound = -1
        for (candidate in listOf(preferredPort, 0)) {
            val attempt = socket(AF_INET, SOCK_STREAM, 0)
            check(attempt >= 0) { "no socket (errno $errno)" }
            val ok = memScoped {
                val on = alloc<IntVar>().apply { value = 1 }
                setsockopt(attempt, SOL_SOCKET, SO_REUSEADDR, on.ptr, sizeOf<IntVar>().convert())
                val local = alloc<sockaddr_in>()
                local.sin_len = sizeOf<sockaddr_in>().convert()
                local.sin_family = AF_INET.convert()
                local.sin_port = (((candidate and 0xFF) shl 8) or (candidate shr 8)).convert()
                local.sin_addr.s_addr = networkOrder
                bind(attempt, local.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0 && listen(attempt, BACKLOG) == 0
            }
            if (ok) {
                bound = attempt
                break
            }
            platform.posix.close(attempt)
        }
        check(bound >= 0) { "cannot listen on $address (errno $errno)" }
        socket = Descriptor(bound)
        port = memScoped {
            val local = alloc<sockaddr_in>()
            val size = alloc<socklen_tVar>().apply { value = sizeOf<sockaddr_in>().convert() }
            getsockname(bound, local.ptr.reinterpret<sockaddr>(), size.ptr)
            val raw = local.sin_port.toInt() and 0xFFFF
            ((raw and 0xFF) shl 8) or (raw shr 8)
        }
    }

    override suspend fun accept(): IncomingConnection = socket.use { descriptor ->
        awaitReady(descriptor, POLLIN) { socket.isOpen }
        val accepted = accept(descriptor, null, null)
        check(accepted >= 0) { "accept failed (errno $errno)" }
        // Writing to a connection the glasses closed must be an error, not a signal that ends the app.
        memScoped {
            val on = alloc<IntVar>().apply { value = 1 }
            setsockopt(accepted, SOL_SOCKET, SO_NOSIGPIPE, on.ptr, sizeOf<IntVar>().convert())
        }
        Connection(Descriptor(accepted))
    }

    override fun close() = socket.close()

    private class Connection(private val socket: Descriptor) : IncomingConnection {
        private val buffer = ByteArray(READ_BYTES)

        override suspend fun read(): ByteArray? = socket.use { descriptor ->
            awaitReady(descriptor, POLLIN) { socket.isOpen }
            val count = buffer.usePinned { recv(descriptor, it.addressOf(0), buffer.size.convert(), 0) }.toInt()
            check(count >= 0) { "read failed (errno $errno)" }
            if (count == 0) null else buffer.copyOf(count)
        }

        override suspend fun write(bytes: ByteArray) = socket.use { descriptor ->
            var sent = 0
            while (sent < bytes.size) {
                awaitReady(descriptor, POLLOUT) { socket.isOpen }
                val count = bytes.usePinned { send(descriptor, it.addressOf(sent), (bytes.size - sent).convert(), 0) }.toInt()
                check(count > 0) { "write failed (errno $errno)" }
                sent += count
            }
        }

        override fun close() = socket.close()
    }

    private companion object {
        const val BACKLOG = 4
        const val READ_BYTES = 64 * 1024
    }
}

private const val POLL_MS = 200

/** Closed only when no thread works with it any more: iOS gives a closed number to the next file or socket at once. */
private class Descriptor(private val number: Int) : SynchronizedObject() {
    private var users = 0

    @Volatile
    var isOpen = true
        private set

    suspend fun <T> use(block: suspend (Int) -> T): T = withContext(Dispatchers.IO) {
        synchronized(this@Descriptor) {
            check(isOpen) { "closed" }
            users++
        }
        try {
            block(number)
        } finally {
            synchronized(this@Descriptor) { if (--users == 0 && !isOpen) platform.posix.close(number) }
        }
    }

    fun close() = synchronized(this) {
        if (!isOpen) return@synchronized
        isOpen = false
        if (users == 0) platform.posix.close(number)
    }
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun awaitReady(descriptor: Int, events: Int, isOpen: () -> Boolean) {
    while (true) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        check(isOpen()) { "closed" }
        val ready = memScoped {
            val watched = alloc<pollfd>()
            watched.fd = descriptor
            watched.events = events.convert()
            poll(watched.ptr, 1u, POLL_MS)
        }
        if (ready > 0) return
        check(ready == 0 || errno == EINTR) { "poll failed (errno $errno)" }
    }
}
