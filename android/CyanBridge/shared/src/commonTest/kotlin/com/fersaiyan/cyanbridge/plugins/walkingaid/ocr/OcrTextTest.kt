package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Walking Aid reader text rules and DB detector post-processing (moved from the app's WalkingAidReaderLogicTest). */
class OcrTextTest {
    @Test fun plateFormatRulesFixLookalikesByPosition() {
        assertEquals("ABC1D23", OcrText.plateFormatFix("ABC-1D23"))
        assertEquals("ABC1D22", OcrText.plateFormatFix("A8C1D2Z"))      // 8 -> B in a letter slot, Z -> 2 in a digit slot
        assertEquals("PJU2853", OcrText.plateFormatFix("BRASIL PJU·2853")) // the number follows the BRASIL band
        assertTrue(OcrText.plateMatches("abc 1d23", "ABC1D23"))
        assertFalse(OcrText.plateMatches("ABC1D28", "ABC1D23"))         // one character off is another car
        assertTrue(OcrText.plateMatches("ABC1C34", "ABC-1234"))          // re-plated to Mercosul, profile shows the old plate
        assertTrue(OcrText.plateMatches("ABC1234", "ABC1C34"))
        assertFalse(OcrText.plateMatches("ABC1D34", "ABC1234"))
    }

    @Test fun busSignIsTheDestinationNeverThePlateFleetNumberOrStickers() {
        // Lines as PP-OCR finds them on the top strip of real Curitiba bus fronts (pixel boxes in a 640-px frame).
        fun line(text: String, top: Int, bottom: Int, left: Int) = OcrText.TextLine(text, top, bottom, left, left + 10 * text.length)
        val cases = listOf(
            listOf(line("CABRAL", 20, 46, 170), line("216", 21, 45, 120), line("RECOLHE", 120, 131, 200), line("VISA", 140, 148, 260)) to "216 Cabral",
            listOf(line("545 TRABALHADOR", 15, 40, 100), line("BDX6E80", 160, 174, 200)) to "545 Trabalhador",
            listOf(line("HL320", 150, 185, 60), line("CAMPINA DO SIQUEIRA", 20, 42, 80)) to "Campina do Siqueira",
            listOf(line("472 UBERABA AUK-6659", 18, 40, 90)) to "472 Uberaba",
            listOf(line("AUK 6659", 10, 40, 100)) to null, // only a plate: nothing is spoken
            // The door label over the front door (1 in 6 Curitiba buses in the bench), also misread; "Estrada" is a road.
            listOf(line("ENTRADA", 18, 50, 20), line("372 JD ITALIA", 20, 44, 160)) to "372 JD Italia",
            listOf(line("ENTRAGA", 18, 50, 20)) to null,
            listOf(line("SAÍDA", 18, 50, 20)) to null,
            listOf(line("ESTRADA DA RIBEIRA", 18, 50, 20)) to "Estrada da Ribeira",
            listOf(line("CA001", 150, 190, 100), line("12", 30, 40, 20)) to null, // fleet number and stray digits
        )
        for ((lines, expected) in cases) assertEquals(expected, OcrText.busSignText(lines), lines.joinToString { it.text })
        assertEquals("216 Cabral", OcrText.spokenSign("216.CABRAL"))
        assertEquals("210 CIC, Cabral", OcrText.spokenSign("210 CIC/CABRAL"))
        assertEquals("BUS 216", OcrText.withoutPlates("BUS ABC 1D23 216"))
        assertTrue(OcrText.looksLikePlate("ABC-1D23"))
        assertFalse(OcrText.looksLikePlate("H12"))
    }

    @Test fun busSignsMatchRouteTokensAndDestinations() {
        assertTrue(OcrText.busSignMatches("175 TERMINAL CAMPINA", "175"))
        assertFalse(OcrText.busSignMatches("1750 CENTRO", "175"))
        assertTrue(OcrText.busSignMatches("CAMPINA DO SIQUEIRA", "campina do siqueira"))
        assertTrue(OcrText.busSignMatches("CAMPINA D0 SIQUEIRA", "campina do siqueira")) // within 15 % edits
    }

    @Test fun ctcCollapsesRepeatsAndBlanks() {
        val chars = listOf("<blank>", "A", "B")
        // steps: A A blank A B B -> "AAB"
        val rows = listOf(1, 1, 0, 1, 2, 2)
        val probs = FloatArray(rows.size * 3).also { p -> rows.forEachIndexed { t, c -> p[t * 3 + c] = 0.9f } }
        assertEquals("AAB", OcrText.ctcGreedy(probs, 3, chars).first)
    }

    @Test fun signVotesTolerateAMisreadLetterButNeverAnotherRouteNumber() {
        fun read(text: String, confidence: Float) = OcrText.SignRead(text, confidence)
        assertNull(OcrText.voteSign(listOf(read("216 Cabral", 0.99f))))
        assertEquals("216 Cabral", OcrText.voteSign(listOf(read("216 Cabral", 0.95f), read("216 Cabrai", 0.85f)))?.text)
        assertNull(OcrText.voteSign(listOf(read("216 Cabral", 0.95f), read("210 Cabral", 0.95f))))
        // Another vehicle's sign in between does not count for the newest read.
        assertNull(OcrText.voteSign(listOf(read("216 Cabral", 0.95f), read("Campina", 0.95f))))
        // Photos seconds apart: one confident read is enough.
        assertEquals("216 Cabral", OcrText.voteSign(listOf(read("216 Cabral", 0.92f)), singleReadConfidence = 0.9f)?.text)
        assertNull(OcrText.voteSign(listOf(read("216 Cabral", 0.85f)), singleReadConfidence = 0.9f))
    }

    @Test fun sharpnessRanksABlurredEdgeLower() {
        val gray = { v: Int -> v shl 16 or (v shl 8) or v }
        val sharp = IntArray(16 * 8) { if (it % 16 < 8) gray(0) else gray(255) }
        val soft = IntArray(16 * 8) { gray(it % 16 * 17) }
        assertTrue(OcrText.laplacianVariance(sharp, 16, 8) > OcrText.laplacianVariance(soft, 16, 8))
    }

    @Test fun dbPostprocessFindsTextRegionsInReadingOrder() {
        val w = 40; val h = 20
        val map = FloatArray(w * h)
        fun fill(x0: Int, y0: Int, x1: Int, y1: Int) { for (y in y0 until y1) for (x in x0 until x1) map[y * w + x] = 0.9f }
        fill(22, 2, 36, 7)  // second word, first row
        fill(2, 2, 18, 7)   // first word, first row
        fill(2, 12, 30, 17) // second row
        val boxes = DbPostprocess.boxes(map, w, h)
        assertEquals(3, boxes.size)
        assertTrue(boxes[0].left < boxes[1].left && boxes[0].top < boxes[2].top)
    }
}
