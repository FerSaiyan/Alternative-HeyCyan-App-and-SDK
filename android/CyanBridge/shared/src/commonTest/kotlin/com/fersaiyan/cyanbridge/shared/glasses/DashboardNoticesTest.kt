package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.shared.generated.resources.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DashboardNoticesTest {
    @Test
    fun aLineShowsOncePerUserAction() {
        val filter = DashboardNoticeFilter()
        assertTrue(filter.shouldShow("Firmware version unavailable"))
        assertFalse(filter.shouldShow("Firmware version unavailable"), "a repeat in the background stays quiet")
        assertTrue(filter.shouldShow("Clock sync failed"))
        filter.onUserAction()
        assertTrue(filter.shouldShow("Firmware version unavailable"), "a second tap is answered")
    }

    @Test
    fun emptyAndProgressLinesAreNotNotices() {
        val filter = DashboardNoticeFilter()
        listOf("", " ", "(none)", "Connecting to Glasses…").forEach { assertFalse(filter.shouldShow(it), it) }
    }

    @Test
    fun hostLinesGetTheirTranslatedText() {
        val expected = mapOf(
            "This control is not implemented in the iOS host yet" to Res.string.ios_shell_not_on_iphone,
            "Media sync is using the glasses connection." to Res.string.ios_shell_glasses_busy,
            "Photo was rejected by the glasses (they may be busy)" to Res.string.ios_shell_glasses_busy,
            "Photo needs HeyCyan glasses connected through the vendor SDK" to Res.string.ios_shell_connect_first,
            "camera failed: The type of these glasses is not known, so nothing was sent to them" to Res.string.ios_shell_choose_type,
            "MoYoung glasses not found. Wake them up and retry." to Res.string.ios_shell_not_found,
            "Glasses photo failed: timeout" to Res.string.a11y_notice_no_photo,
            "TuneBuds did not answer over Bluetooth LE" to Res.string.ios_shell_no_answer,
        )
        expected.forEach { (line, text) -> assertEquals(text, dashboardNoticeText(line), line) }
        assertNull(dashboardNoticeText("Volume: music 5/10 · call 3/10 · system 2/10"))
    }
}
