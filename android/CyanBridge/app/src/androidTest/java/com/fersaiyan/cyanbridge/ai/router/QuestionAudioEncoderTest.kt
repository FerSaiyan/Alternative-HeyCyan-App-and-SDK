package com.fersaiyan.cyanbridge.ai.router

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The relay upload's AAC re-encode runs on the device's MediaCodec, so it is checked on a device. */
@RunWith(AndroidJUnit4::class)
class QuestionAudioEncoderTest {
    private val dir = ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir

    @Test
    fun recordedQuestionWavBecomesASmallM4a() {
        val wav = File(dir, "encoder-test.wav").apply { writeBytes(wav16kMono(seconds = 3)) }
        try {
            val m4a = QuestionAudioEncoder.toM4a(wav)
            assertNotNull(m4a)
            assertEquals("ftyp", String(m4a!!, 4, 4, Charsets.US_ASCII))
            assertTrue("M4A ${m4a.size} B should be far below WAV ${wav.length()} B", m4a.size * 4 < wav.length())
        } finally {
            wav.delete()
        }
    }

    @Test
    fun notAWavFallsBackToTheOriginal() {
        val other = File(dir, "encoder-test.bin").apply { writeBytes(ByteArray(2_000) { 7 }) }
        try {
            assertNull(QuestionAudioEncoder.toM4a(other))
        } finally {
            other.delete()
        }
    }

    private fun wav16kMono(seconds: Int): ByteArray {
        val rate = 16_000
        val samples = rate * seconds
        val buffer = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(samples * 2)
        for (i in 0 until samples) buffer.putShort((8_000 * sin(2 * PI * 440 * i / rate)).toInt().toShort())
        return buffer.array()
    }
}
