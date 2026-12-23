package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyGlassesFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCandidate
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCheck
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareOrigin
import com.fersaiyan.cyanbridge.shared.ota.HeyCyanBluetoothUpdate.Result
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class HeyCyanBluetoothUpdateTest {
    private val image = ByteArray(2_500) { (it * 13).toByte() }

    private class FakePort : HeyCyanDfuPort {
        val calls = mutableListOf<String>()
        val received = mutableListOf<Byte>()
        var failAt: String? = null
        var dropAfter: String? = null
        override var isConnected = true

        private fun answer(call: String): DfuReply {
            calls += call
            if (call == dropAfter) isConnected = false
            return if (call == failAt) DfuReply.Failed("no answer") else DfuReply.Ok
        }

        override suspend fun start() = answer("start")
        override suspend fun describeImage(size: Int, checksum: Int, crc16: Int) = answer("describe $size $checksum $crc16")
        override suspend fun sendBlock(number: Int, block: ByteArray): DfuReply {
            received += block.toList()
            return answer("block $number")
        }
        override suspend fun verify() = answer("verify")
        override suspend fun activate() = answer("activate")
    }

    @Test
    fun theImageIsSentInOrderAndActivatedLast() = runTest {
        val port = FakePort()
        val progress = mutableListOf<Int>()
        assertEquals(Result.Activated, HeyCyanBluetoothUpdate(port).send(image, { false }, progress::add))
        assertEquals("start", port.calls.first())
        assertEquals(listOf("block 1", "block 2", "block 3", "verify", "activate"), port.calls.drop(2))
        assertContentEquals(image, port.received.toByteArray())
        assertEquals(listOf(40, 81, 100), progress)
        // Known answers for "123456789": CRC-16/MODBUS 0x4B37; the byte sum is 477.
        assertEquals(0x4B37, HeyCyanBluetoothUpdate.crc16Modbus("123456789".encodeToByteArray()))
        assertEquals(477, HeyCyanBluetoothUpdate.checksum("123456789".encodeToByteArray()))
    }

    @Test
    fun anyRefusalOrLostLinkStopsBeforeActivation() = runTest {
        for (step in listOf("start", "block 2", "verify")) {
            val refused = FakePort().apply { failAt = step }
            assertIs<Result.Failed>(HeyCyanBluetoothUpdate(refused).send(image, { false }) {}, step)
            assertEquals(step, refused.calls.last(), "nothing follows a refused $step, and it is not repeated")
            val dropped = FakePort().apply { dropAfter = step }
            assertIs<Result.Failed>(HeyCyanBluetoothUpdate(dropped).send(image, { false }) {}, step)
            assertEquals(step, dropped.calls.last())
        }
    }

    @Test
    fun stoppingNeverActivatesAndAnUnclearActivationIsUnknown() = runTest {
        val port = FakePort()
        assertEquals(Result.Cancelled, HeyCyanBluetoothUpdate(port).send(image, { port.calls.size >= 3 }) {})
        assertTrue(port.calls.none { it == "verify" || it == "activate" })
        assertEquals(Result.Unknown, HeyCyanBluetoothUpdate(FakePort().apply { failAt = "activate" }).send(image, { false }) {})
        assertIs<Result.Failed>(HeyCyanBluetoothUpdate(FakePort()).send(ByteArray(0), { false }) {})
    }

    @Test
    fun onlyAnImageForExactlyTheInstalledFirmwareIsAccepted() {
        val glasses = FamilyGlassesFirmware(CustomizationFamily.HEYCYAN, "A02S_V2.0", "A02S_2.00.20_261015", 80)
        fun check(name: String = "fw.bin", origin: FirmwareOrigin = FirmwareOrigin.BUNDLE, base: String? = "A02S_2.00.20_261015", bytes: ByteArray = image) =
            HeyCyanBluetoothUpdate.check(FirmwareCandidate(CustomizationFamily.HEYCYAN, name, bytes, "", origin, base, "x"), glasses)
        assertIs<FirmwareCheck.Accepted>(check())
        assertIs<FirmwareCheck.Accepted>(check(origin = FirmwareOrigin.OFFICIAL))
        assertIs<FirmwareCheck.Refused>(check(base = "A02S_2.00.19_250101"))
        assertIs<FirmwareCheck.Refused>(check(base = null))
        assertIs<FirmwareCheck.Refused>(check(origin = FirmwareOrigin.FILE))
        assertIs<FirmwareCheck.Refused>(check(name = "fw.swu"))
        assertIs<FirmwareCheck.Refused>(check(bytes = ByteArray(0)))
    }
}
