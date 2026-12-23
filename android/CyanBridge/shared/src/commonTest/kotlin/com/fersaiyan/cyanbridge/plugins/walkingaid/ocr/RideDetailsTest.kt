package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RideDetailsTest {
    @Test fun rideNotificationsGivePlateCarAndColour() {
        data class Case(val texts: List<String>, val plate: String?, val car: String?, val color: CarColors.Family?, val description: String?)
        // Rows 1-9: verified Uber texts (~/research/ride-notifications/uber_99_notifications_2026-12-03.md); the rest are
        // synthetic on those layouts (names that are colours or makes, other plates and separators).
        val cases = listOf(
            Case(listOf("Saimon vai chegar em breve em um Chevrolet Onix (QFV3J75). Depois de 5 minutos, o tempo de espera vai ser cobrado."), "QFV3J75", "Chevrolet Onix", null, "Chevrolet Onix"),
            Case(listOf("Seu motorista está chegando", "Saimon vai chegar em breve em um Chevrolet Onix (QFV3J75). Depois de 2 minutos, o tempo de espera vai ser cobrado."), "QFV3J75", "Chevrolet Onix", null, "Chevrolet Onix"),
            Case(listOf("Saimon (5.00 estrelas) chegará em 4 minutos."), null, null, null, null),
            Case(listOf("Arriving Soon", "Christ is arriving soon in a Hyundai Elantra (7VSJ164). After arriving, they'll wait 2 minutes before charges begin for their time."), "7VSJ164", "Hyundai Elantra", null, "Hyundai Elantra"),
            Case(listOf("Check your ride, every time", "Check the license plate (FXC6172), car details (black Toyota Prius) and match the driver's photo before you ride."), "FXC6172", "Toyota Prius", CarColors.Family.BLACK, "black Toyota Prius"),
            Case(listOf("Pickup in 2 min", "3XFH2C • Silver Honda Civic"), "3XFH2C", "Honda Civic", CarColors.Family.SILVER, "Silver Honda Civic"),
            Case(listOf("Pickup in 7 min", "Meet at 1124 Mission st"), null, null, null, null),
            Case(listOf("Your driver is arriving", "After arriving, they'll wait 2 min before leaving"), null, null, null, null),
            Case(listOf("Tu Uber está llegando"), null, null, null, null),
            Case(listOf("Seu motorista está chegando", "Bianca vai chegar em breve em um Hyundai HB20 (RIO2A18). Depois de 2 minutos, o tempo de espera vai ser cobrado."), "RIO2A18", "Hyundai HB20", null, "Hyundai HB20"),
            Case(listOf("Mercedes llegará pronto en un Nissan Versa (ABC-123-D)."), "ABC123D", "Nissan Versa", null, "Nissan Versa"),
            Case(listOf("Blanca llegará pronto en un Chevrolet Aveo blanco (ABC-123-D)."), "ABC123D", "Chevrolet Aveo", CarColors.Family.WHITE, "Chevrolet Aveo blanco"),
            Case(listOf("Embarque em 2 min", "QFV3J75 • Chevrolet Onix Branco"), "QFV3J75", "Chevrolet Onix", CarColors.Family.WHITE, "Chevrolet Onix Branco"),
            Case(listOf("Ana vai chegar em breve em um Fiat Argo prata (BRA2E19). Depois de 3 minutos, o tempo de espera vai ser cobrado."), "BRA2E19", "Fiat Argo", CarColors.Family.SILVER, "Fiat Argo prata"),
            Case(listOf("Juan llegará pronto en un Toyota Etios (AB 123 CD)."), "AB123CD", "Toyota Etios", null, "Toyota Etios"),
            Case(listOf("3:42 PM dropoff", "Heading to Cafe Brazil"), null, null, null, null),
            Case(listOf("Seu motorista está chegando", "Ricardo • Renault Duster prata • AYO9034"), "AYO9034", "Renault Duster", CarColors.Family.SILVER, "Renault Duster prata"),
            Case(listOf("Motorista a caminho", "Placa: ABC-1D23", "HB20 Branco"), "ABC1D23", "HB20", CarColors.Family.WHITE, "HB20 Branco"),
            Case(listOf("Thanks for riding", "Receipt: R$ 23,90"), null, null, null, null),
        )
        for (case in cases) {
            val ride = RideNotificationParser.parse("Uber", case.texts)
            assertEquals(case.plate, ride?.plate, case.texts.toString())
            assertEquals(case.car, ride?.car, case.texts.toString())
            assertEquals(case.color, ride?.color, case.texts.toString())
            assertEquals(case.description, ride?.description, case.texts.toString())
        }
        assertTrue(CarColors.compatible(CarColors.Family.SILVER, CarColors.Family.WHITE))
        assertFalse(CarColors.compatible(CarColors.Family.SILVER, CarColors.Family.BLACK))
    }

    @Test fun platesInText() {
        assertEquals("ABC1D23", OcrText.plateIn("A B C 1 D 2 3"))
        assertNull(OcrText.plateIn("Thanks for riding. Receipt: R$ 23,90"))
    }

    @Test fun whatTheUserEntersNeedsAPlateButNoSentence() {
        fun check(text: String, plate: String?, description: String? = null) {
            val ride = RideNotificationParser.parseTyped(text)
            assertEquals(plate, ride?.plate, text)
            assertEquals(description, ride?.description, text)
        }
        check("ABC1D23", "ABC1D23")
        check("abc 1d23 onix prata", "ABC1D23", "Onix prata")
        check("Fiat Argo branco, placa QFV-3J75", "QFV3J75", "Fiat Argo branco")
        check("a b c 1 d 2 3", "ABC1D23")
        check("silver honda civic 3XFH2C", "3XFH2C", "silver Honda Civic")
        check("AB 123 CD", "AB123CD")
        check("Saimon vai chegar em breve em um Chevrolet Onix (QFV3J75). Depois de 5 minutos, …", "QFV3J75", "Chevrolet Onix")
        // The model is not the plate, and a car without one cannot be found.
        check("HB20S prata", null)
        check("onix branco", null)
        check("  ", null)
    }

    @Test fun aSharedTextWithoutARideChangesNothing() {
        assertNull(RideNotificationParser.parseShared(listOf("Uber", "", "Use o cupom PROMO20 e ganhe R$ 10")))
        assertNull(RideNotificationParser.parseShared(emptyList()))
        assertEquals("Onix prata", RideNotificationParser.parseShared(listOf("ABC1D23 onix prata"))?.description)
        val uber = RideNotificationParser.parseShared(listOf("Arriving Soon", "Christ is arriving soon in a Hyundai Elantra (7VSJ164). After arriving, …"))
        assertEquals("7VSJ164" to "Hyundai Elantra", uber?.let { it.plate to it.description })
    }

    @Test fun aScreenshotNeverTurnsAClockOrAPriceIntoAPlate() {
        assertNull(RideNotificationParser.parseScreen(listOf("12:41", "5G LTE", "R$ 23,90", "3 MIN", "Rua 25A")))
        val ride = assertNotNull(RideNotificationParser.parseScreen(listOf("12:41", "Chegando em 3 min", "Renault Duster prata", "AYO9034", "Ricardo 4,9")))
        assertEquals("AYO9034", ride.plate)
        assertEquals("Renault Duster prata", ride.description)
    }

    @Test fun aRideIsNewsOnceEndsAfterTenMinutesAndIsNeverPrinted() {
        var now = 0L
        val told = mutableListOf<String>()
        val store = RideStore { now }.apply { listener = { told += it.plate } }
        val ride = assertNotNull(RideNotificationParser.parseTyped("ABC1D23 onix prata"))
        store.offer(ride)
        store.offer(ride.copy())
        assertEquals(listOf("ABC1D23"), told)
        assertFalse("ABC1D23" in ride.toString() || "Onix" in ride.toString())
        now = RideStore.MAX_AGE_MS - 1
        assertEquals(ride, store.current())
        now = RideStore.MAX_AGE_MS
        assertNull(store.current())
    }

    @Test fun onlyTheExactPlateIsTheRide() {
        assertNotNull(RidePlateMatch.find(listOf("BRASIL" to 0.9f, "ABC1D23" to 0.8f), "ABC1D23"))
        // Two rows, as on motorcycles.
        assertEquals(0.7f, RidePlateMatch.find(listOf("ABC" to 0.9f, "1D23" to 0.7f), "ABC1D23")?.second)
        assertNull(RidePlateMatch.find(listOf("ABC1D24" to 0.99f), "ABC1D23"))
        assertNotNull(RidePlateMatch.find(listOf("BAB123" to 0.9f), "BAB123"))
        assertNull(RidePlateMatch.find(listOf("BAB1234" to 0.9f), "BAB123"))
    }

    @Test fun theBodyColourOfAPicture() {
        val box = NormalizedBox(0f, 0f, 1f, 1f)
        fun picture(argb: Int) = PixelImage(IntArray(64 * 64) { argb }, 64, 64)
        assertEquals(CarColors.Family.RED, CarColors.estimate(picture(0xFFB01010.toInt()), box))
        assertEquals(CarColors.Family.WHITE, CarColors.estimate(picture(0xFFF2F2F2.toInt()), box))
        assertEquals(CarColors.Family.BLUE, CarColors.estimate(picture(0xFF2040A0.toInt()), box))
        assertEquals(CarColors.Family.BLACK, CarColors.estimate(picture(0xFF101010.toInt()), box))
    }
}
