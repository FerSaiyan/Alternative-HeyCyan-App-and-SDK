package com.fersaiyan.cyanbridge.shared.media.rtmp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** A listening TCP port on one of the phone's own addresses, for glasses that connect to the phone (iOS: IosIncomingServer). */
class AndroidIncomingServer(address: String, preferredPort: Int) : IncomingServer {
    private val server = listen(InetAddress.getByName(address), preferredPort)
    val port: Int get() = server.localPort

    override suspend fun accept(): IncomingConnection = withContext(Dispatchers.IO) {
        Connection(server.accept().apply { soTimeout = READ_TIMEOUT_MS })
    }

    override fun close() {
        runCatching { server.close() }
    }

    private class Connection(private val socket: Socket) : IncomingConnection {
        private val buffer = ByteArray(16 * 1024)

        override suspend fun read(): ByteArray? = withContext(Dispatchers.IO) {
            val count = socket.getInputStream().read(buffer)
            if (count < 0) null else buffer.copyOf(count)
        }

        override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) { socket.getOutputStream().write(bytes) }

        override fun close() {
            runCatching { socket.close() }
        }
    }

    private companion object {
        const val READ_TIMEOUT_MS = 30_000

        fun listen(address: InetAddress, preferredPort: Int): ServerSocket {
            for (port in listOf(preferredPort, 0)) {
                val socket = ServerSocket()
                try {
                    socket.reuseAddress = true
                    socket.bind(InetSocketAddress(address, port))
                    return socket
                } catch (error: IOException) {
                    socket.close()
                    if (port == 0) throw error
                }
            }
            error("unreachable")
        }
    }
}
