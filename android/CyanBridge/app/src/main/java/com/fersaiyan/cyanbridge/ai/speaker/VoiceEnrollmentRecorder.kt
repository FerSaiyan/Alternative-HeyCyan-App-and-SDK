package com.fersaiyan.cyanbridge.ai.speaker

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.ai.image.AudioQuestionRecorder
import com.fersaiyan.cyanbridge.ai.questions.QuestionMicrophone
import com.fersaiyan.cyanbridge.audio.AudioSessionCoordinator
import com.fersaiyan.cyanbridge.audio.AudioSessionHandle
import com.fersaiyan.cyanbridge.audio.VendorPcmMicrophone
import com.fersaiyan.cyanbridge.shared.audio.AudioRouteCandidate
import com.fersaiyan.cyanbridge.shared.audio.AudioRoutePolicy
import com.fersaiyan.cyanbridge.shared.audio.AudioRoutePreference
import com.fersaiyan.cyanbridge.shared.audio.AudioRouteSelection
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionRequest
import com.fersaiyan.cyanbridge.shared.audio.PcmEnergy
import com.fersaiyan.cyanbridge.shared.audio.QuestionEndpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext

/**
 * Records one enrollment phrase into memory, through the microphone a question would use now (QuestionMicrophone):
 * the glasses' own audio stream (Mentra Live, MemoMind, EyeVue), else their Bluetooth headset (HFP/SCO) microphone,
 * else, with no glasses microphone connected, the phone's microphone as before. The channel is what the score
 * depends on (host 2026-12-11: the owner's HFP questions scored 0.56-0.64, 0.25 in noise, against a phone-microphone
 * template, and 0.72-0.79, 0.51 in noise, against one recorded over HFP). Same source, rate and voiced threshold as
 * AudioQuestionRecorder; capture runs as a one-shot voice session of the app's audio coordinator.
 */
class VoiceEnrollmentRecorder(context: Context) {
    private val appContext = context.applicationContext

    private sealed interface Input {
        /** The glasses' SDK microphone stream (the question route [AudioRoutePreference.DEVICE_SDK]). */
        class GlassesStream(val microphone: VendorPcmMicrophone) : Input

        /** The glasses' Bluetooth headset microphone, chosen by [name] as a question chooses it. */
        class GlassesHeadset(val route: AudioRoutePreference, val name: String?) : Input

        data object Phone : Input
    }

    /** The microphone the next take records with: the glasses' when connected, else the phone's. */
    fun microphone(): EnrollmentMicrophone = if (plan() is Input.Phone) EnrollmentMicrophone.PHONE else EnrollmentMicrophone.GLASSES

    /** What a question would record from now (QuestionMicrophone.record: AudioRoutePolicy.forQuestion). */
    private fun plan(skipStream: Boolean = false): Input {
        val profile = QuestionMicrophone.questionAudioProfile(appContext)
        val stream = if (skipStream) {
            null
        } else {
            runCatching { VendorPcmMicrophone.forSelectedGlasses(appContext) }.getOrNull()
                ?.takeIf { it.sampleRateHz == SpeakerMath.SAMPLE_RATE }
        }
        val route = AudioRoutePolicy.forQuestion(profile, sdkStreamAvailable = stream != null)
        if (route == AudioRoutePreference.DEVICE_SDK) return stream?.let(Input::GlassesStream) ?: Input.Phone
        val name = QuestionMicrophone.selectedGlassesHeadsetName(appContext)
        return if (glassesHeadsetOffered(name)) Input.GlassesHeadset(route, name) else Input.Phone
    }

