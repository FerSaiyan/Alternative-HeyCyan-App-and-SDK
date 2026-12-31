package com.fersaiyan.cyanbridge.ai.image

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.audio.AudioSessionHandle
import com.fersaiyan.cyanbridge.audio.PcmRecorder
import com.fersaiyan.cyanbridge.audio.VendorPcmMicrophone
import com.fersaiyan.cyanbridge.shared.assistant.SpokenFollowUps
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionRequest
import com.fersaiyan.cyanbridge.shared.audio.PcmEnergy
import com.fersaiyan.cyanbridge.shared.audio.QuestionEndpoint
import com.fersaiyan.cyanbridge.shared.audio.TentativeEndpoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/** No speech started, and Android was feeding the recorder silence instead of the microphone. */
class MicrophoneSilencedException : IllegalStateException("The microphone was silenced by Android")

/**
 * Owns only PCM capture. The caller owns the [AudioSessionRequest.VoiceCapture] session (so Gemini
 * Live and voice plugins pause their microphones while the question is recorded and an ambient
 * probe stops), the Bluetooth route and cue playback.
 */
class AudioQuestionRecorder(private val context: Context) {
    /**
     * Records into a session the caller owns (and closes); its route is left as is. With
     * [sdkStream] (Mentra Live PCM, MemoMind's decoded Opus link) the glasses' SDK stream is
     * recorded instead of an Android input, so no Bluetooth headset route and no phone microphone
     * access are needed; it is closed with the recording.
     */
    suspend fun record(
        session: AudioSessionHandle,
        onsetTimeoutMs: Long,
        preferredInput: AudioDeviceInfo?,
        sdkStream: SdkMicrophoneStream? = null,
        /** Sees the recording while it is made (LatencyExperiments: early start, scoring while recording). */
        observer: RecordingObserver? = null,
        /** A follow-up window: nobody may be speaking, so the glasses' own sounds must not count as speech. */
        followUp: Boolean = false,
    ): File? =
        withContext(Dispatchers.IO) {
            var source: SampleSource? = null
            try {
                val active = if (sdkStream != null) SdkSource(sdkStream) else recorderSource(session, preferredInput)
                source = active
                val guardMs = when {
                    !followUp -> 0L
                    sdkStream != null -> sdkStream.followUpGuardMs
                    // Headset route: the end of "Anything else?" still plays on the glasses.
                    else -> HEADSET_FOLLOW_UP_GUARD_MS
                }
                capture(active, onsetTimeoutMs, observer, followUp, guardMs)
            } finally {
                source?.close(session)
            }
        }

    /**
     * Tests (LatencyExperiments benches): the same capture loop over [pcm] (16 kHz mono) delivered in real time, 20 ms
     * at a time, followed by silence, as a microphone would.
     */
    suspend fun recordPaced(pcm: ShortArray, onsetTimeoutMs: Long, observer: RecordingObserver? = null): File? =
        withContext(Dispatchers.IO) { capture(PacedSource(pcm), onsetTimeoutMs, observer) }

    /** Receives a question's audio while it is recorded. Called on the recording thread; keep it quick. */
    interface RecordingObserver {
        /** Silence after speech that makes a tentative end, or null for none. */
        val tentativeSilenceMs: Long? get() = null

        /** Each chunk as it is written ([count] samples of [samples]). */
        fun onPcm(samples: ShortArray, count: Int) {}

        /** [tentativeSilenceMs] of silence followed speech: [snapshot] is the recording so far, as a WAV the observer owns. */
        fun onTentativeEnd(snapshot: File) {}

        /** Speech came back after a tentative end: the question goes on. */
        fun onSpeechResumed() {}
    }

