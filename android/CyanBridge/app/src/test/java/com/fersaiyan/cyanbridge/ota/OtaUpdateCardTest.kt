package com.fersaiyan.cyanbridge.ota

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.shared.glasses.GlassesConditionState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateHub
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateProblem
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateStep
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateUiState
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class OtaUpdateCardTest {
    @After
    fun clear() {
        GlassesConditionState.clear()
        GlassesUpdateHub.publish(null)
    }

    @Test
    fun `the camera install shows no percent and no cancel`() {
        val sending = OtaUiState(OtaState.DOWNLOADING, sent = 40)
        assertEquals(GlassesUpdateUiState(GlassesUpdateStep.SENDING, 40, canCancel = true), sending.updateCard())
        val installing = sending.copy(sent = null, installing = true)
        assertEquals(GlassesUpdateUiState(GlassesUpdateStep.INSTALLING, installMinutes = 3), installing.updateCard())
        assertFalse(otaSectionUiState(installing, preparationActive = false, sessionActive = true).canCancel)
        assertTrue(otaSectionUiState(sending, preparationActive = false, sessionActive = true).canCancel)
    }

    @Test
    fun `every state has its step and none after the install can be cancelled`() {
        for (state in OtaState.entries) {
            val card = OtaUiState(state, installing = true).updateCard()
            assertEquals(state.name, state == OtaState.IDLE, card == null)
            if (state != OtaState.BLE_DFU_TRANSFERRING) assertFalse(state.name, card?.canCancel == true)
        }
        assertTrue(OtaUiState(OtaState.BLE_DFU_TRANSFERRING, sent = 99, part = 2).updateCard()!!.canCancel)
        assertFalse("the glasses verify and switch", OtaUiState(OtaState.BLE_DFU_TRANSFERRING, sent = 100).updateCard()!!.canCancel)
    }

    @Test
    fun `sent but not confirmed is no failure`() {
        fun failed(stage: OtaFailureStage) = OtaUiState(OtaState.FAILED, failureStage = stage, problem = GlassesUpdateProblem.WIFI).updateCard(34)
        assertEquals(GlassesUpdateStep.UNCONFIRMED, failed(OtaFailureStage.CONFIRM)?.step)
        assertEquals(GlassesUpdateProblem.WIFI, failed(OtaFailureStage.TRANSFER)?.problem)
        assertEquals(34, failed(OtaFailureStage.BATTERY)?.batteryPercent)
    }

    @Test
    fun `the glasses battery below 50 or unknown refuses`() = runBlocking {
        assertTrue("did not report" in HeyCyanFirmwareBattery.refusal()!!)
        GlassesConditionState.onBattery(49, false, System.currentTimeMillis())
        assertTrue("now 49%" in HeyCyanFirmwareBattery.refusal()!!)
        GlassesConditionState.onBattery(50, false, System.currentTimeMillis())
        assertNull(HeyCyanFirmwareBattery.refusal())
    }

    /** Custom files, catalog files and custom builds all end up here. */
    @Test
    fun `the manager refuses before it sends anything`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val manager = OtaManager.shared(context)
        val camera = File(context.filesDir, "a.swu").apply { writeText("x") }
        val bluetooth = File(context.filesDir, "a.bin").apply { writeText("x") }
        for (percent in listOf(49, null)) for ((swu, bin) in listOf(camera to null, null to bluetooth, camera to bluetooth)) {
            GlassesConditionState.clear()
            percent?.let { GlassesConditionState.onBattery(it, false, System.currentTimeMillis()) }
            var finished = 0
            manager.startCombinedOta(swu, bin, { error("nothing was sent") }, HeyCyanFirmwareBattery::refusal) { finished++ }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, finished)
            assertEquals(OtaFailureStage.BATTERY, manager.failureStage)
            assertFalse(manager.isActive)
            assertEquals(
                GlassesUpdateUiState(GlassesUpdateStep.FAILED, problem = GlassesUpdateProblem.BATTERY, batteryPercent = percent),
                GlassesUpdateHub.update.value,
            )
        }
    }
}
