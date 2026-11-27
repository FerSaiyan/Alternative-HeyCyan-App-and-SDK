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
            HeyCyanOfflineAuthCoordinator(isEnabled = { true }, transportFactory = { prompt -> Prompting(glasses, prompt) }, legacyDeviceAuthAllowed = true)
        },
    )

     
    private class Prompting(
        private val glasses: SimulatedHeyCyanGlasses,
        private val prompt: () -> Unit,
    ) : GlassesAuthTransport by glasses {
        override fun onPromptFrontButton() {
            prompt()
            glasses.onPromptFrontButton()
        }
    }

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

     



    @Test
    fun concurrentTriggerIsSilent() = runBlocking {
        val controller = controllerFor(SimulatedHeyCyanGlasses(userPressesFrontButton = true))
        val reported = mutableListOf<OfflineUnlockResult>()
        var nested: OfflineUnlockResult? = null
        var nestedRetries = 0

        val result = controller.onGatedNak(
            cmdId = 0x41,
            prompt = {
                nested = runBlocking {
                    controller.onGatedNak(cmdId = 0x41, onResult = { reported += it }, retry = { nestedRetries++ })
                }
            },
            onResult = { reported += it },
        )
        assertEquals(OfflineUnlockResult.SUCCESS, result)
        assertEquals(OfflineUnlockResult.IN_PROGRESS, nested)
        assertEquals(listOf(OfflineUnlockResult.SUCCESS), reported)
        assertEquals(0, nestedRetries)
    }

     
    @Test
    fun missedPressStopsBackgroundRepromptsUntilUserActionOrReconnect() = runBlocking {
        val controller = controllerFor(SimulatedHeyCyanGlasses(userPressesFrontButton = false))
        var prompts = 0

        assertEquals(OfflineUnlockResult.BIND_REJECTED, controller.onGatedNak(cmdId = 0x41, prompt = { prompts++ }))
        assertEquals(OfflineUnlockResult.BIND_REJECTED, controller.onGatedNak(cmdId = 0x41, prompt = { prompts++ }))
        assertEquals(1, prompts)

        controller.allowRetryAfterMissedPress()  
        controller.onGatedNak(cmdId = 0x41, prompt = { prompts++ })
        assertEquals(2, prompts)

        controller.onConnectionReset()  
        controller.onGatedNak(cmdId = 0x41, prompt = { prompts++ })
        assertEquals(3, prompts)
    }

     
    private class Counting(private val glasses: SimulatedHeyCyanGlasses) : GlassesAuthTransport by glasses {
        var capabilityQueries = 0
        override suspend fun send(frame: ByteArray): AuthResponse {
            if (HeyCyanAuthProtocol.parseBcFrame(frame)?.opcode == HeyCyanAuthProtocol.CMD_CAPABILITY) capabilityQueries++
            return glasses.send(frame)
        }
    }

    private fun appController(transport: GlassesAuthTransport, serverResult: OfflineUnlockResult? = null): HeyCyanGateController {
        val serverStep: (suspend () -> OfflineUnlockResult)? = serverResult?.let { r -> suspend { r } }
        return HeyCyanGateController(
            coordinatorFactory = {
                HeyCyanOfflineAuthCoordinator(
                    isEnabled = { true },
                    transportFactory = { transport },
                    serverDeviceAuthFactory = { serverStep },
                )
            },
        )
    }

    @Test
    fun unitNeedingActivationIsReportedOnceNotOnEveryBackgroundRefusal() = runBlocking {
        val transport = Counting(SimulatedHeyCyanGlasses())
        val controller = appController(transport)
        controller.onConnectionReset()
        val shown = mutableListOf<OfflineUnlockResult>()

        assertEquals(OfflineUnlockResult.ACTIVATION_UNAVAILABLE, controller.onHeyCyanConnected(onResult = { shown += it }))
         
        repeat(5) {
            assertEquals(
                OfflineUnlockResult.ACTIVATION_UNAVAILABLE,
                controller.onGatedNak(cmdId = 0x41, onResult = { shown += it }),
            )
        }
        assertEquals(listOf(OfflineUnlockResult.ACTIVATION_UNAVAILABLE), shown)
        assertEquals(1, transport.capabilityQueries)

         
        controller.allowRetryAfterMissedPress()
        repeat(3) { controller.onGatedNak(cmdId = 0x41, onResult = { shown += it }) }
        assertEquals(2, shown.size)
        assertEquals(1, transport.capabilityQueries)
    }

    @Test
    fun refusedTicketStopsRetriesUntilAUserAction() = runBlocking {
        val transport = Counting(SimulatedHeyCyanGlasses())
        val controller = appController(transport, serverResult = OfflineUnlockResult.AUTH_FAILED)
        controller.onConnectionReset()

        assertEquals(OfflineUnlockResult.AUTH_FAILED, controller.onHeyCyanConnected())
        repeat(4) { assertEquals(OfflineUnlockResult.AUTH_FAILED, controller.onGatedNak(cmdId = 0x41)) }
        assertEquals("no re-run on background refusals", 1, transport.capabilityQueries)

         
        controller.allowRetryAfterMissedPress()
        controller.onGatedNak(cmdId = 0x41)
        assertEquals(2, transport.capabilityQueries)
    }

    @Test
    fun newConnectionClearsTheSettledResult() = runBlocking {
        val transport = Counting(SimulatedHeyCyanGlasses())
        val controller = appController(transport)
        controller.onConnectionReset()
        controller.onHeyCyanConnected()
        controller.onConnectionReset()
        controller.onHeyCyanConnected()
        assertEquals(2, transport.capabilityQueries)
    }

     
    @Test
    fun unansweredCapabilityQueryAtConnectShowsNothing() = runBlocking {
        val silent = object : GlassesAuthTransport {
            override fun isConnected() = true
            override suspend fun send(frame: ByteArray): AuthResponse = error("Timed out waiting for 6000 ms")
        }
        val controller = appController(silent)
        controller.onConnectionReset()
        val shown = mutableListOf<OfflineUnlockResult>()
        assertEquals(OfflineUnlockResult.TRANSPORT_ERROR, controller.onHeyCyanConnected(onResult = { shown += it }))
        assertTrue("no popup for an inconclusive connect-time check", shown.isEmpty())
    }
}

