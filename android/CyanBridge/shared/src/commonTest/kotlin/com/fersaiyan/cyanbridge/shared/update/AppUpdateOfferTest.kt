package com.fersaiyan.cyanbridge.shared.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AppUpdateOfferTest {
    @Test
    fun readsApplesLookup() {
        val url = "https://apps.apple.com/us/app/cyanbridge/id6828121274?uo=4"
        assertEquals(
            AppUpdateOffer.StoreRelease("2.6.4", url),
            AppUpdateOffer.parseAppStoreLookup("""{"resultCount":1,"results":[{"version":"2.6.4","trackViewUrl":"$url"}]}"""),
        )
        assertNull(AppUpdateOffer.parseAppStoreLookup("""{"resultCount":0,"results":[]}"""), "not sold in this country")
        assertNull(AppUpdateOffer.parseAppStoreLookup("""{"results":[{"version":"9","trackViewUrl":"https://example.com"}]}"""))
        assertNull(AppUpdateOffer.parseAppStoreLookup("<html>"))
    }
}
