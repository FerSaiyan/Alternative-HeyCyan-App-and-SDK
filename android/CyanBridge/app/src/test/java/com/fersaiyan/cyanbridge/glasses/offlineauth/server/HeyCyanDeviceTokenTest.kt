package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

 



@RunWith(RobolectricTestRunner::class)
class HeyCyanDeviceTokenTest {

    @Before
    fun clear() = AppPrefs.DeviceProfile.serverAuthDeviceToken.set("")

    @Test
    fun mintsA32HexTokenOnceAndReusesIt() {
        val first = HeyCyanServerAuthConfigProvider.deviceToken()
        assertEquals("32 hex chars", 32, first.length)
        assertTrue("lowercase hex", first.matches(Regex("[0-9a-f]{32}")))
         
        assertEquals(first, AppPrefs.DeviceProfile.serverAuthDeviceToken.get())
        assertEquals(first, HeyCyanServerAuthConfigProvider.deviceToken())
    }

    @Test
    fun aDefaultBuildStaysInertAndMintsNothing() {
         
        val config = HeyCyanServerAuthConfigProvider.fromBuildConfig()
        assertTrue(config.baseUrl.isBlank() && config.appId.isBlank())
        assertTrue("no server path", !config.isProvisioned)
        assertEquals("no pref written in a default build", "", AppPrefs.DeviceProfile.serverAuthDeviceToken.get())
    }
}
