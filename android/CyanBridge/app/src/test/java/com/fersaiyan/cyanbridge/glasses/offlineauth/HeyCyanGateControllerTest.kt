package com.fersaiyan.cyanbridge.glasses.offlineauth

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

 



@RunWith(RobolectricTestRunner::class)
class HeyCyanGateControllerTest {

    @Before
    fun clearState() = HeyCyanGateState.clear()

    private fun controllerFor(glasses: SimulatedHeyCyanGlasses) = HeyCyanGateController(
        coordinatorFactory = {
            HeyCyanOfflineAuthCoordinator(isEnabled = { true }, transportFactory = { glasses })
        },
    )

    @Test
    fun enabledByDefault() {
        assertTrue(HeyCyanGateController.DEFAULT_ENABLED)
        assertTrue(HeyCyanGateController().enabled)
    }

    @Test
    fun connectRunsUnlockOnceAndRecordsGateState() = runBlocking {
        val glasses = SimulatedHeyCyanGlasses(userPressesFrontButton = true)
        val controller = controllerFor(glasses)
        controller.onConnectionReset()

        val first = controller.onHeyCyanConnected()
        assertEquals(OfflineUnlockResult.SUCCESS, first)
        assertTrue(glasses.requestCameraCapture())

         
        assertEquals(HeyCyanAuthProtocol.CAP_M02S_BOTH_REQUIRED, HeyCyanGateState.capabilityByte)
        assertEquals(true, HeyCyanGateState.deviceAuthOk)
        assertEquals(true, HeyCyanGateState.bindOk)
        assertEquals(OfflineUnlockResult.SUCCESS, HeyCyanGateState.lastUnlockResult)

         
        assertEquals(OfflineUnlockResult.ALREADY_UNLOCKED, controller.onHeyCyanConnected())
    }

    @Test
    fun preAuthUnitIsLeftUntouched() = runBlocking {
        val glasses = SimulatedHeyCyanGlasses(capabilityByte = 0x00)
        val result = controllerFor(glasses).onHeyCyanConnected()
        assertEquals(OfflineUnlockResult.NOT_REQUIRED, result)
    }

    @Test
    fun disabledDoesNothing() = runBlocking {
        val glasses = SimulatedHeyCyanGlasses(userPressesFrontButton = true)
        val controller = controllerFor(glasses).also { it.enabled = false }
        assertEquals(OfflineUnlockResult.DISABLED, controller.onHeyCyanConnected())
    }

    @Test
    fun gatedNakRunsUnlockAndRetriesCommandOnce() = runBlocking {
        val glasses = SimulatedHeyCyanGlasses(userPressesFrontButton = true)
        val controller = controllerFor(glasses)
        var retries = 0

        val result = controller.onGatedNak(cmdId = 0x41, retry = { retries++ })
        assertEquals(OfflineUnlockResult.SUCCESS, result)
        assertEquals(1, retries)
        assertEquals(0x41, HeyCyanGateState.lastNakCommand)
    }

    @Test
    fun gatedNakDoesNotRetryOnFailure() = runBlocking {
         
        val glasses = SimulatedHeyCyanGlasses(bindStatus = HeyCyanAuthProtocol.BIND_STATUS_BOUND_OTHER)
        val controller = controllerFor(glasses)
        var retries = 0

        val result = controller.onGatedNak(cmdId = 0x45, retry = { retries++ })
        assertEquals(OfflineUnlockResult.BOUND_TO_OTHER, result)
        assertEquals(0, retries)
        assertEquals(0x45, HeyCyanGateState.lastNakCommand)
    }
}
