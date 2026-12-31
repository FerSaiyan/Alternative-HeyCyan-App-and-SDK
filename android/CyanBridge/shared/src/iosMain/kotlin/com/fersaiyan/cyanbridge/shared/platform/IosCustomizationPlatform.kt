package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ota.IosFirmwareUpdates
import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.customization.CustomizationPlatform
import com.fersaiyan.cyanbridge.shared.customization.GlassesDetection
import com.fersaiyan.cyanbridge.shared.customization.GlassesFirmwareInfo
import com.fersaiyan.cyanbridge.shared.customization.GlassesMicCapture
import com.fersaiyan.cyanbridge.shared.customization.HttpResult
import com.fersaiyan.cyanbridge.shared.customization.PickedDocument
import com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity
import com.fersaiyan.cyanbridge.shared.ota.EyevueRcspUpdate
import com.fersaiyan.cyanbridge.shared.ota.FirmwareUpdater
import com.fersaiyan.cyanbridge.shared.ota.toHexText
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.AVFAudio.AVAudioEngine
import platform.Foundation.HTTPBody
import platform.Foundation.HTTPMethod
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.setValue
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTType
import platform.UniformTypeIdentifiers.UTTypeAudio
import platform.UniformTypeIdentifiers.UTTypeData
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume

/**
 * The iPhone side of the customization card (Android: AndroidCustomizationPlatform): the relay with the account token,
 * files from the Files app, the connected glasses and their microphone. Installing goes through [IosFamilyOta], for the
 * families of [IosFirmwareUpdates].
 */
internal class IosCustomizationPlatform : CustomizationPlatform {
    private val glasses: IosFamilyOta? get() = IosFamilyOta.current

    override fun plan(): String = IosProAccountPlatform.localStatus().let { if (it.active) it.plan else "none" }

    override val canInstallFirmware: Boolean get() = CustomizationFamily.entries.any(IosFirmwareUpdates::canInstall)

    override suspend fun detectGlasses(): GlassesDetection = withContext(Dispatchers.Main) {
        val ota = glasses ?: return@withContext missing("Open CyanBridge's main screen and try again.")
        if (ota.updater.isActive) return@withContext missing("A firmware update is already running.")
        when (ota.section?.family) {
            CustomizationFamily.EYEVUE -> detectEyevue(ota.eyevue)
            CustomizationFamily.HEYCYAN -> detectHeyCyan(ota.heyCyan)
            CustomizationFamily.TUNEBUDS -> detectTuneBuds(ota.tuneBuds)
            CustomizationFamily.MOYOUNG, null -> missing("Select and connect HeyCyan, EyeVue or TuneBuds glasses to customize them.")
        }
    }

    private suspend fun detectHeyCyan(heyCyan: IosHeyCyanOta): GlassesDetection {
        if (!heyCyan.isConnected()) return missing("Connect your HeyCyan glasses, then check again.")
        val info = heyCyan.readVersions() ?: return missing("The HeyCyan glasses did not report their firmware versions. Check again.")
        return found(
            CustomizationFamily.HEYCYAN, heyCyan.bluetoothName() ?: "HeyCyan",
            bleHw = info.hardware, bleFw = info.firmware, wifiHw = info.wifiHardware, wifiFw = info.wifiFirmware,
            unitMac = heyCyan.classicAddress(),
            identity = GlassesIdentity(deviceModelCode = GlassesIdentity.modelCode(info.hardware)),
        )
    }

    private suspend fun detectEyevue(eyevue: IosEyevueOta): GlassesDetection {
        if (!eyevue.isConnected()) return missing("Connect your EyeVue glasses, then check again.")
        val target = eyevue.readTarget() ?: return missing("The EyeVue glasses did not report their firmware version. Check again.")
        val known = eyevue.knownGlasses()
        val version = target.version?.let(EyevueRcspUpdate::shortVersion) ?: known.firmwareVersion
            ?: return missing("The EyeVue glasses reported no firmware version.")
        val identity = known.identity ?: GlassesIdentity()
        return found(
            CustomizationFamily.EYEVUE, eyevue.bluetoothName() ?: "EyeVue", known.modelCode ?: target.projectCode ?: "BR28", version,
            null, identity.cameraVersion, unitMac = target.edrAddress, identity = identity,
        )
    }