    /** A Bluetooth headset a question would pick ([AudioRoutePolicy.select] with the glasses' name) is connected. */
    private fun glassesHeadsetOffered(name: String?): Boolean {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val candidates = audioManager.availableCommunicationDevices
                    .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                    .map { AudioRouteCandidate(it.id, it.productName?.toString().orEmpty(), AudioRouteCandidate.Type.BLUETOOTH_SCO) }
                AudioRoutePolicy.select(candidates, name, requireUnambiguous = true) is AudioRouteSelection.Selected
            } else {
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            }
        }.getOrDefault(false)
    }

    /**
     * Returns null when no speech starts within [onsetTimeoutMs]. A phrase ends after
     * [silenceMs] of silence or at [maxMs]. [onLevel] receives a 0..1 loudness for the UI.
     * [preferredInput] applies to the phone microphone only.
     */
    // The enrollment screen requests RECORD_AUDIO first.
    suspend fun record(
        onsetTimeoutMs: Long = 6_000,
        silenceMs: Long = 1_000,
        maxMs: Long = 8_000,
        preferredInput: AudioDeviceInfo? = null,
        onLevel: (Float) -> Unit = {},
    ): RecordedPhrase? = withContext(Dispatchers.IO) {
        val endpoint = { QuestionEndpoint(onsetTimeoutMs = onsetTimeoutMs, silenceMs = silenceMs, resourceLimitMs = maxMs) }
        try {
            var input = plan()
            if (input is Input.GlassesStream) {
                recordStream(input.microphone, endpoint(), maxMs, onLevel)?.let { return@withContext it.phrase }
                // The stream did not start: the question's fallback route (MemoMind, EyeVue: HFP), else the phone.
                input = plan(skipStream = true)
            }
            if (input is Input.GlassesHeadset) {
                recordHeadset(input, endpoint(), maxMs, onLevel)?.let { return@withContext it.phrase }
            }
            recordPhone(preferredInput, endpoint(), maxMs, onLevel).phrase
        } finally {
            onLevel(0f)
        }
    }

    /** A finished take; [phrase] is null when nobody spoke. */
    private class Take(val phrase: RecordedPhrase?)

    private fun openSession(route: AudioRoutePreference): AudioSessionHandle =
        // A phrase is a one-shot capture: Live and voice plugins pause while it records.
        AudioSessionCoordinator.tryOpen(appContext, AudioSessionRequest.VoiceCapture(TAG, route = route))
            ?: throw IllegalStateException("Microphone is in use")

    private suspend fun recordPhone(preferredInput: AudioDeviceInfo?, endpoint: QuestionEndpoint, maxMs: Long, onLevel: (Float) -> Unit): Take {
        val session = openSession(AudioRoutePreference.SYSTEM_DEFAULT)
        try {
            val recorder = session.openRecorder(
                source = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRateHz = SpeakerMath.SAMPLE_RATE,
                bufferBytes = { maxOf(it * 2, 2560) },
                preferredDevice = preferredInput,
            )
            recorder.startOrThrow()
            val pcm = capture(endpoint, maxMs, onLevel) { frame -> recorder.read(frame, 0, frame.size, blocking = false) }
            return Take(pcm?.let { RecordedPhrase(it, routeName(recorder.routedDevice)) })
        } finally {
            session.close()
        }
    }

    /** The glasses' headset microphone, joined like a question's; null when it could not be selected. */
    private suspend fun recordHeadset(input: Input.GlassesHeadset, endpoint: QuestionEndpoint, maxMs: Long, onLevel: (Float) -> Unit): Take? {
        val session = openSession(input.route)
        try {
            val joined = session.connectRoute(QuestionMicrophone.ROUTE_WAIT, preferredDeviceName = input.name, requireUnambiguous = true)
            if (!joined.bluetoothActive || joined.ambiguous) {
                Log.w(TAG, "Glasses microphone not selected (ambiguous=${joined.ambiguous}); recording with the phone microphone")
                return null
            }
            val recorder = session.openRecorder(
                source = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRateHz = SpeakerMath.SAMPLE_RATE,
                bufferBytes = { maxOf(it * 2, 2560) },
                preferredDevice = joined.inputDevice,
                requirePreferredDevice = joined.inputDevice != null,
            )
            recorder.startOrThrow()
            Log.i(TAG, "Enrollment take on the glasses headset microphone")
            val pcm = capture(endpoint, maxMs, onLevel) { frame -> recorder.read(frame, 0, frame.size, blocking = false) }
            return Take(pcm?.let { RecordedPhrase(it, routeName(recorder.routedDevice)) })
        } finally {
            session.close()
        }
    }

    /** The glasses' own microphone stream; null when it did not start. */
    private suspend fun recordStream(microphone: VendorPcmMicrophone, endpoint: QuestionEndpoint, maxMs: Long, onLevel: (Float) -> Unit): Take? {
        val session = openSession(AudioRoutePreference.DEVICE_SDK)
        val stream = AudioQuestionRecorder.SdkMicrophoneStream(microphone)
        try {
            try {
                withTimeout(QuestionMicrophone.SDK_STREAM_START_TIMEOUT_MS) { stream.open() }
            } catch (cancelled: CancellationException) {
                coroutineContext.ensureActive()
                Log.w(TAG, "Glasses microphone stream did not start in time")
                return null
            } catch (error: Exception) {
                Log.w(TAG, "Glasses microphone stream failed: ${error.javaClass.simpleName}")
                return null
            }
            stream.listen()
            Log.i(TAG, "Enrollment take on the glasses microphone stream")
            var pending: ByteBuffer? = null
            val pcm = capture(endpoint, maxMs, onLevel) { frame ->
                var count = 0
                while (count < frame.size) {
                    val buffer = pending?.takeIf { it.remaining() >= 2 }
                        ?: stream.poll()?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }?.also { pending = it }
                        ?: break
                    while (count < frame.size && buffer.remaining() >= 2) frame[count++] = buffer.short
                }
                count
            }
            return Take(pcm?.let { RecordedPhrase(it, ROUTE_GLASSES_STREAM) })
        } finally {
            stream.close()
            session.close()
        }
    }

    /** Reads 20 ms frames from [read] (non-blocking, 0 = nothing yet) until the endpoint; null when nobody spoke. */
    private suspend fun capture(endpoint: QuestionEndpoint, maxMs: Long, onLevel: (Float) -> Unit, read: (ShortArray) -> Int): ShortArray? {
        val rate = SpeakerMath.SAMPLE_RATE
        val out = ShortArray((rate * maxMs / 1000).toInt() + SpeakerMath.FRAME_SAMPLES)
        var written = 0
        val frame = ShortArray(SpeakerMath.FRAME_SAMPLES)
        val start = SystemClock.elapsedRealtime()
        while (true) {
            coroutineContext.ensureActive()
            val count = read(frame)
            check(count >= 0) { "Microphone read failed ($count)" }
            val elapsed = SystemClock.elapsedRealtime() - start
            if (count == 0) {
                check(elapsed < maxMs + 2_000) { "Microphone capture stalled" }
                delay(10)
                continue
            }
            val n = count.coerceAtMost(out.size - written)
            frame.copyInto(out, written, 0, n)
            written += n
            val rms = PcmEnergy.rms(frame, 0, count)
            onLevel((rms / 4_000.0).toFloat().coerceIn(0f, 1f))
            when (endpoint.advance(rms >= SpeakerMath.VOICED_RMS, (count * 1000L / rate).coerceAtLeast(1), elapsed)) {
                QuestionEndpoint.Decision.CONTINUE -> if (written >= out.size) return out.copyOf(written)
                QuestionEndpoint.Decision.NO_SPEECH -> return null
                // For an enrollment phrase the limit just ends the take; quality checks follow.
                QuestionEndpoint.Decision.LIMIT_REACHED,
                QuestionEndpoint.Decision.COMPLETE -> return out.copyOf(written)
            }
        }
    }

    private companion object {
        const val TAG = "VoiceEnrollment"

        /** EnrollmentMicrophone.of reads it as the glasses' microphone. */
        const val ROUTE_GLASSES_STREAM = "glasses_sdk"
    }

    private fun routeName(device: AudioDeviceInfo?): String = when (device?.type) {
        null -> "unknown"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "phone_mic"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth_sco"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "ble_headset"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET -> "wired_headset"
        else -> "type_${device.type}"
    }
}
