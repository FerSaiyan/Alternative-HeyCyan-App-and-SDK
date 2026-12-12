package com.fersaiyan.cyanbridge.localmodels.readiness

import com.fersaiyan.cyanbridge.shared.localmodels.PhoneSpeedDb
import com.fersaiyan.cyanbridge.shared.localmodels.PhoneSpeedDevice
import com.fersaiyan.cyanbridge.shared.localmodels.PhoneSpeedMatchKind
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bundled phone_speed_db.json: readable, and no internal row (the bench's internal flag) is ever shipped. */
class PhoneSpeedDbAssetTest {
    private val text = File("src/main/assets/${PhoneSpeedEstimates.ASSET}").readText()

    @Test
    fun noInternalRowIsShipped() {
        val root = Json.parseToJsonElement(text).jsonObject
        assertEquals(1, root["version"]?.jsonPrimitive?.intOrNull)
        val rows = root.getValue("rows").jsonArray
        assertTrue(rows.isNotEmpty())
        rows.forEach { row ->
            val obj = row.jsonObject
            assertFalse("internal row in the shipped database: $obj", obj["internal"]?.jsonPrimitive?.booleanOrNull == true)
        }
        assertEquals(rows.size, PhoneSpeedDb.parse(text).size)
    }

    @Test
    fun seededPhonesMatchByChip() {
        val rows = PhoneSpeedDb.parse(text)
        val fold6 = PhoneSpeedDb.match(rows, PhoneSpeedDevice("QTI", "SM8650", "SM-F956B", 12.0, "GPU"), "gemma4-e2b-it-litert")
        assertNotNull(fold6)
        assertEquals(PhoneSpeedMatchKind.SOC, fold6!!.kind)
        // Same chip as the Xiaomi 14 (1.62 s): the phone model picks the Fold6's own row (Device Run 2026-12-10).
        assertEquals(1.32, fold6.row.voiceS!!, 0.01)
        val g05 = PhoneSpeedDb.match(rows, PhoneSpeedDevice("Mediatek", "MT6769V/CB", "moto g05", 4.0, "CPU"), "gemma4-e2b-it-litert")!!
        // Too slow by the speed check's rule (voice over 5 s): the popup mentions free cloud questions.
        assertTrue(g05.row.voiceS!! * 1000 > PhoneSpeedModel.TOO_SLOW_VOICE_MS)
    }
}