    private suspend fun detectTuneBuds(tuneBuds: IosTuneBudsOta): GlassesDetection {
        if (!tuneBuds.isConnected()) return missing("Connect your TuneBuds glasses, then check again.")
        val state = tuneBuds.readGlasses()
        if (tuneBuds.classicAddress() == null) {
            return missing("Pair the TuneBuds glasses with CyanBridge again (Scan), then check again: the build needs their Bluetooth address.")
        }
        val version = state?.firmwareVersion ?: return missing("The TuneBuds glasses did not report their firmware version. Check again.")
        return found(
            CustomizationFamily.TUNEBUDS, state.modelCode ?: "TuneBuds", state.modelCode ?: "BT895x", version, null,
            state.identity?.cameraVersion, unitMac = tuneBuds.classicAddress(), identity = state.identity ?: GlassesIdentity(),
        )
    }

    private fun missing(message: String) = GlassesDetection.Missing(message)

    private fun found(
        family: CustomizationFamily,
        model: String,
        bleHw: String?,
        bleFw: String?,
        wifiHw: String?,
        wifiFw: String?,
        unitMac: String?,
        identity: GlassesIdentity,
    ): GlassesDetection {
        val ble = versionToken(bleFw) ?: return missing("The glasses reported no Bluetooth firmware version.")
        return GlassesDetection.Found(
            GlassesFirmwareInfo(
                family = family,
                model = model.filter { it.isLetterOrDigit() || it in " ._()+-" }.trim().take(64).ifBlank { family.label },
                bleHardwareVersion = versionToken(bleHw) ?: family.wire,
                bleFirmwareVersion = ble,
                wifiHardwareVersion = versionToken(wifiHw),
                wifiFirmwareVersion = versionToken(wifiFw),
                unitMac = unitMac,
                identity = identity,
            ),
        )
    }

    /** `[A-Za-z0-9._-]{1,128}` as the server requires, or null. */
    private fun versionToken(raw: String?): String? =
        raw?.trim()?.filter { it.isLetterOrDigit() && it.code < 128 || it in "._-" }?.take(128)?.takeIf { it.isNotEmpty() }

    // ── Relay ──

    override suspend fun api(method: String, path: String, body: String?): HttpResult =
        relay(method, path, body?.encodeToByteArray(), "application/json", emptyMap(), timeoutSeconds = 60.0)

    override suspend fun apiBytes(
        method: String,
        path: String,
        contentType: String,
        headers: Map<String, String>,
        bytes: ByteArray,
    ): HttpResult = relay(method, path, bytes, contentType, headers, timeoutSeconds = 120.0)

    private suspend fun relay(
        method: String,
        path: String,
        body: ByteArray?,
        contentType: String,
        headers: Map<String, String>,
        timeoutSeconds: Double,
    ): HttpResult {
        val base = IosProAccountPlatform.relayBaseUrl.trim().trimEnd('/')
        require(base.startsWith("https://", ignoreCase = true)) { "The relay URL must use HTTPS" }
        val token = IosProAccountPlatform.apiToken()
        if (token.isBlank()) return HttpResult(401, """{"error":"missing_token","message":"Sign in to your CyanBridge account first."}""")
        val request = NSMutableURLRequest(NSURL(string = base + path))
        request.HTTPMethod = method
        request.setTimeoutInterval(timeoutSeconds)
        request.setValue("Bearer $token", forHTTPHeaderField = "Authorization")
        request.setValue("application/json", forHTTPHeaderField = "Accept")
        headers.forEach { (name, value) -> request.setValue(value, forHTTPHeaderField = name) }
        if (body != null) {
            request.setValue(contentType, forHTTPHeaderField = "Content-Type")
            request.HTTPBody = body.toNSData()
        }
        return suspendCancellableCoroutine { continuation ->
            val task = IosHttpTransport.session.dataTaskWithRequest(request) { data, response, error ->
                val result = if (error != null) {
                    Result.failure(IllegalStateException(error.localizedDescription))
                } else {
                    val status = (response as? NSHTTPURLResponse)?.statusCode?.toInt() ?: -1
                    Result.success(HttpResult(status, data?.toKotlinBytes()?.decodeToString().orEmpty()))
                }
                continuation.resumeWith(result)
            }
            continuation.invokeOnCancellation { task.cancel() }
            task.resume()
        }
    }

