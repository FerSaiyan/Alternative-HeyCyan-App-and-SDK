package com.fersaiyan.cyanbridge.ui.chat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.audio.AudioSessionCoordinator
import com.fersaiyan.cyanbridge.audio.AudioSessionHandle
import com.fersaiyan.cyanbridge.audio.PcmRecorder
import com.fersaiyan.cyanbridge.shared.audio.AudioRoutePreference
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionRequest
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatVoiceRecorder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/** Records a 16 kHz mono WAV voice note for the next chat message through the app's audio session. */
internal class ChatVoiceNoteRecorder(private val context: Context) : ChatVoiceRecorder {
    private var audioRecorder: PcmRecorder? = null
    private var audioSession: AudioSessionHandle? = null
    private var worker: Thread? = null
    /** Completed when the capture thread has closed the file and written the WAV header. */
    private var captured: CompletableDeferred<Unit>? = null
    private var filePath: String? = null

    /** The running capture's flag; each capture has its own, so a new one can start while the last one finishes. */
    private var recording: AtomicBoolean? = null

    override fun hasPermission() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override suspend fun start(): Boolean {
        val outFile = File(chatAttachmentDir(context), "voice_${System.currentTimeMillis()}.wav")
        filePath = outFile.absolutePath
        return try {
            // A voice note is a one-shot capture: Live and voice plugins pause while it records.
            val session = AudioSessionCoordinator.tryOpen(
                context,
                AudioSessionRequest.VoiceCapture("ChatThreadActivity", route = AudioRoutePreference.SYSTEM_DEFAULT),
            ) ?: throw IllegalStateException("Microphone is in use")
            audioSession = session
            val recorder = session.openRecorder(
                source = MediaRecorder.AudioSource.MIC,
                sampleRateHz = SAMPLE_RATE_HZ,
                bufferBytes = { it.coerceAtLeast(SAMPLE_RATE_HZ) },
            )
            audioRecorder = recorder
            val running = AtomicBoolean(true)
            recording = running
            val done = CompletableDeferred<Unit>()
            captured = done
            worker = Thread {
                try {
                    capture(recorder, outFile, running)
                } finally {
                    done.complete(Unit)
                }
            }.apply {
                name = "liteRt-audio-recorder"
                isDaemon = true
                start()
            }
            true
        } catch (_: Throwable) {
            audioRecorder = null
            audioSession?.close()
            audioSession = null
            worker = null
            captured = null
            recording = null
            filePath = null
            false
        }
    }

    private fun capture(recorder: PcmRecorder, outFile: File, running: AtomicBoolean) {
        var pcmBytesWritten = 0L
        val ioBuffer = ByteArray(recorder.minBufferBytes.coerceAtLeast(2048))
        runCatching {
            FileOutputStream(outFile).use { output ->
                output.write(ByteArray(WAV_HEADER_BYTES))
                recorder.start()
                while (running.get()) {
                    val read = recorder.read(ioBuffer, 0, ioBuffer.size)
                    if (read > 0) {
                        output.write(ioBuffer, 0, read)
                        pcmBytesWritten += read.toLong()
                    } else if (read == AudioRecord.ERROR_BAD_VALUE || read == AudioRecord.ERROR_INVALID_OPERATION) {
                        throw IllegalStateException("Audio read failed: $read")
                    }
                }
            }
        }.onFailure {
            runCatching { outFile.delete() }
        }
        recorder.close()
        if (outFile.exists() && pcmBytesWritten > 0L) {
            runCatching { writeWavHeader(outFile, pcmBytesWritten) }
                .onFailure { runCatching { outFile.delete() } }
        }
    }

    /**
     * Called on Main (the chat screen's send and record buttons): waits for the capture thread to finish the file by
     * suspending, never by blocking (2.6.0 ANR: Thread.join here). The file is complete before it is returned.
     */
    override suspend fun stop(keep: Boolean): String? {
        val recorder = audioRecorder
        audioRecorder = null
        worker = null
        val done = captured
        captured = null
        val path = filePath
        filePath = null
        // Taken before suspending: a new recording started meanwhile keeps its own session.
        val session = audioSession
        audioSession = null
        recording?.set(false)
        recording = null
        if (done != null) withTimeoutOrNull(STOP_WAIT_MS) { done.await() }
        recorder?.close()
        session?.close()

        val audioFile = path?.let(::File) ?: return null
        if (keep && audioFile.exists() && audioFile.length() > WAV_HEADER_BYTES) return path
        runCatching { audioFile.delete() }
        return null
    }

    /** A capture as [start] leaves it, without a microphone (tests). */
    internal fun attachCaptureForTest(path: String, done: CompletableDeferred<Unit>) {
        filePath = path
        captured = done
        recording = AtomicBoolean(true)
    }

    override fun release() {
        recording?.set(false)
        recording = null
        audioRecorder?.close()
        audioRecorder = null
        audioSession?.close()
        audioSession = null
        worker = null
        captured = null
        filePath = null
    }

    private fun writeWavHeader(file: File, pcmDataBytes: Long) {
        val channelCount = 1
        val bitsPerSample = 16
        val safeDataBytes = pcmDataBytes.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val riffChunkSize = (36L + safeDataBytes).coerceIn(36L, Int.MAX_VALUE.toLong()).toInt()
        val header = ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(riffChunkSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channelCount.toShort())
            putInt(SAMPLE_RATE_HZ)
            putInt(SAMPLE_RATE_HZ * channelCount * bitsPerSample / 8)
            putShort((channelCount * bitsPerSample / 8).toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(safeDataBytes)
        }
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0)
            raf.write(header.array())
        }
    }

    private companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val WAV_HEADER_BYTES = 44
        /** How long [stop] waits for the capture thread (it ends within one read, ~0.1 s, normally). */
        const val STOP_WAIT_MS = 1_200L
    }
}

/** Cache folder for chat attachments (picked images and voice notes). */
internal fun chatAttachmentDir(context: Context): File =
    File(context.cacheDir, "chat_attachments").apply { if (!exists()) mkdirs() }
