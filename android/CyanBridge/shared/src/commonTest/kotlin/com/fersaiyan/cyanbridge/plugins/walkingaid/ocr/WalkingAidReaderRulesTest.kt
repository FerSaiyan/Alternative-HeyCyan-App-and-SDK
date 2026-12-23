package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WalkingAidReaderRulesTest {
    private fun vehicle(label: String, id: Long, side: Float = 0.5f) =
        DetectedObject(label, 0.9f, NormalizedBox(0.2f, 0.2f, 0.2f + side, 0.2f + side), "center", trackId = id)

    private fun sign(text: String, confidence: Float = 0.85f) = OcrText.SignRead(text, confidence)

    @Test
    fun aBusIsReadOnceItIsStableAndBigAndSaidAfterTwoAgreeingReads() {
        val rules = WalkingAidReaderRules()
        val bus = vehicle("bus", 1)
        assertEquals(0, rules.readable(listOf(bus), ride = false, nowMs = 0).size)
        rules.readable(listOf(bus), ride = false, nowMs = 100)
        assertEquals(listOf(bus), rules.readable(listOf(bus, vehicle("car", 2), vehicle("bus", 3, side = 0.1f)), ride = false, nowMs = 200))

        assertNull(rules.onSign(bus, sign("216 Cabral"), 200))
        assertEquals("216 Cabral", rules.onSign(bus, sign("216 Cabral"), 800)?.text)
        // Said: looked at again later only, and not repeated.
        assertTrue(rules.readable(listOf(bus), ride = false, nowMs = 1_000).isEmpty())
        assertNull(rules.onSign(bus, sign("216 Cabral"), 4_000))
        // The tracker lost it and found it again: still the same news.
        rules.readable(emptyList(), ride = false, nowMs = 5_000)
        val again = vehicle("bus", 9)
        rules.readable(listOf(again), ride = false, nowMs = 5_100)
        rules.onSign(again, sign("216 Cabral"), 5_200)
        assertNull(rules.onSign(again, sign("216 Cabral"), 5_800))
        // Another line pulls in where it stood: said after three reads.
        assertNull(rules.onSign(again, sign("303 Centenario"), 9_000))
        assertNull(rules.onSign(again, sign("303 Centenario"), 9_600))
        assertEquals("303 Centenario", rules.onSign(again, sign("303 Centenario"), 10_200)?.text)
    }

    @Test
    fun aPhotoIsReadAtOnceAndOneConfidentReadIsEnough() {
        val rules = WalkingAidReaderRules(photos = true)
        val bus = vehicle("bus", 1)
        assertEquals(1, rules.readable(listOf(bus), ride = false, nowMs = 0).size)
        assertNull(rules.onSign(bus, sign("216 Cabral", 0.85f), 0))
        assertEquals("216 Cabral", rules.onSign(bus, sign("216 Cabral", 0.95f), 5_000)?.text)
    }

    @Test
    fun aRidesPlateNeedsTwoReadsOrAConfidentOne() {
        val rules = WalkingAidReaderRules()
        val car = vehicle("truck", 1)
        repeat(3) { rules.readable(listOf(car), ride = true, nowMs = it * 100L) }
        assertFalse(rules.onPlate(car, null, 300))
        assertFalse(rules.onPlate(car, 0.9f, 900))
        assertTrue(rules.onPlate(car, 0.9f, 1_500))
        assertTrue(rules.readable(listOf(car), ride = true, nowMs = 20_000).isEmpty())
        assertTrue(rules.onPlate(car, 0.97f, 40_000))
        assertFalse(rules.onPlate(vehicle("car", 7), 0.99f, 40_000), "not tracked")
    }
}
