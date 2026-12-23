package com.fersaiyan.cyanbridge.plugins

import android.Manifest
import com.fersaiyan.cyanbridge.plugins.NativePluginPermissions.Need
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePluginPermissionsTest {
    @Test fun walkingAidAsksForWifiOnlyForGlassesVideo() {
        assertFalse(Need.NEARBY_WIFI in NativePluginPermissions.needs(NativePluginIds.WALKING_AID, glassesVideo = false))
        assertTrue(Need.NEARBY_WIFI in NativePluginPermissions.needs(NativePluginIds.WALKING_AID, glassesVideo = true))
        assertFalse(Need.MICROPHONE in NativePluginPermissions.needs(NativePluginIds.WALKING_AID, glassesVideo = true))
    }

    @Test fun everyPluginThatNotifiesAsksForNotifications() {
        for (id in listOf(
            NativePluginIds.WALKING_AID, NativePluginIds.AUTO_AUDIO, NativePluginIds.LIVE_CAPTION_RELAY,
            NativePluginIds.HANDS_FREE_TRANSLATOR, NativePluginIds.MEETING_SPARK_NOTES, NativePluginIds.ERRAND_BRAIN,
            NativePluginIds.VISUAL_DIARY,
        )) assertTrue(id, Need.NOTIFICATIONS in NativePluginPermissions.needs(id))
    }

    @Test fun permissionsFollowTheAndroidVersion() {
        assertEquals(emptyList<String>(), NativePluginPermissions.androidPermissions(Need.NOTIFICATIONS, sdk = 32))
        assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), NativePluginPermissions.androidPermissions(Need.NEARBY_WIFI, sdk = 32))
        assertEquals(listOf(Manifest.permission.NEARBY_WIFI_DEVICES), NativePluginPermissions.androidPermissions(Need.NEARBY_WIFI, sdk = 33))
        assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), NativePluginPermissions.androidPermissions(Need.BLUETOOTH, sdk = 30))
    }
}
