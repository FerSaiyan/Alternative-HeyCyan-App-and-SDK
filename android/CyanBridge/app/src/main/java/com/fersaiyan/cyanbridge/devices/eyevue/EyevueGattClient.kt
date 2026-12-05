package com.fersaiyan.cyanbridge.devices.eyevue

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueFrame
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueFrameDecoder
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevuePhotoAssembler
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevuePhotoResult
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueProtocol
import com.fersaiyan.cyanbridge.shared.devices.eyevue.JieliRcsp
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class EyevueGattState {
    DISCONNECTED,

    /** A background connection is pending: Android connects once the glasses advertise. */
    WAITING,

    /** A direct attempt is running, or the link is up and being set up (services, notifications, MTU). */
    CONNECTING,
    CONNECTED,
}

/** Native GATT transport for the Eyevue AA12/AA13/AA14 service. */
class EyevueGattClient(
    private val context: Context,
) {
    /**
     * Livestream: the video arrives over Wi-Fi Direct and the voice over SCO on the same 2.4 GHz
     * radio, and a high-priority BLE link left over from an earlier AI photo crowds both out
     * (garbled speech, missed interruptions in field tests). Back to BALANCED while it streams;
     * the next AI photo asks for HIGH again.
     */
    @SuppressLint("MissingPermission")
    fun relaxPriorityForLivestream() {
        if (stockLink()) return
        val result = runCatching { gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) }
        Log.i(TAG, "Eyevue livestream: connection priority BALANCED requested=${result.getOrNull()}")
    }

    /**
     * Debug builds only, for A/B (`adb shell setprop debug.cyanbridge.eyevue_link <mode>`): `stock`
     * skips priority and 2M PHY; `photo` asks for high priority only while a photo transfers; the
     * default keeps high priority from the first photo on (field A/B 2026-11-30: a close call, the
     * "always" variant felt better in every-speech-turn Live) and relaxes it while a livestream runs.
     */
    private fun linkMode(): String {
        if (!com.fersaiyan.cyanbridge.BuildConfig.DEBUG) return ""
        return runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.eyevue_link"))
                .inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("")
    }

    private fun stockLink(): Boolean = linkMode() == "stock"

    companion object {
        private const val TAG = "EyevueGatt"
        private val SERVICE_UUID: UUID = UUID.fromString(EyevueProtocol.SERVICE_UUID)
        private val COMMAND_WRITE_UUID: UUID = UUID.fromString(EyevueProtocol.COMMAND_WRITE_UUID)
        private val COMMAND_NOTIFY_UUID: UUID = UUID.fromString(EyevueProtocol.COMMAND_NOTIFY_UUID)
        private val PHOTO_NOTIFY_UUID: UUID = UUID.fromString(EyevueProtocol.PHOTO_NOTIFY_UUID)
        private val CCCD_UUID: UUID = UUID.fromString(EyevueProtocol.CCCD_UUID)
        private val RCSP_SERVICE_UUID: UUID = UUID.fromString(JieliRcsp.SERVICE_UUID)
        private val RCSP_WRITE_UUID: UUID = UUID.fromString(JieliRcsp.WRITE_UUID)
        private val RCSP_NOTIFY_UUID: UUID = UUID.fromString(JieliRcsp.NOTIFY_UUID)
        private const val OPERATION_TIMEOUT_MS = 10_000L

        /** Largest ATT MTU Android requests; an AI-photo notify is 508 bytes, so it needs at least 511. */
        private const val REQUESTED_MTU = 517
        const val PHOTO_MIN_MTU = 511
        private const val MTU_TIMEOUT_MS = 3_000L
        private val ENABLE_NOTIFICATION_VALUE = byteArrayOf(0x01, 0x00)
    }

    private val operationMutex = Mutex()
    private val decoder = EyevueFrameDecoder()
    private val photoAssembler = EyevuePhotoAssembler()
    private val photoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Wakes the photo watchdog when a transfer is armed or starts. */
    private val photoKick = Channel<Unit>(Channel.CONFLATED)
    private val _photoTransferActive = MutableStateFlow(false)
    private val _state = MutableStateFlow(EyevueGattState.DISCONNECTED)
    private val _frames = MutableSharedFlow<EyevueFrame>(extraBufferCapacity = 64)
    private val _photos = MutableSharedFlow<ByteArray>(extraBufferCapacity = 1)

    val state: StateFlow<EyevueGattState> = _state.asStateFlow()
    val frames: SharedFlow<EyevueFrame> = _frames.asSharedFlow()
    val photos: SharedFlow<ByteArray> = _photos.asSharedFlow()

    @Volatile internal var photoListener: ((ByteArray) -> Unit)? = null

    /**
     * Receives every glasses-mic 0x46 payload on the GATT thread while set. Voice frames then
     * bypass [frames]: at 50 notifies per second its 64-slot buffer dropped audio.
     */
    @Volatile internal var voiceListener: ((ByteArray) -> Unit)? = null

    /** Receives every JieLi RCSP (AE02) notification while set. */
    @Volatile internal var rcspListener: ((ByteArray) -> Unit)? = null

    /** The negotiated ATT MTU (23 until the glasses accept a larger one). */
    @Volatile var mtu: Int = 23
        private set
    @Volatile internal var photoPacketListener: ((ByteArray) -> Unit)? = null

    /** A transfer ended without any image data (no start before the deadline, or nothing arrived). */
    @Volatile internal var photoFailureListener: ((String) -> Unit)? = null

    /** Image frames started arriving (a 0x97, or the first 0x98 when the start frame was lost). */
    @Volatile internal var photoStartListener: (() -> Unit)? = null

    /** An AI photo was requested or is arriving; false once it completed, failed or timed out. */
    val photoTransferActive: StateFlow<Boolean> = _photoTransferActive.asStateFlow()

    /**
     * The last finished AI-photo transfer. [EyevuePhotoResult.hasGap] marks an image with missing
     * chunks, which is still handed on as before (logged as `photo gap`).
     */
    @Volatile var lastPhotoResult: EyevuePhotoResult? = null
        private set

    internal fun resetPhotoStream() {
        photoAssembler.reset()
        _photoTransferActive.value = false
    }

    /**
     * Before the AI-photo command: the MTU must fit a 508-byte photo notify, the link should run at
     * the shortest connection interval while chunks stream, and the transfer deadlines start.
     */
    @SuppressLint("MissingPermission")
    internal suspend fun preparePhotoTransfer() {
        if (!isConnected()) throw IOException("Eyevue GATT is not connected")
        if (mtu < PHOTO_MIN_MTU) {
            Log.w(TAG, "Eyevue MTU $mtu is below $PHOTO_MIN_MTU before the photo; requesting $REQUESTED_MTU again")
            operationMutex.withLock { gatt?.let { exchangeMtu(it) } }
            if (mtu < PHOTO_MIN_MTU) Log.w(TAG, "Eyevue MTU still $mtu: photo frames will not fit")
        }
        if (stockLink()) {
            Log.i(TAG, "Debug override: stock link, no connection-priority request")
        } else {
            val priority = runCatching { gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
            // Not restored to BALANCED afterwards: that asks for 30-50 ms, slower than the glasses' own
            // connect-time request, whereas HIGH is close to it.
            Log.i(TAG, "Eyevue photo: connection priority HIGH requested=${priority.getOrNull()} ${priority.exceptionOrNull()?.message ?: ""}")
        }
        photoAssembler.arm()
        _photoTransferActive.value = true
        photoKick.trySend(Unit)
    }

    private fun onPhotoFinished(result: EyevuePhotoResult) {
        lastPhotoResult = result
        _photoTransferActive.value = false
        if (linkMode() == "photo") {
            // High priority only for the transfer: a 7.5-15 ms interval crowds out SCO and Wi-Fi.
            @SuppressLint("MissingPermission")
            val restored = runCatching { gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) }
            Log.i(TAG, "Eyevue photo done: connection priority BALANCED requested=${restored.getOrNull()}")
        }
        when {
            result.complete -> Log.i(TAG, "Eyevue photo complete: ${result.summary()}")
            result.hasGap -> Log.w(TAG, "Eyevue photo gap: ${result.summary()}")
            else -> Log.w(TAG, "Eyevue photo ended without a complete image: ${result.summary()}")
        }
        val image = result.jpeg
        if (image != null) {
            photoListener?.invoke(image)
            _photos.tryEmit(image)
        } else {
            photoFailureListener?.invoke("Eyevue photo transfer ended (${result.reason}) without image data")
        }
    }

    init {
        // Applies the photo start, inactivity and size-scaled deadlines; idle while no transfer runs.
        photoScope.launch {
            while (true) {
                val deadline = photoAssembler.nextDeadline()
                if (deadline == null) {
                    photoKick.receive()
                    continue
                }
                val wait = deadline - platformElapsedRealtimeMillis()
                if (wait > 0) {
                    withTimeoutOrNull(wait) { photoKick.receive() }
                } else {
                    photoAssembler.expire()?.let(::onPhotoFinished)
                }
            }
        }
    }

    @Volatile
    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null
    private var photoNotifyCharacteristic: BluetoothGattCharacteristic? = null
    private var rcspWriteCharacteristic: BluetoothGattCharacteristic? = null
    private var rcspNotifyCharacteristic: BluetoothGattCharacteristic? = null
    private var rcspNotificationsEnabled = false

    /**
     * True once this GATT link passed JieLi RCSP auth. The vendor SDK authenticates once per link
     * (`isDeviceAuthPass`), so later RCSP sessions on the same link skip auth. Cleared with the link.
     */
    @Volatile var rcspAuthenticated = false
        private set

    fun markRcspAuthenticated() {
        if (gatt != null) rcspAuthenticated = true
    }

    private var connectContinuation: CancellableContinuation<Unit>? = null
    private var serviceContinuation: CancellableContinuation<Unit>? = null
    private var descriptorContinuation: CancellableContinuation<Unit>? = null
    private var pendingWrite: CompletableDeferred<Boolean>? = null
    @Volatile private var pendingMtu: CompletableDeferred<Int>? = null

    @SuppressLint("MissingPermission")
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(
            callbackGatt: BluetoothGatt,
            status: Int,
            newState: Int,
        ) {
            if (callbackGatt !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "GATT connected: ${callbackGatt.device.address} status=$status")
                connectContinuation?.let { continuation ->
                    connectContinuation = null
                    if (continuation.isActive) continuation.resume(Unit)
                }
                return
            }

            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.i(TAG, "GATT disconnected: status=$status")
                failPending("Eyevue GATT disconnected (status=$status)")
                closeGatt()
                _state.value = EyevueGattState.DISCONNECTED
            }
        }

        override fun onServicesDiscovered(callbackGatt: BluetoothGatt, status: Int) {
            if (callbackGatt !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.i(TAG, "Eyevue services discovered: ${callbackGatt.services.size}")
                resolveCharacteristics(callbackGatt)
                serviceContinuation?.let { continuation ->
                    serviceContinuation = null
                    if (continuation.isActive) continuation.resume(Unit)
                }
            } else {
                serviceContinuation?.let { continuation ->
                    serviceContinuation = null
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IOException("Eyevue service discovery failed (status=$status)"),
                        )
                    }
                }
            }
        }

        override fun onDescriptorWrite(
            callbackGatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (callbackGatt !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                descriptorContinuation?.let { continuation ->
                    descriptorContinuation = null
                    if (continuation.isActive) continuation.resume(Unit)
                }
            } else {
                descriptorContinuation?.let { continuation ->
                    descriptorContinuation = null
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IOException("Eyevue notification setup failed (status=$status)"),
                        )
                    }
                }
            }
        }

        override fun onMtuChanged(callbackGatt: BluetoothGatt, newMtu: Int, status: Int) {
            if (callbackGatt !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
            Log.i(TAG, "Eyevue onMtuChanged mtu=$newMtu status=$status")
            pendingMtu?.complete(newMtu)
        }

        override fun onPhyUpdate(callbackGatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (callbackGatt !== gatt) return
            Log.i(TAG, "Eyevue onPhyUpdate tx=${phyName(txPhy)} rx=${phyName(rxPhy)} status=$status")
        }

        override fun onCharacteristicWrite(
            callbackGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (callbackGatt !== gatt) return
            val write = pendingWrite ?: return
            pendingWrite = null
            write.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            callbackGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (callbackGatt !== gatt) return
            handleNotification(characteristic, characteristic.value.copyOf())
        }

        override fun onCharacteristicChanged(
            callbackGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (callbackGatt !== gatt) return
            handleNotification(characteristic, value.copyOf())
        }

        private fun handleNotification(
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            val voice = voiceListener
            if (voice == null && rcspListener == null) {
                val hex = value.joinToString("") { "%02X".format(it) }
                Log.d(TAG, "Eyevue notify uuid=${characteristic.uuid} len=${value.size} hex=$hex")
            }
            when (characteristic.uuid) {
                COMMAND_NOTIFY_UUID -> {
                    decoder.append(value).forEach { frame ->
                        if (voice != null && frame.commandId == EyevueProtocol.CMD_RECEIVE_VOICE_DATA) {
                            voice(frame.payload)
                        } else {
                            _frames.tryEmit(frame)
                        }
                    }
                }
                RCSP_NOTIFY_UUID -> rcspListener?.invoke(value)
                PHOTO_NOTIFY_UUID -> {
                    photoPacketListener?.invoke(value)
                    val starting = !photoAssembler.receiving &&
                        EyevuePhotoAssembler.parseFrame(value)?.commandId.let {
                            it == EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_START || it == EyevueProtocol.CMD_RECEIVE_PHOTO_DATA
                        }
                    // Before the frame is added: a glasses-initiated photo's capture resets the stream as it starts.
                    if (starting) photoStartListener?.invoke()
                    val result = photoAssembler.append(value)
                    if (starting && photoAssembler.receiving) {
                        _photoTransferActive.value = true
                        photoKick.trySend(Unit)
                    }
                    result?.let(::onPhotoFinished)
                }
                else -> Log.w(TAG, "Eyevue notify on unexpected characteristic ${characteristic.uuid}")
            }
        }
    }

    /**
     * Connects to the glasses. With [requireVendorService] false (firmware update) the JieLi AE00
     * service alone is enough: the update loader exposes only that service.
     *
     * With [background] true the link is opened with Android's background connection
     * (`autoConnect`): no timeout, the call suspends in [EyevueGattState.WAITING] until the glasses
     * advertise again or the caller is cancelled. The setup after the link is up (services,
     * notifications, MTU, PHY) is the same for both and keeps its timeouts, so a reconnect gives a
     * fully working session. Cancelling the caller closes the attempt and rethrows.
     */
    @SuppressLint("MissingPermission")
    suspend fun connect(
        address: String,
        requireVendorService: Boolean = true,
        background: Boolean = false,
    ): Result<Unit> {
        if (!hasConnectPermission()) {
            return Result.failure(SecurityException("BLUETOOTH_CONNECT permission is required"))
        }
        val normalizedAddress = address.trim()
        if (normalizedAddress.isBlank()) {
            return Result.failure(IllegalArgumentException("Eyevue Bluetooth address is empty"))
        }

        return operationMutex.withLock {
            if (_state.value == EyevueGattState.CONNECTED) return@withLock Result.success(Unit)
            try {
                disconnect()
                _state.value = if (background) EyevueGattState.WAITING else EyevueGattState.CONNECTING

                val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE)
                    as? android.bluetooth.BluetoothManager
                    ?: throw IOException("BluetoothManager is unavailable")
                val adapter = bluetoothManager.adapter
                    ?: throw IOException("BluetoothAdapter is unavailable")
                val device = adapter.getRemoteDevice(normalizedAddress)

                val openLink: suspend () -> Unit = {
                    suspendCancellableCoroutine<Unit> { continuation ->
                        connectContinuation = continuation
                        continuation.invokeOnCancellation {
                            connectContinuation = null
                            closeGatt()
                        }
                        val opened = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            device.connectGatt(context, background, callback, BluetoothDevice.TRANSPORT_LE)
                        } else {
                            @Suppress("DEPRECATION")
                            device.connectGatt(context, background, callback)
                        }
                        gatt = opened
                        if (opened == null) {
                            connectContinuation = null
                            continuation.resumeWithException(IOException("connectGatt returned null"))
                        }
                    }
                }
                if (background) openLink() else withTimeout(OPERATION_TIMEOUT_MS) { openLink() }
                _state.value = EyevueGattState.CONNECTING

                val connectedGatt = gatt ?: throw IOException("Eyevue GATT object is missing")
                withTimeout(OPERATION_TIMEOUT_MS) {
                    suspendCancellableCoroutine<Unit> { continuation ->
                        serviceContinuation = continuation
                        continuation.invokeOnCancellation {
                            serviceContinuation = null
                            closeGatt()
                        }
                        if (!connectedGatt.discoverServices()) {
                            serviceContinuation = null
                            continuation.resumeWithException(IOException("discoverServices returned false"))
                        }
                    }
                }

                val rcspOnly = !requireVendorService && writeCharacteristic == null && rcspWriteCharacteristic != null
                if (!rcspOnly) {
                    val commandWrite = writeCharacteristic
                        ?: throw IOException("Eyevue AA13 write characteristic was not found")
                    val commandNotify = notifyCharacteristic
                        ?: throw IOException("Eyevue AA14 notify characteristic was not found")
                    val photoNotify = photoNotifyCharacteristic
                        ?: throw IOException("Eyevue AA15 photo characteristic was not found")

                    enableNotifications(connectedGatt, commandNotify, "AA14")
                    enableNotifications(connectedGatt, photoNotify, "AA15")
                    commandWrite.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
                // Finished before CONNECTED, so before any photo command (a photo frame needs MTU >= 511).
                exchangeMtu(connectedGatt)
                if (gatt !== connectedGatt) throw IOException("Eyevue GATT disconnected during setup")
                val phy = if (stockLink()) Result.failure(IllegalStateException("skipped (debug stock link)")) else runCatching {
                    connectedGatt.setPreferredPhy(
                        BluetoothDevice.PHY_LE_2M_MASK,
                        BluetoothDevice.PHY_LE_2M_MASK,
                        BluetoothDevice.PHY_OPTION_NO_PREFERRED,
                    )
                }
                Log.i(TAG, "Eyevue LE 2M PHY requested ${phy.exceptionOrNull()?.message ?: "ok"}")
                _state.value = EyevueGattState.CONNECTED
                Result.success(Unit)
            } catch (timeout: TimeoutCancellationException) {
                closeGatt()
                _state.value = EyevueGattState.DISCONNECTED
                Result.failure(IOException("Eyevue GATT operation timed out", timeout))
            } catch (cancelled: CancellationException) {
                closeGatt()
                _state.value = EyevueGattState.DISCONNECTED
                throw cancelled
            } catch (error: Throwable) {
                closeGatt()
                _state.value = EyevueGattState.DISCONNECTED
                Result.failure(error)
            }
        }
    }

    /** Requests [REQUESTED_MTU] and waits for onMtuChanged; logs and goes on when it does not come. */
    @SuppressLint("MissingPermission")
    private suspend fun exchangeMtu(currentGatt: BluetoothGatt) {
        val answer = CompletableDeferred<Int>()
        pendingMtu = answer
        try {
            if (!currentGatt.requestMtu(REQUESTED_MTU)) {
                Log.w(TAG, "Eyevue requestMtu($REQUESTED_MTU) returned false; MTU stays $mtu")
                return
            }
            val agreed = withTimeoutOrNull(MTU_TIMEOUT_MS) { answer.await() }
            Log.i(TAG, "Eyevue MTU exchange ${if (agreed == null) "timed out" else "done"}: mtu=$mtu")
        } finally {
            pendingMtu = null
        }
    }

    private fun phyName(phy: Int): String = when (phy) {
        BluetoothDevice.PHY_LE_1M -> "1M"
        BluetoothDevice.PHY_LE_2M -> "2M"
        BluetoothDevice.PHY_LE_CODED -> "coded"
        else -> phy.toString()
    }

    @SuppressLint("MissingPermission")
    suspend fun write(packet: ByteArray): Result<Unit> {
        if (!hasConnectPermission()) {
            return Result.failure(SecurityException("BLUETOOTH_CONNECT permission is required"))
        }
        if (_state.value != EyevueGattState.CONNECTED) {
            return Result.failure(IOException("Eyevue GATT is not connected"))
        }
        return operationMutex.withLock {
            val characteristic = writeCharacteristic
                ?: return@withLock Result.failure(IOException("Eyevue AA13 characteristic is unavailable"))
            writeLocked(characteristic, packet, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        }
    }

    /** True when the glasses expose the JieLi RCSP service (AE00). */
    fun hasRcsp(): Boolean = rcspWriteCharacteristic != null && rcspNotifyCharacteristic != null

    /** Turns on AE02 notifications once per connection. */
    @SuppressLint("MissingPermission")
    suspend fun enableRcsp(): Result<Unit> = runCatching {
        // Never queues behind a pending background connection.
        if (!isConnected()) throw IOException("Eyevue GATT is not connected")
        operationMutex.withLock {
            if (rcspNotificationsEnabled) return@withLock
            val currentGatt = gatt ?: throw IOException("Eyevue GATT is closed")
            val notify = rcspNotifyCharacteristic ?: throw IOException("The glasses have no JieLi AE00 service")
            enableNotifications(currentGatt, notify, "AE02")
            rcspNotificationsEnabled = true
        }
    }

    /** Writes [data] to AE01 in ATT-sized pieces (MTU - 3, at most 512 bytes each). */
    @SuppressLint("MissingPermission")
    suspend fun writeRcsp(data: ByteArray): Result<Unit> {
        if (_state.value != EyevueGattState.CONNECTED) return Result.failure(IOException("Eyevue GATT is not connected"))
        val characteristic = rcspWriteCharacteristic ?: return Result.failure(IOException("The glasses have no JieLi AE01 characteristic"))
        val writeType = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        val piece = JieliRcsp.attWriteSize(mtu)
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + piece, data.size)
            val result = operationMutex.withLock { writeLocked(characteristic, data.copyOfRange(offset, end), writeType) }
            if (result.isFailure) return result
            offset = end
        }
        return Result.success(Unit)
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeLocked(
        characteristic: BluetoothGattCharacteristic,
        packet: ByteArray,
        writeType: Int,
    ): Result<Unit> {
        run {
            val currentGatt = gatt ?: return Result.failure(IOException("Eyevue GATT is closed"))
            try {
                characteristic.value = packet
                characteristic.writeType = writeType
                val result = CompletableDeferred<Boolean>()
                pendingWrite = result
                if (!currentGatt.writeCharacteristic(characteristic)) {
                    pendingWrite = null
                    return Result.failure(IOException("Eyevue writeCharacteristic returned false"))
                }
                return if (withTimeout(OPERATION_TIMEOUT_MS) { result.await() }) {
                    Result.success(Unit)
                } else {
                    Result.failure(IOException("Eyevue characteristic write failed"))
                }
            } catch (timeout: TimeoutCancellationException) {
                pendingWrite = null
                return Result.failure(IOException("Eyevue characteristic write timed out", timeout))
            } catch (error: Throwable) {
                pendingWrite = null
                return Result.failure(error)
            }
        }
    }

    /**
     * Closes the link. Operations waiting on it (connect, service discovery, notification setup, a
     * write, the MTU exchange) fail at once instead of waiting out their timeouts.
     */
    @SuppressLint("MissingPermission")
    fun disconnect() {
        failPending("Eyevue GATT closed")
        closeGatt()
        decoder.reset()
        photoAssembler.reset()
        _state.value = EyevueGattState.DISCONNECTED
    }

    fun isConnected(): Boolean = _state.value == EyevueGattState.CONNECTED

    private fun failPending(reason: String) {
        connectContinuation?.let { continuation ->
            connectContinuation = null
            if (continuation.isActive) continuation.resumeWithException(IOException(reason))
        }
        serviceContinuation?.let { continuation ->
            serviceContinuation = null
            if (continuation.isActive) continuation.resumeWithException(IOException(reason))
        }
        descriptorContinuation?.let { continuation ->
            descriptorContinuation = null
            if (continuation.isActive) continuation.resumeWithException(IOException(reason))
        }
        pendingWrite?.complete(false)
        pendingWrite = null
        pendingMtu?.complete(mtu)
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        photoAssembler.reset()
        _photoTransferActive.value = false
        pendingMtu?.complete(mtu)
        val currentGatt = gatt
        gatt = null
        writeCharacteristic = null
        notifyCharacteristic = null
        photoNotifyCharacteristic = null
        rcspWriteCharacteristic = null
        rcspNotifyCharacteristic = null
        rcspNotificationsEnabled = false
        rcspAuthenticated = false
        mtu = 23
        try {
            currentGatt?.disconnect()
            currentGatt?.close()
        } catch (_: Throwable) {
            // Permission loss during lifecycle cleanup should not escape.
        }
    }

    private fun resolveCharacteristics(currentGatt: BluetoothGatt) {
        val rcsp = currentGatt.getService(RCSP_SERVICE_UUID)
        rcspWriteCharacteristic = rcsp?.getCharacteristic(RCSP_WRITE_UUID)
        rcspNotifyCharacteristic = rcsp?.getCharacteristic(RCSP_NOTIFY_UUID)
        val service = currentGatt.getService(SERVICE_UUID)
            ?: run {
                writeCharacteristic = null
                notifyCharacteristic = null
                photoNotifyCharacteristic = null
                return
            }
        writeCharacteristic = service.getCharacteristic(COMMAND_WRITE_UUID)
        notifyCharacteristic = service.getCharacteristic(COMMAND_NOTIFY_UUID)
        photoNotifyCharacteristic = service.getCharacteristic(PHOTO_NOTIFY_UUID)
    }

    @SuppressLint("MissingPermission")
    private suspend fun enableNotifications(
        currentGatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        label: String,
    ) {
        val cccd = characteristic.getDescriptor(CCCD_UUID)
            ?: throw IOException("Eyevue $label CCCD was not found")
        withTimeout(OPERATION_TIMEOUT_MS) {
            suspendCancellableCoroutine<Unit> { continuation ->
                descriptorContinuation = continuation
                continuation.invokeOnCancellation {
                    descriptorContinuation = null
                    closeGatt()
                }
                currentGatt.setCharacteristicNotification(characteristic, true)
                cccd.value = ENABLE_NOTIFICATION_VALUE
                if (!currentGatt.writeDescriptor(cccd)) {
                    descriptorContinuation = null
                    continuation.resumeWithException(IOException("Eyevue $label descriptor write returned false"))
                }
            }
        }
    }

    internal fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED
}
