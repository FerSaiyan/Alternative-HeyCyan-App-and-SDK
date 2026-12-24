package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.ota.FirmwareUpdater
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GlassesUpdateStateTest {
    private val idle = FamilyOtaUiState(CustomizationFamily.EYEVUE)
    private fun after(vararg events: FamilyOtaEvent) = events.fold(idle, FamilyOtaMachine::reduce).updateCard()
    private val preparing = FamilyOtaEvent.Preparing("")

    @AfterTest
    fun clear() {
        GlassesUpdateHub.publish(null)
        GlassesUpdateHub.stopWaitingForBattery()
    }

    @Test
    fun aFamilyUpdateStepByStep() {
        assertNull(after())
        assertNull(after(FamilyOtaEvent.CheckStarted), "looking for an update is none")
        assertEquals(GlassesUpdateUiState(GlassesUpdateStep.PREPARING, canCancel = true), after(preparing))
        assertEquals(GlassesUpdateUiState(GlassesUpdateStep.DOWNLOADING, 40, canCancel = true), after(preparing, FamilyOtaEvent.Downloading(40)))
        assertEquals(
            GlassesUpdateUiState(GlassesUpdateStep.SENDING, 70, canCancel = false),
            after(preparing, FamilyOtaEvent.Installing(70, cancelable = false)),
        )
        assertEquals(GlassesUpdateUiState(GlassesUpdateStep.INSTALLING), after(preparing, FamilyOtaEvent.Installing(null, cancelable = false)))
        assertEquals(GlassesUpdateStep.PREPARING, after(preparing, FamilyOtaEvent.Installing(null, cancelable = true))?.step)
        assertEquals(GlassesUpdateUiState(GlassesUpdateStep.CHECKING), after(preparing, FamilyOtaEvent.Reconnecting("")))
        assertEquals(GlassesUpdateUiState(GlassesUpdateStep.DONE), after(preparing, FamilyOtaEvent.Succeeded("2", "")))
        assertNull(after(preparing, FamilyOtaEvent.Cancelled("")))
        assertEquals("reason", after(preparing, FamilyOtaEvent.Failed("reason"))?.detail)
        assertEquals(GlassesUpdateStep.UNCONFIRMED, after(preparing, FamilyOtaEvent.Failed(FirmwareUpdater.UNCONFIRMED))?.step)
    }

    @Test
    fun onlyAnEndedUpdateCloses() {
        GlassesUpdateHub.publish(GlassesUpdateUiState(GlassesUpdateStep.INSTALLING))
        GlassesUpdateHub.dismiss()
        assertEquals(GlassesUpdateStep.INSTALLING, GlassesUpdateHub.update.value?.step)
        GlassesUpdateHub.publish(GlassesUpdateUiState(GlassesUpdateStep.UNCONFIRMED))
        GlassesUpdateHub.dismiss()
        assertNull(GlassesUpdateHub.update.value)
    }

    @Test
    fun laterAnswersOnce() {
        var answers = 0
        GlassesUpdateHub.waitForBattery(34) { answers++ }
        assertEquals(34, GlassesUpdateHub.battery.value?.percent)
        GlassesUpdateHub.later()
        GlassesUpdateHub.later()
        assertNull(GlassesUpdateHub.battery.value)
        assertEquals(1, answers)
    }
}