    override fun sha256Hex(bytes: ByteArray): String = IosFamilyOtaDigests.sha256(bytes).toHexText()

    override suspend fun readDocument(ref: String): PickedDocument = IosCustomizationFiles.read(ref)

    override fun micCapture(family: CustomizationFamily): GlassesMicCapture =
        if (family == CustomizationFamily.TUNEBUDS) IosHeadsetMicCapture else IosBleMicCapture

    override suspend fun installFirmware(ref: String, glasses: GlassesFirmwareInfo, progress: (String) -> Unit, wifiRef: String?): String {
        if (!IosFirmwareUpdates.canInstall(glasses.family)) throw IllegalStateException(FirmwareUpdater.NOT_ON_IPHONE)
        val document = readDocument(ref)
        val refusal = withContext(Dispatchers.Main) {
            val ota = this@IosCustomizationPlatform.glasses
            if (ota == null) "Open CyanBridge's main screen and try again." else ota.updater.installPicked(document)
        }
        refusal?.let { throw IllegalStateException(it) }
        return "Installing. Follow the progress in the Glasses dashboard's firmware section."
    }
}

/** Files picked in the Files app: iOS copies them into the app, and the copy's path is the reference. */
internal object IosCustomizationFiles {
    private const val MAX_BYTES = 96 * 1024 * 1024

    /** Held here: the picker keeps its delegate weakly. */
    private var delegate: PickerDelegate? = null

    /** The picked file's path, or null when the user cancelled. */
    suspend fun pick(audioOnly: Boolean = false): String? = suspendCancellableCoroutine { continuation ->
        val presenter = IosMediaPlatform.topViewController()
        if (presenter == null) {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        val types: List<UTType> = listOf(if (audioOnly) UTTypeAudio else UTTypeData)
        val picker = UIDocumentPickerViewController(forOpeningContentTypes = types, asCopy = true)
        val handler = PickerDelegate { url ->
            delegate = null
            if (continuation.isActive) continuation.resume(url?.path)
        }
        delegate = handler
        picker.delegate = handler
        presenter.presentViewController(picker, animated = true, completion = null)
    }

    /** The file type is left to its name: the server's list of audio types decides. */
    fun read(path: String): PickedDocument {
        val bytes = IosMediaPlatform.readFile(path) ?: throw IllegalStateException("The file cannot be read")
        check(bytes.size <= MAX_BYTES) { "The file is too large" }
        return PickedDocument(path.substringAfterLast('/'), null, bytes)
    }

    private class PickerDelegate(private val onPicked: (NSURL?) -> Unit) : NSObject(), UIDocumentPickerDelegateProtocol {
        override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) =
            onPicked(didPickDocumentsAtURLs.firstOrNull() as? NSURL)

        override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) = onPicked(null)
    }
}

/** What a take needs to be free of, and its common end conditions (Android: OpusMicCapture). */
private object TakeRules {
    const val FIRST_AUDIO_TIMEOUT_MS = 5_000L
    const val STREAM_GAP_END_MS = 800L
    const val POLL_MS = 50L

    fun checkFree() {
        val ota = IosFamilyOta.current ?: throw IllegalStateException("Could not open the glasses microphone")
        if (ota.audioBusy) throw IllegalStateException("Wait until the voice question, Gemini Live or recording ends.")
        if (com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator.currentSession() != null) {
            throw IllegalStateException("The glasses are busy. Try again in a moment.")
        }
    }
}

/** Collects one take on the main thread; [opened] starts counting once the stream runs. */
private class Take(private val maxMs: Long, private val stop: Deferred<Unit>, private val onPcm: (ByteArray) -> Unit) {
    private val chunks = ArrayList<ByteArray>()
    private var size = 0
    private var lastAt = 0L

