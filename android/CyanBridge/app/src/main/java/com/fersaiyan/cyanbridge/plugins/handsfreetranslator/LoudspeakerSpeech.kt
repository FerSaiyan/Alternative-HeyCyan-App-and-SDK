package com.fersaiyan.cyanbridge.plugins.handsfreetranslator

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.fersaiyan.cyanbridge.audio.AudioSessionCoordinator
import com.fersaiyan.cyanbridge.shared.audio.AudioFocusMode
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Speech for the person in front of the wearer: the two-way translator's output on the phone's own loudspeaker, even
 * while the glasses or earbuds are the Bluetooth communication device (the wearer hears the other direction there).
 * The text is synthesized to a file, then played with an [AudioTrack] whose preferred device is the built-in speaker,
 * inside a [AudioSessionRequest.Playback] session (transient focus).
 */
internal class LoudspeakerSpeech(context: Context) {
    private val app = context.applicationContext
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val ready = CompletableDeferred<Boolean>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val tts = TextToSpeech(app) { status -> ready.complete(status == TextToSpeech.SUCCESS) }.also { engine ->
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) { utteranceId?.let { pending.remove(it)?.complete(true) } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { utteranceId?.let { pending.remove(it)?.complete(false) } }
            override fun onError(utteranceId: String?, errorCode: Int) { utteranceId?.let { pending.remove(it)?.complete(false) } }
        })
    }

    /** The playback length in ms once [text] is synthesized, before it plays; see [speak]. */
    class Utterance(val pcm: ShortArray, val sampleRate: Int) {
        val durationMs: Long get() = pcm.size * 1000L / sampleRate.coerceAtLeast(1)
    }

    /** Synthesizes [text] in [locale]; null when the engine or the voice is not available. */
    suspend fun synthesize(text: String, locale: Locale): Utterance? {
        if (withTimeoutOrNull(5_000) { ready.await() } != true) return null
        val file = File(app.cacheDir, "loudspeaker-tts-${System.nanoTime()}.wav")
        return try {
            val id = "loudspeaker_${System.nanoTime()}"
            val done = CompletableDeferred<Boolean>().also { pending[id] = it }
            val queued = withContext(Dispatchers.Main) {
                val language = tts.setLanguage(locale)
                if (language == TextToSpeech.LANG_MISSING_DATA || language == TextToSpeech.LANG_NOT_SUPPORTED) {
                    Log.w(TAG, "No TTS voice for ${locale.toLanguageTag()}")
                    false
                } else {
                    tts.synthesizeToFile(text, Bundle(), file, id) == TextToSpeech.SUCCESS
                }
            }
            if (!queued || withTimeoutOrNull(SYNTH_TIMEOUT_MS) { done.await() } != true) {
                pending.remove(id)
                return null
            }
            withContext(Dispatchers.IO) { readWav(file) }
        } finally {
            file.delete()
        }
    }

    /** Plays [utterance] on the built-in speaker; returns false when it could not. */
    suspend fun speak(utterance: Utterance): Boolean = withContext(Dispatchers.IO) {
        val speaker = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val session = AudioSessionCoordinator.tryOpen(app, AudioSessionRequest.Playback(TAG, focus = AudioFocusMode.TRANSIENT))
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(utterance.sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(utterance.pcm.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            val routed = speaker != null && track.setPreferredDevice(speaker)
            Log.i(TAG, "Loudspeaker translation ms=${utterance.durationMs} speakerRouted=$routed")
            if (track.write(utterance.pcm, 0, utterance.pcm.size) <= 0) return@withContext false
            track.play()
            delay(utterance.durationMs + PLAYBACK_TAIL_MS)
            true
        } catch (error: Exception) {
            Log.w(TAG, "Loudspeaker playback failed: ${error.javaClass.simpleName}")
            false
        } finally {
            runCatching { track.stop() }
            track.release()
            session?.close()
        }
    }

    fun shutdown() {
        runCatching { tts.stop() }
        runCatching { tts.shutdown() }
    }

    /** A TTS engine's WAV: RIFF chunks, PCM16; stereo is mixed to mono. */
    private fun readWav(file: File): Utterance? {
        val bytes = file.takeIf { it.isFile }?.readBytes() ?: return null
        if (bytes.size < 44) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var sampleRate = 0
        var channels = 1
        var bits = 16
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = buffer.getInt(offset + 4)
            val body = offset + 8
            if (id == "fmt ") {
                channels = buffer.getShort(body + 2).toInt()
                sampleRate = buffer.getInt(body + 4)
                bits = buffer.getShort(body + 14).toInt()
            } else if (id == "data") {
                if (bits != 16 || sampleRate <= 0) return null
                val end = minOf(bytes.size, body + if (size > 0) size else bytes.size - body)
                val frames = (end - body) / (2 * channels.coerceAtLeast(1))
                val pcm = ShortArray(frames) { i ->
                    var sum = 0
                    for (c in 0 until channels) sum += buffer.getShort(body + (i * channels + c) * 2)
                    (sum / channels.coerceAtLeast(1)).toShort()
                }
                return Utterance(pcm, sampleRate)
            }
            offset = body + size + (size and 1)
        }
        return null
    }

    private companion object {
        const val TAG = "LoudspeakerSpeech"
        const val SYNTH_TIMEOUT_MS = 15_000L
        const val PLAYBACK_TAIL_MS = 150L
    }
}