    private suspend fun capture(
        active: SampleSource,
        onsetTimeoutMs: Long,
        observer: RecordingObserver?,
        followUp: Boolean = false,
        guardMs: Long = 0L,
    ): File? {
        val dir = File(context.cacheDir, "audio-questions").apply { mkdirs() }
        val file = File.createTempFile("question-", ".wav", dir)
        var completed = false
        try {
            Log.i(TAG, "Capture started input=${active.label}")
            val endpoint = if (followUp) {
                // The guard is added to the window, so there is as much time to speak as before.
                QuestionEndpoint(onsetTimeoutMs + guardMs, minimumOnsetMs = SpokenFollowUps.MINIMUM_SPEECH_MS, onsetGuardMs = guardMs)
            } else {
                QuestionEndpoint(onsetTimeoutMs = onsetTimeoutMs)
            }
            val tentative = observer?.tentativeSilenceMs?.let { TentativeEndpoint(tentativeSilenceMs = it) }
            // Early start needs the recording so far as a file of its own; kept only then.
            val mirror = if (tentative != null) java.io.ByteArrayOutputStream() else null
            val start = SystemClock.elapsedRealtime()
            val samples = ShortArray(320)
            var lastVoicedAt = 0L
            RandomAccessFile(file, "rw").use { output ->
                output.write(ByteArray(44))
                var dataBytes = 0
                var lastAudioAt = 0L
                var loggedGap = false
                var levelSum = 0.0
                var levelFrames = 0
                while (true) {
                    coroutineContext.ensureActive()
                    // Nonblocking reads let cancellation interrupt even a stalled audio driver.
                    val count = active.read(samples)
                    check(count >= 0) { "Microphone read failed ($count)" }
                    val elapsed = SystemClock.elapsedRealtime() - start
                    val decision = if (count == 0) {
                        check(elapsed < 120_000) { "Microphone capture stalled" }
                        // A glasses stream can stop on its own (EyeVue ends it after the speaker
                        // finishes): time without audio counts as silence, so the question still ends.
                        val gap = elapsed - lastAudioAt
                        if (active !is SdkSource || gap < SDK_GAP_AS_SILENCE_MS) {
                            kotlinx.coroutines.delay(10)
                            continue
                        }
                        if (!loggedGap) Log.i(TAG, "No glasses audio for $gap ms; counting it as silence")
                        loggedGap = true
                        lastAudioAt = elapsed
                        tentative?.advance(voiced = false, frameMs = gap)?.let { onTentative(it, observer, mirror, dir) }
                        endpoint.advance(voiced = false, frameMs = gap, elapsedMs = elapsed)
                    } else {
                        lastAudioAt = elapsed
                        loggedGap = false
                        val pcm = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
                        repeat(count) { pcm.putShort(samples[it]) }
                        output.write(pcm.array())
                        mirror?.write(pcm.array())
                        dataBytes += count * 2
                        observer?.onPcm(samples, count)
                        val rms = PcmEnergy.rms(samples, 0, count)
                        if (rms >= QuestionEndpoint.VOICED_RMS_THRESHOLD) lastVoicedAt = SystemClock.elapsedRealtime()
                        if (com.fersaiyan.cyanbridge.BuildConfig.DEBUG) {
                            levelSum += rms; levelFrames++
                            if (levelFrames >= 10) {
                                Log.d(TAG, "Question mic level rms=${(levelSum / levelFrames).toInt()} at +${elapsed} ms")
                                levelSum = 0.0; levelFrames = 0
                            }
                        }
                        val voiced = rms >= QuestionEndpoint.VOICED_RMS_THRESHOLD
                        val frameMs = (count * 1000L / SAMPLE_RATE).coerceAtLeast(1)
                        tentative?.advance(voiced, frameMs)?.let { onTentative(it, observer, mirror, dir) }
                        endpoint.advance(voiced = voiced, frameMs = frameMs, elapsedMs = elapsed)
                    }
                    when (decision) {
                        QuestionEndpoint.Decision.CONTINUE -> Unit
                        QuestionEndpoint.Decision.NO_SPEECH -> {
                            // Android fed silence instead of the microphone: nobody could be heard.
                            if (active.silenced) throw MicrophoneSilencedException()
                            return null
                        }
                        QuestionEndpoint.Decision.LIMIT_REACHED -> error("Question exceeded the two-minute recording limit; please ask again")
                        QuestionEndpoint.Decision.COMPLETE -> break
                    }
                }
                output.seek(0)
                output.write(wavHeader(dataBytes))
            }
            coroutineContext.ensureActive()
            completed = true
            Log.i(TAG, "Capture complete bytes=${file.length()} input=${active.label}")
            if (lastVoicedAt > 0L) {
                QuestionLatency.onSpeechEnded(lastVoicedAt)
                Log.i(TAG, "Question speech ended ${SystemClock.elapsedRealtime() - lastVoicedAt} ms before capture complete")
            }
            if (com.fersaiyan.cyanbridge.BuildConfig.DEBUG && active !is PacedSource) runCatching {
                // Debug builds: keep a copy of each question recording for field diagnosis.
                val debugDir = java.io.File(context.getExternalFilesDir(null), "question-debug").apply { mkdirs() }
                file.copyTo(java.io.File(debugDir, "q_${System.currentTimeMillis()}.wav"), overwrite = false)
            }
            return file
        } finally {
            if (!completed) file.delete()
        }
    }

