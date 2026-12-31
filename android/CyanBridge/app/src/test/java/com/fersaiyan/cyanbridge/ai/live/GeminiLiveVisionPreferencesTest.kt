package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.DeviceProfile
import org.junit.After
import org.junit.Assert.assertEquals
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
        context.getSharedPreferences("device_profile", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `default is a refreshing mode, never only the first image`() {
        val mode = GeminiLiveVisionPreferences.imageDelaySeconds(context)
        assertEquals(true, mode in GeminiLiveVisionPreferences.delayOptionsSeconds)
        assertEquals(0L, GeminiLiveVisionPreferences.automaticRefreshIntervalMs(context))
    }

    @Test
    fun `MoYoung glasses get live video only when picked`() {
        val moyoung = DeviceClass.MOYOUNG_W620
        DeviceProfileStore.saveLastSelected(context, DeviceProfile("00:11:22:33:44:55", "Test", moyoung, moyoung, false))
        assertEquals(2, GeminiLiveVisionPreferences.imageDelaySeconds(context))
        GeminiLiveVisionPreferences.setImageDelaySeconds(context, 3)
        assertEquals(3, GeminiLiveVisionPreferences.imageDelaySeconds(context))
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
    fun `unsupported cadence and the retired only-first value fall back to live video`() {
        assertEquals(3, GeminiLiveVisionPreferences.setImageDelaySeconds(context, 7))
        assertEquals(3, GeminiLiveVisionPreferences.setImageDelaySeconds(context, 0))
    }
}
