package com.fersaiyan.cyanbridge.shared.voiceprofile

import com.fersaiyan.cyanbridge.ai.speaker.EnrollmentMicrophone
import com.fersaiyan.cyanbridge.ai.speaker.GlassesMicrophoneRequiredException
import com.fersaiyan.cyanbridge.ai.speaker.RecordedPhrase
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerMath
import com.fersaiyan.cyanbridge.ai.speaker.VoiceEnrollmentRecorderPort
import com.fersaiyan.cyanbridge.shared.audio.PcmEnergy
import com.fersaiyan.cyanbridge.shared.audio.QuestionEndpoint
import com.fersaiyan.cyanbridge.shared.platform.IosChatPlatform
import com.fersaiyan.cyanbridge.shared.platform.IosRecordingGuard
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionPortBluetoothA2DP
import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import platform.AVFAudio.AVAudioSessionPortBluetoothLE
import platform.AVFAudio.AVAudioSessionPortBuiltInMic
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionPortHeadsetMic
import platform.AVFAudio.AVAudioSessionPortUSBAudio
import platform.AVFAudio.availableInputs
import platform.AVFAudio.currentRoute
import kotlin.time.TimeSource

/**
 * Records one enrollment phrase into memory (Android: VoiceEnrollmentRecorder) through the glasses microphone a question
 * uses ([IosChatPlatform.configureRecordingSession], as IosVoiceQuestion): the glasses' Bluetooth (HFP) microphone.
 * Never the iPhone's: when the session would record with it, or the HFP input does not become the route's input
 * within 2.5 s, the take throws [GlassesMicrophoneRequiredException] and the screen asks to connect the glasses. The
 * channel is what the score depends on (host 2026-12-11: HFP questions scored 0.56-0.64 against an iPhone-microphone
 * template and 0.72-0.79 against an HFP one). 16 kHz mono PCM16 through [IosPcm16Capture], and the question
 * endpoint's voiced threshold. Returns null when no speech starts within [onsetTimeoutMs]; a phrase ends after
 * [silenceMs] of silence or at [maxMs].
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosVoiceEnrollmentRecorder(
    private val onsetTimeoutMs: Long = 6_000,
    private val silenceMs: Long = 1_000,
    private val maxMs: Long = 8_000,
) : VoiceEnrollmentRecorderPort {
    /**
     * A hint before the take (the take itself reports the input it used): a Bluetooth HFP input is offered, or the
     * route plays to a Bluetooth headset (the glasses), so the question session would pick the glasses' microphone.
     */
    override fun microphone(): EnrollmentMicrophone {
        val session = AVAudioSession.sharedInstance()
        val hfpInput = session.availableInputs?.filterIsInstance<AVAudioSessionPortDescription>()
            ?.any { it.portType == AVAudioSessionPortBluetoothHFP } == true
        val bluetoothOutput = session.currentRoute.outputs.filterIsInstance<AVAudioSessionPortDescription>()
            .any { it.portType == AVAudioSessionPortBluetoothHFP || it.portType == AVAudioSessionPortBluetoothA2DP || it.portType == AVAudioSessionPortBluetoothLE }
        return if (hfpInput || bluetoothOutput) EnrollmentMicrophone.GLASSES else EnrollmentMicrophone.PHONE
    }

    override suspend fun record(onLevel: (Float) -> Unit): RecordedPhrase? {
        check(IosChatPlatform.requestMicrophonePermission()) { "Microphone access is off" }
        // The question's session: Play-and-record preferring the glasses' HFP microphone. Without it, no take.
        val source = IosChatPlatform.configureRecordingSession()
        try {
            if (!IosChatPlatform.isGlassesMicrophoneLabel(source) || !IosChatPlatform.awaitBluetoothInput()) {
                throw GlassesMicrophoneRequiredException()
            }
            // The HFP link is silent for its first moments after the switch (Android: the question's 500 ms settle).
            delay(HFP_SETTLE_MS)
        } catch (notRecording: Throwable) {
            IosRecordingGuard.releaseAudio()
            throw notRecording
        }

        val capture = IosPcm16Capture(maxSamples = (SpeakerMath.SAMPLE_RATE * maxMs / 1000).toInt() + SpeakerMath.FRAME_SAMPLES)
        val chunks = Channel<ShortArray>(Channel.UNLIMITED)
        val engine = AVAudioEngine()
        val input = engine.inputNode
        val format = input.outputFormatForBus(0u)
        // Without an input route the format is 0 Hz / 0 channels and installTap throws (IosVoiceQuestion.capture).
        if (format.sampleRate <= 0.0 || format.channelCount == 0u) {
            IosRecordingGuard.releaseAudio()
            error("No microphone input")
        }
        input.installTapOnBus(0u, bufferSize = 1024u, format = format) { buffer, _ ->
            if (buffer != null) chunks.trySend(capture.append(buffer))
        }
        engine.prepare()
        if (!engine.startAndReturnError(null)) {
            input.removeTapOnBus(0u)
            IosRecordingGuard.releaseAudio()
            error("Could not start the microphone")
        }
        val route = routeName()
        if (EnrollmentMicrophone.of(route) == EnrollmentMicrophone.PHONE) {
            // iOS moved the input back to the iPhone (the glasses' link dropped): not a glasses take.
            engine.stop()
            input.removeTapOnBus(0u)
            chunks.close()
            IosRecordingGuard.releaseAudio()
            throw GlassesMicrophoneRequiredException()
        }
        try {
            val endpoint = QuestionEndpoint(onsetTimeoutMs = onsetTimeoutMs, silenceMs = silenceMs, resourceLimitMs = maxMs)
            val started = TimeSource.Monotonic.markNow()
            val frame = ShortArray(SpeakerMath.FRAME_SAMPLES)
            var pending = ShortArray(0)
            while (true) {
                val chunk = withTimeoutOrNull(1_000) { chunks.receive() }
                    ?: error("Microphone capture stalled")
                pending += chunk
                var offset = 0
                while (pending.size - offset >= frame.size) {
                    pending.copyInto(frame, 0, offset, offset + frame.size)
                    offset += frame.size
                    val rms = PcmEnergy.rms(frame)
                    onLevel((rms / 4_000.0).toFloat().coerceIn(0f, 1f))
                    val elapsed = started.elapsedNow().inWholeMilliseconds
                    val frameMs = frame.size * 1000L / SpeakerMath.SAMPLE_RATE
                    when (endpoint.advance(rms >= SpeakerMath.VOICED_RMS, frameMs, elapsed)) {
                        QuestionEndpoint.Decision.CONTINUE -> Unit
                        QuestionEndpoint.Decision.NO_SPEECH -> return null
                        // For an enrollment phrase the limit just ends the take; quality checks follow.
                        QuestionEndpoint.Decision.LIMIT_REACHED,
                        QuestionEndpoint.Decision.COMPLETE -> return RecordedPhrase(capture.snapshot(), route)
                    }
                }
                pending = pending.copyOfRange(offset, pending.size)
            }
        } finally {
            onLevel(0f)
            engine.stop()
            input.removeTapOnBus(0u)
            chunks.close()
            IosRecordingGuard.releaseAudio()
        }
    }

    private fun routeName(): String {
        val port = AVAudioSession.sharedInstance().currentRoute.inputs
            .filterIsInstance<AVAudioSessionPortDescription>().firstOrNull()?.portType
        return when (port) {
            null -> "unknown"
            AVAudioSessionPortBuiltInMic -> "phone_mic"
            AVAudioSessionPortBluetoothHFP -> "bluetooth_hfp"
            AVAudioSessionPortHeadsetMic, AVAudioSessionPortUSBAudio -> "wired_headset"
            else -> port
        }
    }

    private companion object {
        const val HFP_SETTLE_MS = 500L
    }
}