    private fun onTentative(event: TentativeEndpoint.Event, observer: RecordingObserver?, mirror: java.io.ByteArrayOutputStream?, dir: File) {
        when (event) {
            TentativeEndpoint.Event.NONE -> Unit
            TentativeEndpoint.Event.RESUMED -> {
                Log.i(TAG, "EARLY_START speech resumed after a tentative end")
                observer?.onSpeechResumed()
            }
            TentativeEndpoint.Event.TENTATIVE_END -> {
                val bytes = mirror?.toByteArray() ?: return
                val snapshot = File.createTempFile("question-early-", ".wav", dir)
                snapshot.outputStream().use { out ->
                    out.write(wavHeader(bytes.size))
                    out.write(bytes)
                }
                Log.i(TAG, "EARLY_START tentative end bytes=${bytes.size}")
                observer?.onTentativeEnd(snapshot)
            }
        }
    }

    private fun recorderSource(session: AudioSessionHandle, preferredInput: AudioDeviceInfo?): SampleSource {
        val recorder = try {
            session.openRecorder(
                source = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRateHz = SAMPLE_RATE,
                bufferBytes = { minBuffer -> maxOf(minBuffer * 2, 2560) },
                preferredDevice = preferredInput,
                requirePreferredDevice = true,
            )
        } catch (failure: PcmRecorder.OpenException) {
            error(
                when (failure.failure) {
                    PcmRecorder.Failure.NO_BUFFER -> "Microphone input is unavailable"
                    PcmRecorder.Failure.PREFERRED_DEVICE_REJECTED -> "Could not select glasses microphone"
                    else -> "Microphone could not initialize"
                },
            )
        }
        if (!recorder.start()) {
            session.closeRecorder(recorder)
            error("Microphone could not start")
        }
        return RecorderSource(recorder)
    }

    /** 16 kHz mono PCM16 samples, read without blocking. */
    private interface SampleSource {
        val label: String

        /** Android is feeding silence instead of the microphone (see [PcmRecorder.isSilenced]). */
        val silenced: Boolean get() = false

        /** Fills [samples] with what is available; 0 when nothing is yet. */
        fun read(samples: ShortArray): Int

        fun close(session: AudioSessionHandle)
    }

    private class RecorderSource(private val recorder: PcmRecorder) : SampleSource {
        override val label: String get() = "${recorder.routedDevice?.productName} id=${recorder.routedDevice?.id}"

        override val silenced: Boolean get() = recorder.isSilenced

        override fun read(samples: ShortArray): Int = recorder.read(samples, 0, samples.size, blocking = false)

        override fun close(session: AudioSessionHandle) = session.closeRecorder(recorder)
    }

    /** Tests: [pcm] released at real time from the first read (then silence), at most one 20 ms frame per read. */
    private class PacedSource(private val pcm: ShortArray) : SampleSource {
        private var startedAt = 0L
        private var released = 0L

        override val label: String get() = "paced test audio"

