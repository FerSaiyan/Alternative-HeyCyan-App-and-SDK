package com.fersaiyan.cyanbridge.shared.devices

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.customization.CustomizationJobRequest
import com.fersaiyan.cyanbridge.shared.customization.CustomizationJson
import com.fersaiyan.cyanbridge.shared.customization.GlassesFirmwareInfo
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueDeviceInfo
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueFrame
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueProtocol
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyOtaBlocker
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsProtocol
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaEvent
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaMachine
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaUiState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class GlassesIdentityTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    // ── EyeVue ──

    @Test
    fun eyeVueDeviceInfoCarriesBluetoothAndCameraVersions() {
        val frame = EyevueFrame(EyevueProtocol.CMD_GET_DEVICE_INFO, bytes(1, 4, 3, 1, 3, 7, 2))
        assertEquals(EyevueDeviceInfo("1.4.3", "1.3.7", 2), EyevueProtocol.parseDeviceInfo(frame))
    }

    @Test
    fun eyeVueDeviceInfoWithoutACameraVersionReportsNull() {
        val frame = EyevueFrame(EyevueProtocol.CMD_GET_DEVICE_INFO, bytes(1, 3, 6, 0, 0, 0, 2))
        assertEquals(EyevueDeviceInfo("1.3.6", null, 2), EyevueProtocol.parseDeviceInfo(frame))
    }

    @Test
    fun eyeVueDeviceInfoIgnoresOtherAndShortFrames() {
        assertNull(EyevueProtocol.parseDeviceInfo(EyevueFrame(EyevueProtocol.CMD_GET_CUSTOMER, bytes(1, 3, 6, 1, 3, 6, 2))))
        assertNull(EyevueProtocol.parseDeviceInfo(EyevueFrame(EyevueProtocol.CMD_GET_DEVICE_INFO, bytes(1, 3, 6))))
        assertNull(EyevueProtocol.parseDeviceInfo(EyevueFrame(EyevueProtocol.CMD_GET_DEVICE_INFO, bytes(0, 0, 0, 1, 3, 6, 2))))
    }

    @Test
    fun eyeVueModelCodeIsProjectPlusCustomerFromTheCustomerReply() {
        val payload = "S3".encodeToByteArray() + ByteArray(2) + "Q1".encodeToByteArray() + ByteArray(2)
        val customer = EyevueProtocol.parseCustomer(EyevueFrame(EyevueProtocol.CMD_RECEIVE_CUSTOMER, payload))!!
        assertEquals("S3Q1", GlassesIdentity.eyevueModelCode(customer.project, customer.customer))
        assertEquals("S3CY02", GlassesIdentity.eyevueModelCode("S3", "CY02"))
        // Half a code is no code.
        assertNull(GlassesIdentity.eyevueModelCode("S3", ""))
        assertNull(GlassesIdentity.eyevueModelCode(null, "CY02"))
    }

    // ── TuneBuds ──

    /** Manufacturer data of company 0x475A as Android returns it (company id stripped), like the glasses build it. */
    private fun tuneBudsAdvert(project: Int): ByteArray {
        val data = ByteArray(13)
        data[0] = 2
        val address = bytes(0xFA, 0x00, 0x11, 0x15, 0xA1, 0x7B)
        for (i in 0 until 6) data[3 + i] = (address[i].toInt() xor 0xAD).toByte()
        data[10] = (project shr 8).toByte()
        data[11] = project.toByte()
        return data
    }

    @Test
    fun tuneBudsProjectIdIsAdvertBytesTenAndElevenAsHex() {
        val advert = tuneBudsAdvert(0x562E)
        assertEquals("562E", TuneBudsProtocol.projectIdFromAdvert(advert))
        assertEquals("FA:00:11:15:A1:7B", TuneBudsProtocol.deriveClassicAddress(advert), "same advert, same layout as the address")
        assertEquals("5606", TuneBudsProtocol.projectIdFromAdvert(tuneBudsAdvert(0x5606)))
    }

    @Test
    fun tuneBudsProjectIdIsNullWhenTheAdvertDoesNotCarryOne() {
        assertNull(TuneBudsProtocol.projectIdFromAdvert(ByteArray(9)))
        assertNull(TuneBudsProtocol.projectIdFromAdvert(tuneBudsAdvert(0x0000)))
        assertNull(TuneBudsProtocol.projectIdFromAdvert(tuneBudsAdvert(0xFFFF)))
    }

    @Test
    fun tuneBudsCoprocessorTypesMapToWireTokens() {
        assertEquals("none", GlassesIdentity.tuneBudsCoprocessor(0))
        assertEquals("v821", GlassesIdentity.tuneBudsCoprocessor(1))
        assertEquals("txw", GlassesIdentity.tuneBudsCoprocessor(2))
        assertEquals("realtek", GlassesIdentity.tuneBudsCoprocessor(3))
        assertNull(GlassesIdentity.tuneBudsCoprocessor(9), "an unknown type is not guessed")
        assertNull(GlassesIdentity.tuneBudsCoprocessor(null))
    }

    // ── Field rules ──

    @Test
    fun malformedValuesBecomeNull() {
        assertEquals("AM01G1_V9.2", GlassesIdentity.modelCode(" am01g1_v9.2 "))
        assertNull(GlassesIdentity.modelCode("S3 CY02"))
        assertNull(GlassesIdentity.modelCode(""))
        assertEquals("E1769", GlassesIdentity.modelString("E1769"))
        assertNull(GlassesIdentity.modelString("E1769\u0000"))
        assertEquals("V821-1.0", GlassesIdentity.version("V821-1.0"))
        assertNull(GlassesIdentity.version("1.0 beta"))
    }

    // ── Request payload ──

    private fun request(glasses: GlassesFirmwareInfo) = CustomizationJobRequest(
        glasses = glasses,
        wakePhrase = null,
        wakeLanguage = null,
        wakeSampleCount = null,
        toneSlots = listOf("power_on"),
        disableLedFlash = false,
        muteShutter = false,
        consentVersion = "2026-11-17",
        acceptedRiskText = "Experimental firmware",
    )

    @Test
    fun eyeVueRequestCarriesTheModelCodeAndCameraVersion() {
        val glasses = GlassesFirmwareInfo(
            family = CustomizationFamily.EYEVUE,
            model = "S3_C1",
            bleHardwareVersion = "S3CY02",
            bleFirmwareVersion = "1.3.6",
            wifiFirmwareVersion = "1.3.6",
            unitMac = "A4:C1:38:0B:5E:7F",
            identity = GlassesIdentity(deviceModelCode = "S3CY02", cameraVersion = "1.3.6"),
        )
        val body = Json.parseToJsonElement(CustomizationJson.jobRequestBody(request(glasses))).jsonObject
        assertEquals("S3CY02", body["device_model_code"]!!.jsonPrimitive.content)
        assertEquals("1.3.6", body["camera_version"]!!.jsonPrimitive.content)
        assertEquals("1.3.6", body["wifi_firmware_version"]!!.jsonPrimitive.content)
        assertEquals("A4:C1:38:0B:5E:7F", body["unitMac"]!!.jsonPrimitive.content)
        assertFalse("model_string" in body, "unknown fields are left out, not guessed")
        assertFalse("coprocessor" in body)
        assertEquals("EyeVue S3_C1 (S3CY02) · BLE 1.3.6 · Wi-Fi 1.3.6", glasses.label)
    }

    @Test
    fun tuneBudsRequestCarriesProjectIdModelStringAndCoprocessor() {
        val glasses = GlassesFirmwareInfo(
            family = CustomizationFamily.TUNEBUDS,
            model = "E1769",
            bleHardwareVersion = "E1769",
            bleFirmwareVersion = "0.1.0.6",
            wifiFirmwareVersion = "V821-1.0",
            unitMac = "FA:00:11:15:A1:7B",
            identity = GlassesIdentity(deviceModelCode = "562E", modelString = "E1769", cameraVersion = "V821-1.0", coprocessor = "v821"),
        )
        val body = Json.parseToJsonElement(CustomizationJson.jobRequestBody(request(glasses))).jsonObject
        assertEquals("562E", body["device_model_code"]!!.jsonPrimitive.content)
        assertEquals("E1769", body["model_string"]!!.jsonPrimitive.content)
        assertEquals("V821-1.0", body["camera_version"]!!.jsonPrimitive.content)
        assertEquals("v821", body["coprocessor"]!!.jsonPrimitive.content)
    }

    @Test
    fun requestWithoutIdentityLeavesTheFieldsOut() {
        val glasses = GlassesFirmwareInfo(CustomizationFamily.HEYCYAN, "W610", "AM01G1_V9.2", "2.0.1", "WIFIAM01G1_V9.2", "1.2.3")
        val body = Json.parseToJsonElement(CustomizationJson.jobRequestBody(request(glasses))).jsonObject
        listOf("device_model_code", "model_string", "camera_version", "coprocessor").forEach { assertFalse(it in body, it) }
    }

    // ── Device info section ──

    @Test
    fun firmwareSectionKeepsTheLastReportedIdentity() {
        val identity = GlassesIdentity(deviceModelCode = "562E", cameraVersion = "V821-1.0", coprocessor = "v821")
        var state = FamilyOtaUiState(CustomizationFamily.TUNEBUDS)
        state = FamilyOtaMachine.reduce(state, FamilyOtaEvent.Refreshed("0.1.0.6", "E1769", 80, emptySet(), identity))
        assertEquals(identity, state.identity)
        state = FamilyOtaMachine.reduce(state, FamilyOtaEvent.Refreshed(blockers = setOf(FamilyOtaBlocker.NOT_CONNECTED)))
        assertEquals(identity, state.identity, "a refresh without a reading keeps what was shown")
    }
}
