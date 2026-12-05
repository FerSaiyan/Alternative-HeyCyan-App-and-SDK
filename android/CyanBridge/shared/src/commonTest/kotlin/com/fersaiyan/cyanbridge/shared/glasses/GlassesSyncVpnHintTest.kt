package com.fersaiyan.cyanbridge.shared.glasses

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GlassesSyncVpnHintTest {
    @Test
    fun noHintWithoutAVpnCoveringTheApp() {
        assertNull(GlassesSyncVpnHint.message(SyncVpnState(coversApp = false), glassesReached = true))
    }

    @Test
    fun aSofterHintWhenAVpnCoversTheAppButTheGlassesWereNotReached() {
        val message = GlassesSyncVpnHint.message(SyncVpnState(coversApp = true), glassesReached = false)
        assertEquals(true, message?.startsWith("A VPN is active and may be blocking"))
        assertTrue(message!!.contains("pause the VPN while syncing"))
    }

    @Test
    fun vpnIsNamedAsTheLikelyCauseWithTheFix() {
        val message = GlassesSyncVpnHint.message(SyncVpnState(coversApp = true), glassesReached = true)
        assertEquals(true, message?.startsWith("Your VPN is most likely blocking the connection to the glasses."))
        assertTrue(message!!.contains("Pause the VPN while syncing"))
        assertTrue(message.contains("exclude CyanBridge"))
    }
}
