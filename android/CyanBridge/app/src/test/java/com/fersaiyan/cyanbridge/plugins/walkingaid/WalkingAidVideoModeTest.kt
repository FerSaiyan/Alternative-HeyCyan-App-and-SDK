package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.VisionFrame
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettings
import com.fersaiyan.cyanbridge.shared.prefs.store
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class WalkingAidVideoModeTest {
    @Test fun liveSourcesAreGatedToTheirOwnDeviceAndSupportedAndroidVersion() {
        DeviceClass.entries.forEach { device ->
            assertEquals(device == DeviceClass.HEY_CYAN, WalkingAidVideoMode.HEYCYAN_VIDEO.supports(device, 34))
            assertEquals(device == DeviceClass.META_RAYBAN, WalkingAidVideoMode.META_VIDEO.supports(device, 34))
            assertEquals(device == DeviceClass.EYEVUE, WalkingAidVideoMode.EYEVUE_VIDEO.supports(device, 34))
            assertEquals(device == DeviceClass.MENTRA_LIVE, WalkingAidVideoMode.MENTRA_VIDEO.supports(device, 34))
            assertEquals(device == DeviceClass.MOYOUNG_W620, WalkingAidVideoMode.MOYOUNG_VIDEO.supports(device, 34))
        }
        assertFalse(WalkingAidVideoMode.MENTRA_VIDEO.supports(DeviceClass.MENTRA_LIVE, 28))
        assertFalse(WalkingAidVideoMode.EYEVUE_VIDEO.supports(DeviceClass.EYEVUE, 28))
        assertFalse(WalkingAidVideoMode.MOYOUNG_VIDEO.supports(DeviceClass.MOYOUNG_W620, 28))
        assertTrue(WalkingAidVideoMode.EYEVUE_VIDEO.supports(DeviceClass.EYEVUE, 29))
    }

    @Test fun liveVideoIsTheDefaultWhereTheGlassesHaveItAndTheChoicePersists() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs.WalkingAid.store(context)
        context.getSharedPreferences("walking_aid_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        fun mode(device: DeviceClass, sdk: Int = 34) = WalkingAidSettings.videoMode(store, device, sdk)
        assertEquals(WalkingAidVideoMode.HEYCYAN_VIDEO, mode(DeviceClass.HEY_CYAN))
        assertEquals(WalkingAidVideoMode.META_VIDEO, mode(DeviceClass.META_RAYBAN))
        assertEquals(WalkingAidVideoMode.MOYOUNG_VIDEO, mode(DeviceClass.MOYOUNG_W620))
        assertEquals(WalkingAidVideoMode.PERIODIC_PHOTOS, mode(DeviceClass.UNKNOWN))
        assertEquals("Android too old for its video", WalkingAidVideoMode.PERIODIC_PHOTOS, mode(DeviceClass.EYEVUE, sdk = 28))
        WalkingAidPreferences.setVideoMode(context, WalkingAidVideoMode.PERIODIC_PHOTOS)
        assertEquals(WalkingAidVideoMode.PERIODIC_PHOTOS, mode(DeviceClass.HEY_CYAN))
        WalkingAidPreferences.setVideoMode(context, WalkingAidVideoMode.META_VIDEO)
        assertEquals("a choice made for other glasses", WalkingAidVideoMode.HEYCYAN_VIDEO, mode(DeviceClass.HEY_CYAN))
    }

    @Test fun slowDetectorGetsLatestFrameAndDroppedBitmapsAreReleased() {
        val queue = WalkingAidFrameQueue()
        val inFlight = VisionFrame(Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888), captureIndex = 1)
        val stale = VisionFrame(Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888), captureIndex = 2)
        val latest = VisionFrame(Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888), captureIndex = 3)
        queue.offer(inFlight)
        assertSame(inFlight, queue.frames.tryReceive().getOrThrow())
        queue.offer(stale)
        queue.offer(latest)
        assertTrue(stale.bitmap.isRecycled)
        assertFalse("In-flight inference must retain its bitmap", inFlight.bitmap.isRecycled)
        assertSame(latest, queue.frames.tryReceive().getOrThrow())
        inFlight.bitmap.recycle()
        latest.bitmap.recycle()
        val pending = VisionFrame(Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888))
        queue.offer(pending)
        queue.clear()
        assertTrue("Shutdown must release pending frames", pending.bitmap.isRecycled)
    }
}
