package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.localmodels.engine.NpuDType
import com.fersaiyan.cyanbridge.localmodels.engine.NpuFloatRunner
import com.fersaiyan.cyanbridge.localmodels.engine.NpuTensor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The JVM-testable parts of the Walking Aid ride/bus reader and the NPU float view (OcrText/DbPostprocess tests: shared commonTest). */
class WalkingAidReaderLogicTest {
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
            assertEquals(case.texts.toString(), case.plate, ride?.plate)
            assertEquals(case.texts.toString(), case.car, ride?.car)
            assertEquals(case.texts.toString(), case.color, ride?.color)
            assertEquals(case.texts.toString(), case.description, ride?.description)
        }
        assertTrue(CarColors.compatible(CarColors.Family.SILVER, CarColors.Family.WHITE))
        assertFalse(CarColors.compatible(CarColors.Family.SILVER, CarColors.Family.BLACK))
    }

    @Test fun goalParsing() {
        assertEquals(WalkingAidGoal.Ride("ABC1D23"), WalkingAidGoalParser.parseKeywords("meu uber é placa ABC 1D23"))
        assertEquals(WalkingAidGoal.Bus("175"), WalkingAidGoalParser.parseKeywords("estou esperando o ônibus 175"))
        assertEquals(WalkingAidGoal.Describe, WalkingAidGoalParser.parseKeywords("just tell me what's around"))
        assertEquals(WalkingAidGoal.Bus("Cabral"), WalkingAidGoalParser.parseKeywords("I'm waiting for the bus to Cabral."))
        assertEquals(WalkingAidGoal.Bus("Campina do Siqueira"), WalkingAidGoalParser.parseKeywords("o ônibus para Campina do Siqueira"))
        assertEquals("ABC1D23", WalkingAidGoalParser.plateIn("A B C 1 D 2 3"))
        assertNull(WalkingAidGoalParser.plateIn("Thanks for riding. Receipt: R$ 23,90"))
        assertEquals(WalkingAidGoal.Ride(null), WalkingAidGoalParser.parseModelReply("RIDE NONE"))
        assertEquals(WalkingAidGoal.Bus("Campina do Siqueira"), WalkingAidGoalParser.parseModelReply("BUS Campina do Siqueira\n"))
        assertNull(WalkingAidGoalParser.parseModelReply("I think they want a bus"))
    }

    @Test fun npuFloatViewRoundTripsQuantizedTensors() {
        val int8 = NpuArtifacts.TensorSpec("image", intArrayOf(1, 2), NpuDType.INT8, scale = 1f / 255f, zeroPoint = -128)
        val q = NpuFloatRunner.quantize(floatArrayOf(0f, 1f), int8) as NpuTensor.Bytes
        assertEquals(listOf<Byte>(-128, 127), q.values.toList())
        val back = NpuFloatRunner.dequantize(q, int8)
        assertEquals(0f, back[0], 1e-6f); assertEquals(1f, back[1], 1e-6f)
        val uint8 = int8.copy(dtype = NpuDType.UINT8, zeroPoint = 0)
        assertEquals(1f, NpuFloatRunner.dequantize(NpuTensor.Bytes(byteArrayOf(-1)), uint8)[0], 1e-6f) // 0xFF
        val int16 = NpuArtifacts.TensorSpec("pcm", intArrayOf(1), NpuDType.INT16, scale = 3.01e-5f)
        assertEquals(0.5f, NpuFloatRunner.dequantize(NpuFloatRunner.quantize(floatArrayOf(0.5f), int16), int16)[0], 1e-4f)
    }
}
