package com.fersaiyan.cyanbridge.shared.analytics

import kotlin.test.Test
import kotlin.test.assertEquals

class SyncCensusTest {
    private val ok = SyncCensus.key("HOTSPOT", "EYEVUE", true, false, "full_sync", "", "V1|2")
    private val failed = SyncCensus.key("HOTSPOT", "EYEVUE", false, false, "full_sync", "Join Timeout", null)

    @Test
    fun attemptsAreCountedAndSentWithTheServersFields() {
        assertEquals("HOTSPOT|EYEVUE|success|0|full_sync||V1/2", ok)
        val queue = SyncCensus.add(SyncCensus.add(SyncCensus.add("{}", ok), ok), failed)
        assertEquals(
            """[{"flow":"HOTSPOT","family":"EYEVUE","outcome":"success","hotspot_fallback":false,"count":2,"purpose":"full_sync","firmware":"V1/2"},""" +
                """{"flow":"HOTSPOT","family":"EYEVUE","outcome":"failure","hotspot_fallback":false,"count":1,"purpose":"full_sync","stage":"jointimeout"}]""",
            SyncCensus.rows(queue).toString(),
        )
    }

    @Test
    fun attemptsCountedDuringTheUploadStayQueued() {
        val sent = SyncCensus.add("{}", ok)
        val later = SyncCensus.add(SyncCensus.add(sent, ok), failed)
        assertEquals(SyncCensus.add(SyncCensus.add("{}", ok), failed), SyncCensus.remove(later, sent))
        assertEquals("{}", SyncCensus.remove(sent, sent))
        assertEquals("[]", SyncCensus.rows("not json").toString())
    }
}
