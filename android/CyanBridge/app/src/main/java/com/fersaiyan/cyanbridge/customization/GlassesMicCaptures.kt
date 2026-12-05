package com.fersaiyan.cyanbridge.customization

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.audio.AudioSessionCoordinator
import com.fersaiyan.cyanbridge.audio.AudioSessionGrant
import com.fersaiyan.cyanbridge.audio.PcmRecorder
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager
import com.fersaiyan.cyanbridge.devices.memomind.MemoMindOpusDecoder
import com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsManager
import com.fersaiyan.cyanbridge.shared.customization.GlassesMicCapture
import com.fersaiyan.cyanbridge.shared.customization.GlassesMicFraming
import com.fersaiyan.cyanbridge.shared.audio.AudioRoutePreference
import com.fersaiyan.cyanbridge.shared.audio.AudioRouteWait
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionRequest
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.communication.ILargeDataResponse
import com.oudmon.ble.base.communication.LargeDataHandler
import com.oudmon.ble.base.communication.bigData.resp.AiChatResponse
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.TimeSource

/**
 * A glasses-mic take: the family opens its Opus stream, packets are decoded in one coroutine
 * (MediaCodec is not thread-safe) to 16 kHz mono PCM16. A take ends at its length (counted in
 * 20 ms packets), on [GlassesMicCapture.record]'s stop signal, or when the glasses stop streaming.
 */
internal abstract class OpusMicCapture : GlassesMicCapture {
    /** Opens the stream; [onPackets] receives raw 20 ms Opus packets on any thread. */
    protected abstract suspend fun open(onPackets: (List<ByteArray>) -> Unit): Boolean

    protected abstract suspend fun close()

    /** Runs while the stream is open (HeyCyan heartbeat). */
    protected open suspend fun keepAlive() = Unit

    override suspend fun record(maxMs: Long, stop: Deferred<Unit>, onPcm: (ByteArray) -> Unit): ByteArray = coroutineScope {
        val packets = Channel<ByteArray>(Channel.UNLIMITED)
        val decoder = MemoMindOpusDecoder().also { it.start() }
        val pcm = ByteArrayOutputStream()
        var count = 0
        try {
            if (!open { list -> list.forEach { packets.trySend(it) } }) throw IOException("Could not open the glasses microphone")
            val keeper = launch { keepAlive() }
            val opened = TimeSource.Monotonic.markNow()
            var last = opened
            while (!stop.isCompleted && count * PACKET_MS < maxMs) {
                val packet = withTimeoutOrNull(POLL_MS) { packets.receive() }
                if (packet == null) {
                    if (count == 0 && opened.elapsedNow().inWholeMilliseconds > FIRST_AUDIO_TIMEOUT_MS) {
                        throw IOException("The glasses sent no audio")
                    }
                    if (count > 0 && last.elapsedNow().inWholeMilliseconds > STREAM_GAP_END_MS) break
                    continue
                }
                count++
                last = TimeSource.Monotonic.markNow()
                val out = decoder.decode(packet)
                if (out.isNotEmpty()) {
                    pcm.write(out)
                    onPcm(out)
                }
            }
            keeper.cancel()
        } finally {
            withContext(NonCancellable) { runCatching { close() } }
            decoder.release()
            Log.i(TAG, "${javaClass.simpleName}: $count packets, ${pcm.size()} PCM bytes")
        }
        pcm.toByteArray()
    }

    private companion object {
        const val TAG = "GlassesMicCapture"
        const val PACKET_MS = 20L
        const val POLL_MS = 100L
        const val FIRST_AUDIO_TIMEOUT_MS = 5_000L
        const val STREAM_GAP_END_MS = 800L
    }
}

/**
 * HeyCyan: QC work mode 7 (`BC 41 03 00 90 52 02 01 07`) opens the AI audio stream, mode 0x0B
 * (`…57 02 01 0B`) closes it, heartbeat `BC 45 02 00 C2 40 07 01` every 3 s; Opus arrives on
 * BigData 0x59 with a 6-byte header. The glasses also send 0x73 `03 01` ("AI mic opened") for our
 * own start, so MainActivity's wake handler skips 0x03 while [isCapturing].
 */
internal object HeyCyanMicCapture : OpusMicCapture() {
    private const val CMD_AI_AUDIO = 0x59
    private const val HEARTBEAT_MS = 3_000L
    private const val LATE_EVENT_GUARD_MS = 600L
    private val START = byteArrayOf(0x02, 0x01, 0x07)
    private val STOP = byteArrayOf(0x02, 0x01, 0x0B)

    /** True from the start command until shortly after the stop command. */
    val isCapturing = AtomicBoolean(false)

    override suspend fun open(onPackets: (List<ByteArray>) -> Unit): Boolean {
        if (!BleOperateManager.getInstance().isConnected) return false
        if (!isCapturing.compareAndSet(false, true)) return false
        val sdk = LargeDataHandler.getInstance()
        sdk.initPackageNotify(
            ILargeDataResponse<AiChatResponse> { cmdType, response ->
                if (cmdType != CMD_AI_AUDIO) return@ILargeDataResponse
                response?.subData?.let { onPackets(GlassesMicFraming.heyCyanPackets(it)) }
            },
        )
        sdk.glassesControl(START) { _, _ -> }
        return true
    }