        override fun read(samples: ShortArray): Int {
            val now = SystemClock.elapsedRealtime()
            if (startedAt == 0L) startedAt = now
            val due = (now - startedAt) * SAMPLE_RATE / 1000
            val count = (due - released).coerceIn(0, samples.size.toLong()).toInt()
            for (i in 0 until count) {
                val at = released + i
                samples[i] = if (at < pcm.size) pcm[at.toInt()] else 0
            }
            released += count
            return count
        }

        override fun close(session: AudioSessionHandle) = Unit
    }

    /** Hands out the PCM [stream] keeps from now on. */
    private class SdkSource(private val stream: SdkMicrophoneStream) : SampleSource {
        private var pending: ByteBuffer? = null

        init {
            stream.listen()
        }

        override val label: String get() = "glasses SDK PCM"

        override fun read(samples: ShortArray): Int {
            var count = 0
            while (count < samples.size) {
                val buffer = pending?.takeIf { it.remaining() >= 2 }
                    ?: stream.poll()?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }?.also { pending = it }
                    ?: break
                while (count < samples.size && buffer.remaining() >= 2) samples[count++] = buffer.short
            }
            return count
        }

        override fun close(session: AudioSessionHandle) = stream.close()
    }

    /**
     * A glasses SDK microphone opened ahead of the recording (at the beep), so a slow start
     * (MemoMind's recording link: 01/2F, RFCOMM connect, `52 01 00`) overlaps the beep and cue.
     * PCM is kept only from [listen], when the recording starts, so the cue is not recorded.
     */
    class SdkMicrophoneStream(private val microphone: VendorPcmMicrophone) : Closeable {
        internal val followUpGuardMs: Long get() = microphone.followUpGuardMs
        private val chunks = LinkedBlockingQueue<ByteArray>()
        private val closed = AtomicBoolean(false)

        @Volatile private var keeping = false

        /** Starts the glasses stream; returns once it runs, throws when it cannot. */
        @Volatile private var keepFrom = 0L

        suspend fun open() = microphone.open(MICROPHONE_OWNER) { pcm ->
            if (keeping && SystemClock.elapsedRealtime() >= keepFrom && chunks.size < MAX_QUEUED_CHUNKS) chunks.offer(pcm)
        }

        /**
         * Starts keeping audio. The glasses' stream arrives a few hundred ms late and has no echo
         * cancellation; their microphone opens after the cue, and any audio in the first the microphone's startDiscardMs is dropped.
         */
        internal fun listen() {
            chunks.clear()
            keepFrom = SystemClock.elapsedRealtime() + (cueTailOverrideMs() ?: microphone.startDiscardMs)
            keeping = true
        }

        internal fun poll(): ByteArray? = chunks.poll()

        override fun close() {
            if (closed.compareAndSet(false, true)) microphone.close(MICROPHONE_OWNER)
        }

        private companion object {
            /** About 20 s of 20 ms packets; older audio is dropped rather than growing without bound. */
            const val MAX_QUEUED_CHUNKS = 1_000
            /** Debug builds: `debug.cyanbridge.cue_tail_ms` overrides each microphone's own discard. */
            fun cueTailOverrideMs(): Long? {
                if (!com.fersaiyan.cyanbridge.BuildConfig.DEBUG) return null
                return runCatching {
                    Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.cue_tail_ms"))
                        .inputStream.bufferedReader().use { it.readText() }.trim().toLongOrNull()
                }.getOrNull()
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        /** Missing glasses-stream audio longer than this is fed to the endpoint as silence. */
        private const val SDK_GAP_AS_SILENCE_MS = 200L
        private const val HEADSET_FOLLOW_UP_GUARD_MS = 500L
        private const val TAG = "AudioQuestionRecorder"

        /** Under which question recording opens a [VendorPcmMicrophone]. */
        const val MICROPHONE_OWNER = "AudioQuestionRecorder"
        internal fun wavHeader(dataBytes: Int): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + dataBytes); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(SAMPLE_RATE); putInt(SAMPLE_RATE * 2)
            putShort(2); putShort(16); put("data".toByteArray()); putInt(dataBytes)
        }.array()
    }
}
