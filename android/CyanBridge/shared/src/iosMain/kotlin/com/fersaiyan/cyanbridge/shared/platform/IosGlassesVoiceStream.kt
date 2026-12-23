package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.audio.PacketMicrophone
import com.fersaiyan.cyanbridge.shared.audio.PacketMicrophoneStream
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesBridge
import kotlinx.coroutines.Job
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.cinterop.get
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatInt16
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Speech.SFSpeechAudioBufferRecognitionRequest
import platform.Speech.SFSpeechRecognitionTask
import platform.Speech.SFSpeechRecognizer
import platform.posix.memcpy
import kotlin.coroutines.resume
import kotlin.math.sqrt

/**
 * A spoken question through the glasses' microphone over Bluetooth data, for when iOS refuses the phone microphone
 * (screen off / app in the background: '!int'). The glasses stream Opus (HeyCyan speech-recognition mode, like
 * Android's HeyCyanMicCapture); the Swift host decodes it to 16 kHz PCM ([onPcm]). An energy endpoint ends the
 * question; the PCM is also kept as a WAV in Documents (ble_question_last.wav) to check the audio. Main thread only.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosGlassesVoiceStream {
    private const val TAG = "IosGlassesVoice"
    private const val SAMPLE_RATE = 16_000
    private const val FRAME_SAMPLES = SAMPLE_RATE / 50 // 20 ms
    private const val FIRST_AUDIO_TIMEOUT_MS = 3_000L
    private const val ONSET_TIMEOUT_MS = 6_000L
    private const val END_SILENCE_MS = 1_000L
    private const val MAX_MS = 12_000L
    private const val LATE_EVENT_GUARD_MS = 600L
    private const val START_ATTEMPTS = 12
    private const val START_RETRY_MS = 150L
    private const val WAKE_STREAM_WAIT_MS = 1_000L
    /** The recognizer's final result after the audio ends: usually well under this. */
    private const val FINAL_WORDS_WAIT_MS = 800L
    private const val BEEP_SKIP_MS = 1_000L
    private const val MIN_SPEECH_RMS = 600.0
    /** No new audio for this long after it started: the stream stalled (2026-11-29, after a photo transfer). */
    private const val STALL_MS = 1_500L
    private const val PACKET_STOP_WAIT_MS = 1_000L

    /** Longer than EyeVue's 700 ms pause before it asks for a lost photo again. */
    private const val PHOTO_SETTLED_MS = 900L

    /** Only a photo that neither arrives nor fails reaches this; EyeVue's two tries end sooner. */
    private const val QUESTION_PHOTO_CAP_MS = 20_000L

    /** The attached glasses that stream their microphone (IosHeyCyanGlasses); null: none. */
    var bridge: (() -> VendorGlassesBridge?)? = null

    /** True from the start command until shortly after the stop: their "AI mic opened" notify is not a wake word. */
    var isCapturing = false
        private set

    /** Glasses that stream raw Opus packets over their own BLE link (EyeVue registers itself here); null: none. */
    var packetMicrophone: PacketMicrophone? = null

    /** The HeyCyan vendor SDK drives the glasses. */
    val vendorAttached: Boolean get() = bridge?.invoke() != null

    /** The packet microphone of the selected glasses, when no vendor SDK session is up. */
    private val packets: PacketMicrophone? get() = packetMicrophone?.takeIf { !vendorAttached && it.isAvailable }

    /**
     * These glasses' questions use their Bluetooth microphone with the app open too (EyeVue, as on Android: the call
     * link damages a photo that arrives at the same time). HeyCyan's is only for the screen off.
     */
    val preferredInForeground: Boolean get() = packets != null

    val isAvailable: Boolean get() = vendorAttached || packets != null

    /** The open stream of a packet microphone. */
    private var packetStream: PacketMicrophoneStream? = null

    /** The last stream's stop command; a new stream waits for it, or the stop would close the new one. */
    private var packetStop: Job? = null

    /** Waits (at most [capMs]) for a photo on its way over Bluetooth, before a cue or a microphone disturbs it. */
    suspend fun awaitPhotoTransfer(capMs: Long) {
        val glasses = packets ?: return
        if (!glasses.isPhotoPending) return
        val started = platformElapsedRealtimeMillis()
        val done = withTimeoutOrNull(capMs) { while (glasses.isPhotoPending) delay(50L) } != null
        PlatformLogger.i(TAG, "Question held ${platformElapsedRealtimeMillis() - started} ms for the photo transfer (finished=$done)")
    }

    /**
     * A photo question on these glasses listens only once its photo is in: an open microphone, their own or the call link,
     * costs photo parts they never send again. The transfer counts as over after [PHOTO_SETTLED_MS] without one, because
     * a lost photo is asked for once more after a short pause. False when the photo failed: there is nothing to ask about.
     */
    suspend fun awaitQuestionPhoto(): Boolean {
        val glasses = packets ?: return true
        val started = platformElapsedRealtimeMillis()
        var quietSince = if (glasses.isPhotoPending) null else started - PHOTO_SETTLED_MS
        while (!IosPhotoQuestionWait.hasFailed) {
            val now = platformElapsedRealtimeMillis()
            quietSince = if (glasses.isPhotoPending) null else quietSince ?: now
            if (quietSince != null && now - quietSince >= PHOTO_SETTLED_MS) break
            if (now - started >= QUESTION_PHOTO_CAP_MS) break
            delay(50L)
        }
        val failed = IosPhotoQuestionWait.hasFailed
        val waited = platformElapsedRealtimeMillis() - started
        IosQuestionLatency.step(if (failed) "photo failed after $waited ms: not listening" else "photo first: listening after $waited ms")
        return !failed
    }

    private val samples = ArrayList<Short>()
    private var chunks = 0
    private val scope = MainScope()

    /** Live words of the question (SFSpeech fed with the stream as it arrives); empty without a recognizer. */
    private var liveText = ""
    private var liveFinal = false
    private var request: SFSpeechAudioBufferRecognitionRequest? = null
    private var task: SFSpeechRecognitionTask? = null
    private val pcmFormat by lazy { AVAudioFormat(commonFormat = AVAudioPCMFormatInt16, sampleRate = SAMPLE_RATE.toDouble(), channels = 1u, interleaved = true) }

    /**
     * The question: its PCM and the words recognised while it was spoken (blank when none came). [openedFresh]: the
     * stream was opened for it, so it starts with the glasses' beep.
     */
    class Question(val pcm: ShortArray, val words: String, val openedFresh: Boolean = false) {
        /** The PCM a model hears: without the opening beep (about 0.9 s, then digital silence) of a fresh stream. */
        fun speechPcm(): ShortArray {
            if (!openedFresh) return pcm
            val skip = (SAMPLE_RATE * BEEP_SKIP_MS / 1000).toInt()
            return if (pcm.size > skip) pcm.copyOfRange(skip, pcm.size) else ShortArray(0)
        }
    }

    /** Gemini Live's microphone with the screen off ([openContinuous]): every PCM16 packet goes there, no endpoint. */
    private var continuousSink: ((ByteArray) -> Unit)? = null

    /** PCM16 from the host while capturing. */
    fun onPcm(data: NSData) {
        if (!isCapturing) return
        val bytes = ByteArray(data.length.toInt())
        if (bytes.isNotEmpty()) bytes.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
        continuousSink?.let { sink ->
            sink(bytes)
            return
        }
        val count = bytes.size / 2
        for (i in 0 until count) {
            samples += ((bytes[2 * i].toInt() and 0xFF) or (bytes[2 * i + 1].toInt() shl 8)).toShort()
        }
        // The recognizer hears the question while it is spoken: the words are ready when it ends.
        request?.let { live ->
            val buffer = AVAudioPCMBuffer(pCMFormat = pcmFormat, frameCapacity = count.toUInt()) ?: return@let
            buffer.frameLength = count.toUInt()
            val channel = buffer.int16ChannelData?.get(0) ?: return@let
            bytes.usePinned { memcpy(channel, it.addressOf(0), (count * 2).toULong()) }
            live.appendAudioPCMBuffer(buffer)
        }
        if (chunks++ == 0) IosQuestionLatency.step("glasses microphone over Bluetooth: first audio")
    }

    /**
     * The question (16 kHz mono PCM and the words [recognizer] heard live), or null when no audio came or nobody
     * spoke. [onDevice] asks for on-device recognition (needs Siri or Dictation on).
     */
    /** A refused microphone start waits this long for the wake photo to finish crossing Bluetooth. */
    private const val WAKE_PHOTO_WAIT_MS = 8_000L

    suspend fun captureQuestion(recognizer: SFSpeechRecognizer?, onDevice: Boolean, useWakeStream: Boolean = true): Question? {
        val glasses = bridge?.invoke() ?: return null
        samples.clear()
        chunks = 0
        startRecognition(recognizer, onDevice)
        isCapturing = true
        IosQuestionLatency.step("glasses microphone over Bluetooth: opening")
        val started = platformElapsedRealtimeMillis()
        // "Hey Cyan" puts the glasses in speech-recognition mode themselves: use that stream when it is there (one beep).
        var opened = useWakeStream && listenToWakeStream(glasses)
        val usedWakeStream = opened
        // Otherwise open it: right after "Hey Cyan" the glasses may still be busy (~150 ms or more): QCSDK refuses a
        // new mode while one is in flight (2026-11-29: "glasses mode -1" 3 ms after the request). Ask again briefly.
        for (attempt in 1..START_ATTEMPTS) {
            if (opened) break
            opened = suspendCancellableCoroutine { continuation ->
                glasses.startVoiceStream { ok -> if (continuation.isActive) continuation.resume(ok) }
            }
            PlatformLogger.i(TAG, "Glasses microphone stream start (try $attempt): accepted=$opened")
            if (opened) break
            delay(START_RETRY_MS)
        }
        if (!opened && IosQuestionPhotoPrefetch.awaitWakePhoto(WAKE_PHOTO_WAIT_MS)) {
            // The wake photo was still crossing Bluetooth: the glasses take one mode at a time.
            opened = suspendCancellableCoroutine { continuation ->
                glasses.startVoiceStream { ok -> if (continuation.isActive) continuation.resume(ok) }
            }
            PlatformLogger.i(TAG, "Glasses microphone stream start after the wake photo: accepted=$opened")
        }
        IosQuestionLatency.step("glasses microphone over Bluetooth: " + if (opened) "open" else "refused")
        try {
            if (!opened) return null
            val firstAudio = withTimeoutOrNull(FIRST_AUDIO_TIMEOUT_MS) { while (samples.isEmpty()) delay(20) }
            if (firstAudio == null) {
                PlatformLogger.w(TAG, "No audio from the glasses within $FIRST_AUDIO_TIMEOUT_MS ms")
                return null
            }
            val endedBy = endpoint(platformElapsedRealtimeMillis())
            val pcm = samples.toShortArray()
            PlatformLogger.i(
                TAG,
                "Glasses microphone: ${pcm.size * 1000L / SAMPLE_RATE} ms of audio in $chunks chunks, ended by $endedBy, " +
                    "level max ${maxRms(pcm)} rms",
            )
            IosQuestionLatency.step("glasses microphone over Bluetooth: ended by $endedBy")
            saveWav(pcm)
            // The recognizer is the better judge of a short word ("Leitura", 2026-11-30: live words, no energy onset).
            if ((endedBy == "no speech" || endedBy == "stream stalled") && liveText.isBlank()) return null
            val words = finishRecognition()
            IosQuestionLatency.step(if (words.isBlank()) "live words: none" else "live words ready")
            return Question(pcm, words, openedFresh = !usedWakeStream)
        } finally {
            cancelRecognition()
            glasses.stopVoiceStream { }
            // Their late "AI mic opened" notify is still not a wake word, but the question goes on at once.
            scope.launch {
                delay(LATE_EVENT_GUARD_MS)
                if (continuousSink == null) isCapturing = false
            }
        }
    }

    /**
     * Opens the glasses' microphone stream for a whole Gemini Live session (screen off): 16 kHz mono PCM16 to [onPcm]
     * until [closeContinuous], with no endpoint or length limit. The host keeps it alive with the voice heartbeat.
     * False when there are no such glasses or they refused it.
     */
    suspend fun openContinuous(onPcm: (ByteArray) -> Unit): Boolean {
        packets?.let { return openPackets(it, onPcm) }
        val glasses = bridge?.invoke() ?: return false
        samples.clear()
        chunks = 0
        continuousSink = onPcm
        isCapturing = true
        var opened = false
        for (attempt in 1..START_ATTEMPTS) {
            opened = suspendCancellableCoroutine { continuation ->
                glasses.startVoiceStream { ok -> if (continuation.isActive) continuation.resume(ok) }
            }
            PlatformLogger.i(TAG, "Glasses microphone stream for Live (try $attempt): accepted=$opened")
            if (opened) break
            delay(START_RETRY_MS)
        }
        if (!opened && IosQuestionPhotoPrefetch.awaitWakePhoto(WAKE_PHOTO_WAIT_MS)) {
            opened = suspendCancellableCoroutine { continuation ->
                glasses.startVoiceStream { ok -> if (continuation.isActive) continuation.resume(ok) }
            }
            PlatformLogger.i(TAG, "Glasses microphone stream for Live after the wake photo: accepted=$opened")
        }
        if (!opened) closeContinuous()
        return opened
    }

    /** [openContinuous] for a packet microphone: true once its first audio arrived. */
    private suspend fun openPackets(glasses: PacketMicrophone, onPcm: (ByteArray) -> Unit): Boolean {
        closeContinuous()
        val stream = PacketMicrophoneStream(glasses, IosOpusPacketDecoder(), scope, onPcm)
        packetStream = stream
        isCapturing = true
        val opened = try {
            packetStop?.let { stop -> withTimeoutOrNull(PACKET_STOP_WAIT_MS) { stop.join() } }
            stream.open()
        } catch (failure: Throwable) {
            closeContinuous()
            throw failure
        }
        // A stream closed while it was opening stays closed.
        if (packetStream !== stream) return false
        if (!opened) closeContinuous()
        return opened
    }

    /** Ends [openContinuous]'s stream. Idempotent. */
    fun closeContinuous() {
        packetStream?.let { stream ->
            packetStream = null
            packetStop = stream.close()
            scope.launch {
                delay(LATE_EVENT_GUARD_MS)
                if (packetStream == null && continuousSink == null) isCapturing = false
            }
        }
        if (continuousSink == null) return
        continuousSink = null
        bridge?.invoke()?.stopVoiceStream { }
        PlatformLogger.i(TAG, "Glasses microphone stream for Live closed")
        scope.launch {
            delay(LATE_EVENT_GUARD_MS)
            if (continuousSink == null) isCapturing = false
        }
    }

    private fun startRecognition(recognizer: SFSpeechRecognizer?, onDevice: Boolean) {
        liveText = ""
        liveFinal = false
        if (recognizer == null) return
        val live = SFSpeechAudioBufferRecognitionRequest().apply {
            shouldReportPartialResults = true
            if (onDevice && recognizer.supportsOnDeviceRecognition) requiresOnDeviceRecognition = true
        }
        request = live
        task = recognizer.recognitionTaskWithRequest(live) { result, error ->
            result?.bestTranscription?.formattedString?.takeIf { it.isNotBlank() }?.let { heard ->
                if (liveText.isEmpty()) IosQuestionLatency.step("glasses microphone over Bluetooth: first live words")
                liveText = heard
            }
            if (result?.isFinal() == true) liveFinal = true
            if (error != null) liveFinal = true
        }
    }

    /** Ends the live recognition and waits briefly for its final words. */
    private suspend fun finishRecognition(): String {
        val live = request ?: return ""
        live.endAudio()
        withTimeoutOrNull(FINAL_WORDS_WAIT_MS) { while (!liveFinal) delay(30) }
        return liveText.trim()
    }

    private fun cancelRecognition() {
        task?.cancel()
        task = null
        request = null
    }

    /**
     * Energy endpoint. The glasses beep when their microphone opens and the beep is in the stream (2026-11-29:
     * 0.9 s at 8 000–18 000 rms, then digital silence), so the first [BEEP_SKIP_MS] are ignored; after it the noise
     * floor is the quietest frame so far, speech is a frame above 4x it (at least [MIN_SPEECH_RMS]), and the question
     * ends after [END_SILENCE_MS] without speech. New live words count as speech too: a one-word command said right
     * after the wake word's beep falls in the skipped part (2026-11-30: "Leitura" and "cor foto" were recognised but
     * ended by "no speech").
     */
    private suspend fun endpoint(started: Long): String {
        val skipSamples = (SAMPLE_RATE * BEEP_SKIP_MS / 1000).toInt()
        var lastSize = samples.size
        var lastGrowthAt = platformElapsedRealtimeMillis()
        var floor = Double.MAX_VALUE
        var spoke = false
        var lastVoiceAt = 0L
        var examined = 0
        var heard = ""
        while (true) {
            val now = platformElapsedRealtimeMillis()
            if (liveText != heard) {
                heard = liveText
                if (!spoke) IosQuestionLatency.step("glasses microphone over Bluetooth: speech started (live words)")
                spoke = true
                lastVoiceAt = now
            }
            while (examined + FRAME_SAMPLES <= samples.size) {
                var sum = 0.0
                for (i in examined until examined + FRAME_SAMPLES) sum += samples[i].toDouble() * samples[i]
                val rms = sqrt(sum / FRAME_SAMPLES)
                examined += FRAME_SAMPLES
                if (examined <= skipSamples) continue
                floor = minOf(floor, maxOf(rms, 1.0))
                if (rms > maxOf(floor * 4, MIN_SPEECH_RMS)) {
                    if (!spoke) IosQuestionLatency.step("glasses microphone over Bluetooth: speech started")
                    spoke = true
                    lastVoiceAt = now
                }
            }
            if (samples.size != lastSize) {
                lastSize = samples.size
                lastGrowthAt = now
            }
            when {
                now - lastGrowthAt >= STALL_MS -> return if (spoke) "stream stalled after speech" else "stream stalled"
                spoke && now - lastVoiceAt >= END_SILENCE_MS -> return "pause after speech"
                !spoke && now - started >= ONSET_TIMEOUT_MS -> return "no speech"
                now - started >= MAX_MS -> return "maximum length"
            }
            delay(50)
        }
    }

    /**
     * Listens to the stream "Hey Cyan" opened, without changing the glasses' mode; true when audio arrives within
     * [WAKE_STREAM_WAIT_MS]. Logged either way, to see on a device whether the glasses stream after their wake word.
     */
    private suspend fun listenToWakeStream(glasses: VendorGlassesBridge): Boolean {
        val listening = suspendCancellableCoroutine { continuation ->
            glasses.listenVoiceStream { ok -> if (continuation.isActive) continuation.resume(ok) }
        }
        if (!listening) return false
        val arrived = withTimeoutOrNull(WAKE_STREAM_WAIT_MS) { while (samples.isEmpty()) delay(20) } != null
        IosQuestionLatency.step(
            if (arrived) "glasses microphone over Bluetooth: using the wake word's stream (one beep)"
            else "glasses microphone over Bluetooth: no wake-word stream in $WAKE_STREAM_WAIT_MS ms, opening mode 7",
        )
        PlatformLogger.i(TAG, "Wake-word stream: " + if (arrived) "audio arrived, used as is" else "no audio, opening the stream")
        return arrived
    }

    private fun maxRms(pcm: ShortArray): Int {
        var max = 0.0
        var i = 0
        while (i + FRAME_SAMPLES <= pcm.size) {
            var sum = 0.0
            for (j in i until i + FRAME_SAMPLES) sum += pcm[j].toDouble() * pcm[j]
            max = maxOf(max, sqrt(sum / FRAME_SAMPLES))
            i += FRAME_SAMPLES
        }
        return max.toInt()
    }

    /** Documents/ble_question_last.wav: the last question heard this way, to listen to on a Mac. */
    private fun saveWav(pcm: ShortArray) {
        runCatching {
            val bytes = QuestionAudio.wav(pcm)
            val path = PlatformFilePaths.dataDirectory() + "/ble_question_last.wav"
            NSFileManager.defaultManager.removeItemAtPath(path, null)
            IosMediaPlatform.writeFile(path, bytes)
        }
    }
}