    override suspend fun keepAlive() {
        while (true) {
            delay(HEARTBEAT_MS)
            runCatching { LargeDataHandler.getInstance().syncHeartBeat(7) }
        }
    }

    override suspend fun close() {
        try {
            val sdk = LargeDataHandler.getInstance()
            runCatching { sdk.glassesControl(STOP) { _, _ -> } }
            runCatching { sdk.removeGptNotify() }
            delay(LATE_EVENT_GUARD_MS)
        } finally {
            isCapturing.set(false)
        }
    }
}

/** EyeVue: cmd 0x57 opens the stream (0x46 notifies of N x 40-byte packets), 0x56 closes it. */
internal class EyevueMicCapture(context: Context) : OpusMicCapture() {
    private val manager = EyevueManager.getInstance(context)

    override suspend fun open(onPackets: (List<ByteArray>) -> Unit): Boolean {
        if (!manager.isConnected()) return false
        return manager.startMicStream { payload -> onPackets(GlassesMicFraming.eyevuePackets(payload)) }
    }

    override suspend fun close() = manager.stopMicStream()
}

/**
 * TuneBuds: the glasses' microphone reaches the phone as a Bluetooth headset (SCO), not over the
 * command link, so samples are recorded on the communication route: a VoiceCapture session, the
 * glasses' headset microphone, 16 kHz mono PCM16 in 20 ms blocks.
 */
internal class TuneBudsMicCapture(context: Context) : GlassesMicCapture {
    private val appContext = context.applicationContext
    private val manager = TuneBudsManager.getInstance(appContext)

    override suspend fun record(maxMs: Long, stop: Deferred<Unit>, onPcm: (ByteArray) -> Unit): ByteArray {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw IOException("Allow microphone access for CyanBridge to record from the glasses")
        }
        val request = AudioSessionRequest.VoiceCapture(SESSION_OWNER, route = AudioRoutePreference.COMMUNICATION_BLUETOOTH_PREFERRED)
        val session = when (val grant = AudioSessionCoordinator.open(appContext, request)) {
            is AudioSessionGrant.Granted -> grant.handle
            is AudioSessionGrant.Denied -> throw IOException("The microphone is busy (${grant.reason}); try again")
        }
        val pcm = ByteArrayOutputStream()
        var recorder: PcmRecorder? = null
        try {
            if (!session.isActive) throw IOException("The microphone is busy; try again")
            val glassesName = manager.state.value.deviceName
            val route = session.connectRoute(ROUTE_WAIT, preferredDeviceName = glassesName)
            Log.i(
                TAG,
                "TuneBuds sample route bluetooth=${route.bluetoothActive} candidates=${route.bluetoothCandidatesPresent} " +
                    "input=${route.inputDevice?.productName} preferred=$glassesName",
            )
            if (!route.bluetoothActive) {
                throw IOException("The glasses microphone is not available. Connect the TuneBuds as a Bluetooth headset (calls) and try again.")
            }
            val opened = try {
                session.openRecorder(
                    source = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRateHz = SAMPLE_RATE,
                    bufferBytes = { minBuffer -> maxOf(minBuffer * 2, 2560) },
                    preferredDevice = route.inputDevice,
                    requirePreferredDevice = true,
                )
            } catch (failure: PcmRecorder.OpenException) {
                throw IOException(
                    if (failure.failure == PcmRecorder.Failure.PREFERRED_DEVICE_REJECTED) "Could not select the glasses microphone"
                    else "The microphone could not start",
                    failure,
                )
            }
            recorder = opened
            if (!opened.start()) throw IOException("The microphone could not start")
            withContext(Dispatchers.IO) {
                val block = ShortArray(SAMPLES_PER_BLOCK)
                val started = SystemClock.elapsedRealtime()
                var filled = 0
                while (!stop.isCompleted && SystemClock.elapsedRealtime() - started < maxMs) {
                    ensureActive()
                    // Nonblocking reads keep the stop signal and cancellation responsive.
                    val count = opened.read(block, filled, block.size - filled, blocking = false)
                    if (count < 0) throw IOException("Microphone read failed ($count)")
                    if (count == 0) {
                        delay(POLL_MS)
                        continue
                    }
                    filled += count
                    if (filled < block.size) continue
                    val bytes = ByteBuffer.allocate(filled * 2).order(ByteOrder.LITTLE_ENDIAN)
                    repeat(filled) { bytes.putShort(block[it]) }
                    filled = 0
                    pcm.write(bytes.array())
                    onPcm(bytes.array())
                }
            }
        } finally {
            withContext(NonCancellable) {
                recorder?.let(session::closeRecorder)
                session.close()
            }
            Log.i(TAG, "TuneBudsMicCapture: ${pcm.size()} PCM bytes")
        }
        return pcm.toByteArray()
    }

    private companion object {
        const val TAG = "GlassesMicCapture"
        const val SESSION_OWNER = "TuneBudsMicCapture"
        const val SAMPLE_RATE = 16_000
        const val SAMPLES_PER_BLOCK = SAMPLE_RATE / 50
        const val POLL_MS = 5L

        /** Up to 3 s for the glasses' headset microphone, then 300 ms for the route to settle. */
        val ROUTE_WAIT = AudioRouteWait(communicationDeviceTimeoutMs = 3_000, legacyScoTimeoutMs = 3_000, settleMs = 300)
    }
}
