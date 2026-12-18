package com.fersaiyan.cyanbridge.glasses

import com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The glasses foreground service: which links need it, when Android allows the start, one shared notification. */
class GlassesConnectionServiceRulesTest {
    @After fun tearDown() = SharedForegroundNotification.reset()

    @Test fun anyFamilyCountsAndOnlyFamiliesWithoutTheirOwnServiceNeedIt() {
        val links = GlassesLinks()
        assertFalse(links.snapshot().anyConnected)
        val heyCyan = links.report(Source.HEYCYAN, true)!!
        assertTrue(heyCyan.anyConnected)
        assertTrue(heyCyan.needsConnectionService)
        assertNull(links.report(Source.HEYCYAN, true)) // no change
        val both = links.report(Source.MENTRA, true)!!
        assertTrue(both.needsConnectionService)
        val mentraOnly = links.report(Source.HEYCYAN, false)!!
        assertTrue(mentraOnly.anyConnected)
        // Mentra's SDK and MYVU run their own connection service: no second notification.
        assertFalse(mentraOnly.needsConnectionService)
        assertFalse(links.report(Source.MENTRA, false)!!.anyConnected)
        for (s in listOf(Source.EYEVUE, Source.TUNEBUDS, Source.MEMOMIND, Source.MOYOUNG, Source.META, Source.NJY)) {
            assertTrue("$s", GlassesLinks().report(s, true)!!.needsConnectionService)
        }
        assertFalse(GlassesLinks().report(Source.MYVU, true)!!.needsConnectionService)
    }

    @Test fun wantedOnlyWithTheSettingOn() {
        val connected = GlassesLinks().report(Source.EYEVUE, true)!!
        assertTrue(GlassesServiceStartPolicy.wanted(settingOn = true, links = connected))
        assertFalse(GlassesServiceStartPolicy.wanted(settingOn = false, links = connected))
        assertFalse(GlassesServiceStartPolicy.wanted(settingOn = true, links = GlassesLinks().snapshot()))
    }

    @Test fun backgroundStartOnlyWhereAndroidAllowsIt() {
        val p = GlassesServiceStartPolicy
        assertEquals(GlassesServiceStartPolicy.Allowed.BEFORE_ANDROID_12, p.allowed(sdkInt = 30, appVisible = false, batteryOptimizationIgnored = false))
        assertEquals(GlassesServiceStartPolicy.Allowed.APP_VISIBLE, p.allowed(sdkInt = 35, appVisible = true, batteryOptimizationIgnored = false))
        assertEquals(GlassesServiceStartPolicy.Allowed.BATTERY_OPTIMIZATION_EXEMPT, p.allowed(sdkInt = 36, appVisible = false, batteryOptimizationIgnored = true))
        assertNull(p.allowed(sdkInt = 31, appVisible = false, batteryOptimizationIgnored = false))
        assertNull(p.allowed(sdkInt = 36, appVisible = false, batteryOptimizationIgnored = false))
    }

    @Test fun aQuestionDuringAGlassesSessionSharesItsNotification() {
        val n = SharedForegroundNotification
        assertEquals(7045, n.idFor("glasses", 7045))
        n.onForeground("glasses", 7045)
        // The question posts under the glasses id, then the glasses service is told to show its text again.
        assertEquals(7045, n.idFor("question", 7043))
        n.onForeground("question", 7045)
        assertEquals(setOf("glasses"), n.onStopped("question"))
        // Without a glasses session the question keeps its own notification.
        n.onStopped("glasses")
        assertEquals(7043, n.idFor("question", 7043))
    }

    @Test fun glassesConnectingDuringLiveTakesLivesNotification() {
        val n = SharedForegroundNotification
        n.onForeground("live", 7044)
        assertEquals(7044, n.idFor("glasses", 7045))
        n.onForeground("glasses", 7044)
        assertEquals(setOf("glasses"), n.onStopped("live"))
        // Live again later keeps using the id the glasses service holds.
        assertEquals(7044, n.idFor("live", 7044))
        n.onStopped("glasses")
        // A service that stays alone keeps the id it was posted under.
        n.onForeground("live", 7045)
        assertEquals(7045, n.idFor("live", 7044))
    }
}
