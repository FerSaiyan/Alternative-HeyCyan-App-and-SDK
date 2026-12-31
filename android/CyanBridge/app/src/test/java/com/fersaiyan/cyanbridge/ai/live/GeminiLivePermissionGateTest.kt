package com.fersaiyan.cyanbridge.ai.live

import android.Manifest
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.DeviceProfile
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GeminiLivePermissionGateTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    /** The permissions asked for when Live starts from [screen], or from the glasses (null). */
    private fun asked(screen: ComponentActivity?): List<String> {
        GeminiLivePermissionGateActivity.launch(screen ?: app, language = "en", imagePrompt = "")
        val gate = Robolectric.buildActivity(GeminiLivePermissionGateActivity::class.java, shadowOf(app).nextStartedActivity).create().get()
        return shadowOf(gate).lastRequestedPermission?.requestedPermissions?.toList().orEmpty()
    }

    @Test
    fun `nearby Wi-Fi for the glasses' video is asked from an open screen, never when the glasses start Live`() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        DeviceProfileStore.saveLastSelected(app, DeviceProfile("00:11:22:33:44:55", "Test", DeviceClass.HEY_CYAN, DeviceClass.HEY_CYAN, false))
        val screen = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        assertEquals(listOf(Manifest.permission.NEARBY_WIFI_DEVICES), asked(screen))
        assertEquals(emptyList<String>(), asked(null))

        // MoYoung: only once live video is picked.
        val moyoung = DeviceClass.MOYOUNG_W620
        DeviceProfileStore.saveLastSelected(app, DeviceProfile("00:11:22:33:44:55", "Test", moyoung, moyoung, false))
        assertEquals(emptyList<String>(), asked(screen))
        GeminiLiveVisionPreferences.setImageDelaySeconds(app, GeminiLiveVisionPreferences.LIVE_VIDEO)
        assertEquals(listOf(Manifest.permission.NEARBY_WIFI_DEVICES), asked(screen))
    }
}
