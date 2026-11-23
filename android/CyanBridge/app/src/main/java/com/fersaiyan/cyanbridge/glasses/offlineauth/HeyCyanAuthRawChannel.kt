package com.fersaiyan.cyanbridge.glasses.offlineauth

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.oudmon.ble.base.bluetooth.LargeDataParser
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.bluetooth.queue.BleDataBean
import com.oudmon.ble.base.bluetooth.queue.BleThreadManager
import com.oudmon.ble.base.communication.LargeDataHandler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

 

















object HeyCyanAuthRawChannel {

    private const val TAG = "HeyCyanAuthRaw"

     
    private const val PACKAGE_LENGTH = 244

    private val BC_HEADER = HeyCyanAuthProtocol.BC_HEADER
    private val RCSP_B0 = 0xFE
    private val RCSP_B1 = 0xDC
    private val RCSP_B2 = 0xBA

     
    private val GATED_NAK_CMDS = intArrayOf(0x41, 0x45)
    private const val NAK_BYTE = 0x03

    private val lock = Any()
    private var waiter: CompletableDeferred<ByteArray>? = null
    private var expect: ((ByteArray) -> Boolean)? = null

     
    @Volatile
    private var nakListener: ((Int) -> Unit)? = null

    fun setNakListener(listener: ((Int) -> Unit)?) {
        nakListener = listener
    }

     
    fun isConnected(): Boolean = runCatching { BleOperateManager.getInstance().isConnected }.getOrDefault(false)

     



    suspend fun exchange(frame: ByteArray, timeoutMs: Long, matches: (ByteArray) -> Boolean): ByteArray {
        val deferred = CompletableDeferred<ByteArray>()
        synchronized(lock) {
            waiter = deferred
            expect = matches
        }
        writeRaw(frame)
        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } catch (t: TimeoutCancellationException) {
            synchronized(lock) {
                if (waiter === deferred) {
                    waiter = null
                    expect = null
                }
            }
            throw t
        }
    }

    private fun writeRaw(frame: ByteArray) {
         
        resetVendorParser()
        runCatching { LargeDataHandler.getInstance().packageLength() }  
        BleThreadManager.getInstance().addData(BleDataBean(frame, PACKAGE_LENGTH))
        Log.d(TAG, "wrote raw frame len=${frame.size} head=0x%02X".format(frame.firstOrNull()?.toInt()?.and(0xFF) ?: 0))
    }

     
    private var partial: ByteArray? = null
    private const val BC_HEADER_LENGTH = 6

     





     
    @Volatile
    var lastNotifyUptimeMs: Long = 0L
        private set

    fun onNotify(data: ByteArray?) {
        if (data == null || data.isEmpty()) return
        lastNotifyUptimeMs = android.os.SystemClock.uptimeMillis()
        if (isRcspReply(data)) resetVendorParser()
        val frame = reassemble(data) ?: return
        handleFrame(frame)
    }

     
    internal fun reassemble(data: ByteArray): ByteArray? = synchronized(lock) {
        val startsBc = (data[0].toInt() and 0xFF) == BC_HEADER
        val buffered = partial
        val candidate = when {
            buffered != null && !startsBc && !isRcspReply(data) -> buffered + data
            else -> data.also { partial = null }
        }
        if ((candidate[0].toInt() and 0xFF) != BC_HEADER || candidate.size < BC_HEADER_LENGTH) {
            partial = null
            return@synchronized candidate
        }
        val declared = (candidate[2].toInt() and 0xFF) or ((candidate[3].toInt() and 0xFF) shl 8)
        if (candidate.size < BC_HEADER_LENGTH + declared) {
            partial = candidate
            null
        } else {
            partial = null
            candidate
        }
    }

    private fun handleFrame(data: ByteArray) {
         
        detectNak(data)?.let { cmd -> runCatching { nakListener?.invoke(cmd) } }

        val pending: CompletableDeferred<ByteArray>?
        val predicate: ((ByteArray) -> Boolean)?
        synchronized(lock) {
            pending = waiter
            predicate = expect
        }
        if (pending == null || predicate == null) return
        if (!predicate(data)) return
        synchronized(lock) {
            if (waiter === pending) {
                waiter = null
                expect = null
            }
        }
        pending.complete(data.copyOf())
    }

     
    private fun detectNak(data: ByteArray): Int? {
        val parsed = HeyCyanAuthProtocol.parseBcFrame(data) ?: return null
        if (parsed.payload.size == 1 && (parsed.payload[0].toInt() and 0xFF) == NAK_BYTE &&
            parsed.opcode in GATED_NAK_CMDS.toList()
        ) {
            return parsed.opcode
        }
        return null
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

     







    internal fun resetVendorParser() {
        mainHandler.post {
            runCatching {
                val parser = LargeDataParser.getInstance()
                parser.tempData = ByteArray(0)
                parser.dataLength = 0
                LargeDataParser::class.java.getDeclaredField("end").apply { isAccessible = true }.setBoolean(parser, true)
            }.onFailure { Log.w(TAG, "Vendor BigData parser reset failed", it) }
        }
    }

     

    fun isRcspReply(data: ByteArray): Boolean =
        data.size >= 4 &&
            (data[0].toInt() and 0xFF) == RCSP_B0 &&
            (data[1].toInt() and 0xFF) == RCSP_B1 &&
            (data[2].toInt() and 0xFF) == RCSP_B2

    fun isBcReply(data: ByteArray, opcode: Int): Boolean {
        if (data.isEmpty() || (data[0].toInt() and 0xFF) != BC_HEADER) return false
        val parsed = HeyCyanAuthProtocol.parseBcFrame(data) ?: return false
        return parsed.opcode == opcode
    }
}