    fun add(pcm: ByteArray) {
        if (pcm.isEmpty() || durationMs >= maxMs) return
        chunks += pcm
        size += pcm.size
        lastAt = platformElapsedRealtimeMillis()
        onPcm(pcm)
    }

    private val durationMs: Long get() = size / 32L

    suspend fun awaitEnd() {
        val opened = platformElapsedRealtimeMillis()
        while (!stop.isCompleted && durationMs < maxMs) {
            delay(TakeRules.POLL_MS)
            val now = platformElapsedRealtimeMillis()
            if (size == 0 && now - opened > TakeRules.FIRST_AUDIO_TIMEOUT_MS) throw IllegalStateException("The glasses sent no audio")
            if (size > 0 && now - lastAt > TakeRules.STREAM_GAP_END_MS) break
        }
    }

    fun pcm(): ByteArray {
        val out = ByteArray(size)
        var offset = 0
        chunks.forEach { chunk ->
            chunk.copyInto(out, offset)
            offset += chunk.size
        }
        return out
    }
}

/** HeyCyan and EyeVue: their microphone stream over Bluetooth data, already decoded to 16 kHz by the question path. */
private object IosBleMicCapture : GlassesMicCapture {
    override suspend fun record(maxMs: Long, stop: Deferred<Unit>, onPcm: (ByteArray) -> Unit): ByteArray = withContext(Dispatchers.Main) {
        TakeRules.checkFree()
        val take = Take(maxMs, stop, onPcm)
        try {
            if (!IosGlassesVoiceStream.openContinuous(take::add)) throw IllegalStateException("Could not open the glasses microphone")
            take.awaitEnd()
        } finally {
            withContext(NonCancellable) { IosGlassesVoiceStream.closeContinuous() }
        }
        take.pcm()
    }
}

/** TuneBuds: their microphone reaches the phone as a Bluetooth headset. Never the iPhone's own microphone. */
@OptIn(ExperimentalForeignApi::class)
private object IosHeadsetMicCapture : GlassesMicCapture {
    override suspend fun record(maxMs: Long, stop: Deferred<Unit>, onPcm: (ByteArray) -> Unit): ByteArray = withContext(Dispatchers.Main) {
        TakeRules.checkFree()
        if (!IosChatPlatform.requestMicrophonePermission()) {
            throw IllegalStateException("Allow microphone access for CyanBridge to record from the glasses")
        }
        val take = Take(maxMs, stop, onPcm)
        val engine = AVAudioEngine()
        var tapped = false
        try {
            val glassesInput = IosChatPlatform.isGlassesMicrophoneLabel(IosChatPlatform.configureRecordingSession())
            if (!glassesInput || !IosChatPlatform.awaitBluetoothInput()) {
                throw IllegalStateException("The glasses microphone is not available. Connect the TuneBuds as a Bluetooth headset (calls) and try again.")
            }
            val input = engine.inputNode
            val format = input.outputFormatForBus(0u)
            if (format.sampleRate <= 0.0 || format.channelCount == 0u) throw IllegalStateException("The microphone could not start")
            val resampler = PcmResampler(format.sampleRate.toInt())
            input.installTapOnBus(0u, bufferSize = 1024u, format = format) { buffer, _ ->
                val channel = buffer?.floatChannelData?.get(0) ?: return@installTapOnBus
                val samples = ShortArray(buffer.frameLength.toInt()) { QuestionAudio.floatToPcm16(channel[it]) }
                dispatch_async(dispatch_get_main_queue()) { take.add(pcmBytes(resampler.process(samples))) }
            }
            tapped = true
            engine.prepare()
            if (!engine.startAndReturnError(null)) throw IllegalStateException("The microphone could not start")
            take.awaitEnd()
        } finally {
            if (tapped) engine.inputNode.removeTapOnBus(0u)
            engine.stop()
            IosRecordingGuard.releaseAudio()
        }
        take.pcm()
    }

    private fun pcmBytes(samples: ShortArray) = ByteArray(samples.size * 2).also { out ->
        samples.forEachIndexed { i, sample ->
            out[2 * i] = sample.toByte()
            out[2 * i + 1] = (sample.toInt() shr 8).toByte()
        }
    }
}
