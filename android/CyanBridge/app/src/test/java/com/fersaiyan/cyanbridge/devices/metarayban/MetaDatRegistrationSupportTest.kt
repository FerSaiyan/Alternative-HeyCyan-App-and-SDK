package com.fersaiyan.cyanbridge.devices.metarayban

import com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.RegistrationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MetaDatRegistrationSupportTest {
    private val refused = "registration: Registration process failed for an unspecified reason"
    private val stall = "registration: Meta AI returned without finishing registration (still REGISTERING after 20 s)"

    /** Only a Register that Meta AI refused outside Developer Mode is an invite problem (support reports 2.3.0+). */
    @Test
    fun accessStates() {
        data class Case(
            val label: String,
            val state: RegistrationState,
            val readiness: MetaDatReadiness,
            val lastError: String? = null,
            val rejected: Boolean = false,
            val stalled: Boolean = false,
            val expected: MetaAccessState,
        )
        listOf(
            Case("UNAVAILABLE before Register, no bond", RegistrationState.UNAVAILABLE, readiness(0, developer = false), expected = MetaAccessState.NEEDS_SETUP),
            Case("UNAVAILABLE before Register, bonded", RegistrationState.UNAVAILABLE, readiness(1, developer = false), expected = MetaAccessState.NEEDS_SETUP),
            Case("Bluetooth off", RegistrationState.UNAVAILABLE, readiness(1, developer = false, bluetoothEnabled = false), expected = MetaAccessState.NEEDS_SETUP),
            Case("refused, invite path", RegistrationState.AVAILABLE, readiness(1, developer = false), refused, rejected = true, expected = MetaAccessState.NEEDS_META_INVITE),
            Case("refused, Developer Mode chosen", RegistrationState.AVAILABLE, readiness(1, developer = false, chosen = true), refused, rejected = true, expected = MetaAccessState.FAILED),
            Case("explicit SDK error", RegistrationState.UNAVAILABLE, readiness(1, developer = false), "registration: SDK failure 42", expected = MetaAccessState.FAILED),
            Case("stream error while registered", RegistrationState.REGISTERED, readiness(1), "cameraPermission: All discovered devices are powered off or disconnected", expected = MetaAccessState.READY),
            Case("Meta AI still open", RegistrationState.REGISTERING, readiness(1), expected = MetaAccessState.READY),
            Case("stalled REGISTERING", RegistrationState.REGISTERING, readiness(1), stall, stalled = true, expected = MetaAccessState.FAILED),
        ).forEach { case ->
            val actual = resolveMetaAccessState(true, case.state, case.readiness, case.lastError, case.rejected, case.stalled)
            assertEquals(case.label, case.expected, actual)
        }
    }

    @Test
    fun setupGuidance() {
        data class Case(
            val label: String,
            val state: RegistrationState,
            val readiness: MetaDatReadiness,
            val devices: Int = 0,
            val rejected: Boolean = false,
            val stalled: Boolean = false,
            /** Null: no guidance. */
            val contains: String?,
            val absent: String? = null,
        )
        val pairInMetaAi = "No Meta glasses are paired with this phone"
        val datBlind = "Meta DAT does not see the paired glasses yet"
        val beta = "https://cyanbridgelabs.com/beta"
        listOf(
            Case("no bond, invite build", RegistrationState.UNAVAILABLE, readiness(0, developer = false), contains = pairInMetaAi),
            Case("no bond, developer build", RegistrationState.UNAVAILABLE, readiness(0), contains = pairInMetaAi),
            // log_mx5h9t7v: the bond's cached service list lacked the Meta service; only the name matched.
            Case("bonded by name only", RegistrationState.UNAVAILABLE, readiness(1, byNameOnly = 1), contains = "seem paired"),
            Case("one bond seen by service", RegistrationState.UNAVAILABLE, readiness(2, byNameOnly = 1), contains = datBlind),
            Case("refused, invite path", RegistrationState.AVAILABLE, readiness(1, developer = false), rejected = true, contains = beta),
            Case("refused, Developer Mode chosen", RegistrationState.AVAILABLE, readiness(1, developer = false, chosen = true),
                rejected = true, contains = "Developer Mode is on", absent = beta),
            Case("registered, no device", RegistrationState.REGISTERED, readiness(1), contains = "powered, unfolded, and connected there"),
            Case("registered with a device", RegistrationState.REGISTERED, readiness(1), devices = 1, contains = null),
            // log_mx18ud6b: Meta AI came back after ~4 s and DAT stayed REGISTERING.
            Case("stalled REGISTERING", RegistrationState.REGISTERING, readiness(1), stalled = true, contains = "tap Register again"),
        ).forEach { case ->
            val guidance = metaDatSetupGuidance(case.state, case.devices, case.readiness, case.rejected, case.stalled)
            if (case.contains == null) assertNull(case.label, guidance)
            else assertTrue("${case.label}: $guidance", guidance.orEmpty().contains(case.contains))
            case.absent?.let { assertFalse(case.label, guidance.orEmpty().contains(it)) }
            assertFalse(case.label, guidance.orEmpty().contains("not currently enabled"))
        }
    }

    private fun readiness(
        bonded: Int,
        developer: Boolean = true,
        bluetoothEnabled: Boolean = true,
        chosen: Boolean = false,
        byNameOnly: Int = 0,
    ) = MetaDatReadiness(
        metaAiInstalled = true,
        bluetoothPermissionGranted = true,
        bluetoothEnabled = bluetoothEnabled,
        bondedDeviceCount = bonded,
        bondedMetaDeviceCount = bonded,
        developerConfiguration = developer,
        developerModeChosen = chosen,
        bondedMetaByNameOnly = byNameOnly,
    )
}
