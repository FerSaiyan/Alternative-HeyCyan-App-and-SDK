package com.fersaiyan.cyanbridge.analytics

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager
import com.fersaiyan.cyanbridge.glasses.GlassesWifiChipInfo
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.DeviceProfile
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungVersions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Which glasses' versions the anonymous census carries. */
@RunWith(RobolectricTestRunner::class)
class CensusVersionsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun versionsOf(deviceClass: DeviceClass, address: String = FIRST) =
        AnalyticsClient.censusVersions(context, DeviceProfile(address, "W620 Pro", deviceClass, deviceClass, false))

    /** HeyCyan glasses were connected in this process before. */
    @Before
    fun heyCyanVersionsAreLeftOver() = GlassesWifiChipInfo.record("WIFIAM01G1", "1.00.28")

    @After
    fun clear() = GlassesWifiChipInfo.clear()

    @Test
    fun `MoYoung glasses never report the versions of HeyCyan glasses`() {
        assertEquals(AnalyticsClient.CensusVersions(null, null, null, null), versionsOf(DeviceClass.MOYOUNG_W620))
        assertEquals("1.00.28", versionsOf(DeviceClass.HEY_CYAN).wifiFirmware)
    }

    @Test
    fun `MoYoung versions are remembered per pair while the glasses are away`() {
        MoyoungW620Manager.rememberVersions(context, FIRST, MoyoungVersions("MOY-A-1.0.4", "2.0.7"))
        MoyoungW620Manager.rememberVersions(context, SECOND, MoyoungVersions("MOY-B-1.1.0", null))

        assertEquals(AnalyticsClient.CensusVersions("MOY-A-1.0.4", null, "2.0.7", null), versionsOf(DeviceClass.MOYOUNG_W620, FIRST.lowercase()))
        assertEquals(AnalyticsClient.CensusVersions("MOY-B-1.1.0", null, null, null), versionsOf(DeviceClass.MOYOUNG_W620, SECOND))
    }

    private companion object {
        const val FIRST = "C8:05:04:03:02:01"
        const val SECOND = "C8:05:04:03:02:02"
    }
}
