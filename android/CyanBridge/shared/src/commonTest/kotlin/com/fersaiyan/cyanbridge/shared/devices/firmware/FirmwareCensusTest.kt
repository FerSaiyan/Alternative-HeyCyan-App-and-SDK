package com.fersaiyan.cyanbridge.shared.devices.firmware

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure firmware-census key, reconnect-outcome, and awaiting-record logic. */
class FirmwareCensusTest {
    @Test
    fun countKeyRoundTripsAndSanitizesTheSeparator() {
        val key = FirmwareCensus.countKey("heycyan", "1.2.3", "1.2.4", FirmwareCensus.PHASE_UPDATE, FirmwareCensus.OUTCOME_SUCCESS)
        assertEquals("heycyan|1.2.3|1.2.4|update|success", key)
        val fields = FirmwareCensus.parseCountKey(key)
        assertEquals(
            FirmwareCensus.CountFields("heycyan", "1.2.3", "1.2.4", "update", "success"),
            fields,
        )
    }

    @Test
    fun countKeyReplacesPipesAndBlanksSoParsingStaysFiveFields() {
        val key = FirmwareCensus.countKey("heycyan", "a|b", "", "reconnect", "failure")
        assertEquals("heycyan|a/b|unknown|reconnect|failure", key)
        val fields = FirmwareCensus.parseCountKey(key)
        assertEquals("a/b", fields?.base)
        assertEquals("unknown", fields?.target)
    }

    @Test
    fun parseCountKeyRejectsMalformedKeys() {
        assertNull(FirmwareCensus.parseCountKey("heycyan|1.2.3|update"))
        assertNull(FirmwareCensus.parseCountKey("a|b|c|d|e|f"))
    }

    @Test
    fun reconnectSucceedsOnlyWhenReadyAndFirmwareMatchesTarget() {
        assertEquals(
            FirmwareCensus.OUTCOME_SUCCESS,
            FirmwareCensus.resolveReconnectOutcome(authorizationReady = true, installedFirmware = "1.2.4", expectedTarget = " 1.2.4 "),
        )
        // Reconnected and authorized, but the version did not change -> failure.
        assertEquals(
            FirmwareCensus.OUTCOME_FAILURE,
            FirmwareCensus.resolveReconnectOutcome(authorizationReady = true, installedFirmware = "1.2.3", expectedTarget = "1.2.4"),
        )
        // Firmware matches but authorization failed -> failure.
        assertEquals(
            FirmwareCensus.OUTCOME_FAILURE,
            FirmwareCensus.resolveReconnectOutcome(authorizationReady = false, installedFirmware = "1.2.4", expectedTarget = "1.2.4"),
        )
        // Version could not be read -> failure, never a false success.
        assertEquals(
            FirmwareCensus.OUTCOME_FAILURE,
            FirmwareCensus.resolveReconnectOutcome(authorizationReady = true, installedFirmware = "", expectedTarget = "1.2.4"),
        )
    }

    @Test
    fun awaitingRecordRoundTrips() {
        val record = FirmwareCensus.AwaitingReconnect(mac = "AA:BB:CC:DD:EE:FF", base = "1.2.3", target = "1.2.4", startedAtMs = 1_700_000_000_000L)
        val decoded = FirmwareCensus.decodeAwaiting(FirmwareCensus.encodeAwaiting(record))
        assertEquals(record, decoded)
    }

    @Test
    fun unconfirmedRecordRoundTripsAndA260RecordStillDecodes() {
        val record = FirmwareCensus.AwaitingReconnect("AA:BB:CC:DD:EE:FF", "A02S_5.40.14", "A02S_5.40.91", 1_700_000_000_000L, unconfirmed = true)
        assertEquals(record, FirmwareCensus.decodeAwaiting(FirmwareCensus.encodeAwaiting(record)))
        // 2.6.0 wrote four fields: still a confirmed (completed) update after the upgrade to 2.6.1.
        val legacy = FirmwareCensus.decodeAwaiting("AA:BB\u0001base\u0001target\u000112")
        assertEquals(FirmwareCensus.AwaitingReconnect("AA:BB", "base", "target", 12L, unconfirmed = false), legacy)
    }

    @Test
    fun updateStageOutcomesMatchTheWebsiteValues() {
        assertEquals("failure_download", FirmwareCensus.OUTCOME_FAILURE_DOWNLOAD)
        assertEquals("failure_transfer", FirmwareCensus.OUTCOME_FAILURE_TRANSFER)
        assertEquals("unconfirmed", FirmwareCensus.OUTCOME_UNCONFIRMED)
    }

    @Test
    fun decodeAwaitingRejectsBlankOrIncompleteRecords() {
        assertNull(FirmwareCensus.decodeAwaiting(""))
        assertNull(FirmwareCensus.decodeAwaiting("AA:BB\u0001base"))
        assertNull(FirmwareCensus.decodeAwaiting("AA:BB\u0001base\u0001target\u0001notanumber"))
    }

    @Test
    fun reconnectWindowIsBoundedAndClockRewindSafe() {
        val started = 1_000_000L
        assertTrue(FirmwareCensus.isWithinWindow(started, started))
        assertTrue(FirmwareCensus.isWithinWindow(started, started + FirmwareCensus.RECONNECT_WINDOW_MS))
        assertFalse(FirmwareCensus.isWithinWindow(started, started + FirmwareCensus.RECONNECT_WINDOW_MS + 1))
        assertFalse(FirmwareCensus.isWithinWindow(started, started - 1))
    }

    @Test
    fun aCameraUpdateIsRememberedAsSuch() {
        val record = FirmwareCensus.AwaitingReconnect("AA:BB", "WIFIA_1.00.28_1", "WIFIA_1.00.91_1", 5L, unconfirmed = true, camera = true)
        assertEquals(record, FirmwareCensus.decodeAwaiting(FirmwareCensus.encodeAwaiting(record)))
        assertEquals(record.copy(camera = false), FirmwareCensus.decodeAwaiting(FirmwareCensus.encodeAwaiting(record.copy(camera = false))))
        // The whole version counts, build stamp included.
        assertEquals(FirmwareCensus.OUTCOME_SUCCESS, FirmwareCensus.resolveReconnectOutcome(true, "WIFIA_1.00.91_1", record.target))
        assertEquals(FirmwareCensus.OUTCOME_FAILURE, FirmwareCensus.resolveReconnectOutcome(true, "WIFIA_1.00.91_2", record.target))
    }
}
