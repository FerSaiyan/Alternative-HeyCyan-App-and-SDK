package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GeminiLiveVisionPreferencesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    @After
    fun clearPreferences() {
        context.getSharedPreferences("gemini_live", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `default keeps only the initial image`() {
        assertEquals(0, GeminiLiveVisionPreferences.imageDelaySeconds(context))
        assertNull(GeminiLiveVisionPreferences.automaticRefreshIntervalMs(context))
    }

    @Test
    fun `supported cadence is persisted in milliseconds`() {
        assertEquals(2, GeminiLiveVisionPreferences.setImageDelaySeconds(context, 2))
        assertEquals(0L, GeminiLiveVisionPreferences.automaticRefreshIntervalMs(context))
    }

    @Test
    fun `legacy cadence migrates to every turn`() {
        assertEquals(2, GeminiLiveVisionPreferences.setImageDelaySeconds(context, 10))
        assertEquals(2, GeminiLiveVisionPreferences.imageDelaySeconds(context))
        assertEquals(0L, GeminiLiveVisionPreferences.automaticRefreshIntervalMs(context))
        assertEquals(2, GeminiLiveVisionPreferences.setImageDelaySeconds(context, 5))
        assertEquals(2, GeminiLiveVisionPreferences.imageDelaySeconds(context))
    }

    @Test
    fun `unsupported cadence falls back to only first`() {
        assertEquals(0, GeminiLiveVisionPreferences.setImageDelaySeconds(context, 7))
        assertEquals(0, GeminiLiveVisionPreferences.imageDelaySeconds(context))
    }

    @Test
    fun `continuous mode stores its interval and keeps the stream open`() {
        assertEquals(22, GeminiLiveVisionPreferences.setImageDelaySeconds(context, 22))
        assertEquals(2_000L, GeminiLiveVisionPreferences.continuousIntervalMs(context))
        assertTrue(GeminiLiveVisionPreferences.liveVideoEnabled(context))
        assertEquals(0L, GeminiLiveVisionPreferences.automaticRefreshIntervalMs(context))
    }

    @Test
    fun `every continuous interval from one to five seconds is supported`() {
        (1..5).forEach { interval ->
            val value = GeminiLiveVisionPreferences.continuousValue(interval)
            assertEquals(value, GeminiLiveVisionPreferences.setImageDelaySeconds(context, value))
            assertEquals(interval * 1_000L, GeminiLiveVisionPreferences.continuousIntervalMs(context))
        }
    }

    @Test
    fun `live video is not continuous`() {
        GeminiLiveVisionPreferences.setImageDelaySeconds(context, GeminiLiveVisionPreferences.LIVE_VIDEO)
        assertTrue(GeminiLiveVisionPreferences.liveVideoEnabled(context))
        assertNull(GeminiLiveVisionPreferences.continuousIntervalMs(context))
    }

    @Test
    fun `legacy fifteen second cadence still migrates to every turn, not continuous`() {
        assertEquals(2, GeminiLiveVisionPreferences.setImageDelaySeconds(context, 15))
        assertNull(GeminiLiveVisionPreferences.continuousIntervalMs(context))
        assertFalse(GeminiLiveVisionPreferences.liveVideoEnabled(context))
    }

    @Test
    fun `out of range continuous values fall back to only first`() {
        assertEquals(0, GeminiLiveVisionPreferences.setImageDelaySeconds(context, 26))
        assertEquals(0, GeminiLiveVisionPreferences.setImageDelaySeconds(context, 20))
        assertNull(GeminiLiveVisionPreferences.continuousIntervalMs(context))
    }
}
