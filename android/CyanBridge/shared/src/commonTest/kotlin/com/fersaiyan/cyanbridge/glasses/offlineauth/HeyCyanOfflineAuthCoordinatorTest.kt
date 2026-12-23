package com.fersaiyan.cyanbridge.glasses.offlineauth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * The opt-in gate: disabled by default (unchanged shared-branch behavior) vs enabled unlock.
 */
class HeyCyanOfflineAuthCoordinatorTest {

    @Test
    fun disabledByDefaultDoesNothing() = runTest {
        val glasses = SimulatedHeyCyanGlasses()
        val coordinator = HeyCyanOfflineAuthCoordinator(
            isEnabled = { false },
            transportFactory = { glasses },
            legacyDeviceAuthAllowed = true,
        )
        assertEquals(OfflineUnlockResult.DISABLED, coordinator.attemptOfflineUnlock())
        assertFalse(glasses.requestCameraCapture(), "nothing sent while disabled")
    }

    @Test
    fun enabledRunsUnlockAndFlipsGate() = runTest {
        val glasses = SimulatedHeyCyanGlasses(userPressesFrontButton = true)
        val coordinator = HeyCyanOfflineAuthCoordinator(
            isEnabled = { true },
            transportFactory = { glasses },
            legacyDeviceAuthAllowed = true,
        )
        assertFalse(glasses.requestCameraCapture())
        val result = coordinator.attemptOfflineUnlock(onPromptFrontButton = { })
        assertEquals(OfflineUnlockResult.SUCCESS, result)
        assertTrue(glasses.requestCameraCapture())
    }
}
