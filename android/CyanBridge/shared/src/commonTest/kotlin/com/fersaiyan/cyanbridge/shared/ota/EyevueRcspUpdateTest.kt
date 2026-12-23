package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.devices.eyevue.JieliRcsp
import com.fersaiyan.cyanbridge.shared.devices.eyevue.RcspPacket
import com.fersaiyan.cyanbridge.shared.devices.eyevue.RcspParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The iPhone's EyeVue transfer against simulated glasses that behave badly in every way we can think of. */
class EyevueRcspUpdateTest {
    private val image = ByteArray(9_000) { (it * 31).toByte() }
    private val events = mutableListOf<EyevueRcspUpdate.Event>()

    private suspend fun install(glasses: FakeGlasses, target: String? = "1.3.6", cancel: () -> Boolean = { false }) =
        EyevueRcspUpdate(glasses, Random(5)).install(image, target, cancel, events::add)

    @Test
    fun anUpdateSendsTheWholeImageAndNeedsTheNewVersionToSucceed() = runTest {
        val glasses = FakeGlasses(image)
        val info = EyevueRcspUpdate(glasses, Random(3)).readInfo()
        assertEquals("1.3.5.0", info?.version)
        assertEquals(0, glasses.updatesEntered, "reading the version changes nothing")

        assertEquals(FirmwareInstallOutcome.Installed("1.3.6"), install(glasses))
        assertContentEquals(image, glasses.received)
        assertEquals(2, glasses.authentications, "once per link: the read and the update share the first")
        assertTrue(events.filterIsInstance<EyevueRcspUpdate.Event.Sending>().all { it.cancelable })
        assertNull(glasses.onBytes, "the listener is given back")
    }

    @Test
    fun aRestartIntoTheOldFirmwareIsNotASuccess() = runTest {
        val glasses = FakeGlasses(image).apply { versionAfter = 0x1350 }
        assertTrue(assertIs<FirmwareInstallOutcome.Failed>(install(glasses)).detail.contains("still report firmware 1.3.5"))
    }

    @Test
    fun glassesThatDoNotComeBackAreUnconfirmedAndNothingIsSentAgain() = runTest {
        val glasses = FakeGlasses(image).apply { returnsAfterReboot = false }
        assertEquals(FirmwareInstallOutcome.Unconfirmed, install(glasses))
        assertEquals(1, glasses.updatesEntered)
        assertEquals(EyevueRcspUpdate.REOPEN_ATTEMPTS, glasses.reopenAttempts)
    }

    @Test
    fun aLinkLostInTheMiddleGoesOnWhereTheGlassesAsk() = runTest {
        val glasses = FakeGlasses(image).apply { dropAtBlocks += 5 }
        assertEquals(FirmwareInstallOutcome.Installed("1.3.6"), install(glasses))
        assertContentEquals(image, glasses.received)
        assertEquals(listOf(0, 1600), glasses.startedAt, "the glasses named the block to go on with")
    }

    @Test
    fun aLinkThatKeepsBreakingEndsTheUpdate() = runTest {
        val glasses = FakeGlasses(image).apply { dropAtBlocks += (1..40) }
        assertTrue(assertIs<FirmwareInstallOutcome.Failed>(install(glasses)).detail.contains("link was lost 4 times"))
    }

    @Test
    fun glassesThatFallSilentAreReleasedWithTheExitCommand() = runTest {
        val glasses = FakeGlasses(image).apply { silentAtBlock = 4 }
        assertTrue(assertIs<FirmwareInstallOutcome.Failed>(install(glasses)).detail.contains("stopped answering"))
        assertEquals(1, glasses.exits)
        assertEquals(1, glasses.updatesEntered, "no second try")
    }

    @Test
    fun aRequestOutsideTheFileEndsTheUpdate() = runTest {
        val glasses = FakeGlasses(image).apply { badOffsetAtBlock = 3 }
        assertTrue(assertIs<FirmwareInstallOutcome.Failed>(install(glasses)).detail.contains("out of range"))
        val wild = FakeGlasses(image).apply { headerOffset = 0x7FFFFFF0 }
        assertIs<FirmwareInstallOutcome.Failed>(install(wild))
        assertEquals(0, wild.updatesEntered)
    }

    @Test
    fun refusalsKeepAndroidsWords() = runTest {
        mapOf(1 to "battery is too low", 2 to "damaged or not for them", 3 to "already run this firmware", 5 to "not in charging bin").forEach { (code, words) ->
            val glasses = FakeGlasses(image).apply { inquiryCode = code }
            assertTrue(assertIs<FirmwareInstallOutcome.Failed>(install(glasses)).detail.contains(words), "code $code")
            assertEquals(0, glasses.updatesEntered)
        }
        val rejected = FakeGlasses(image).apply { resultCode = 1 }
        assertTrue(assertIs<FirmwareInstallOutcome.Failed>(install(rejected)).detail.contains("data verification failure"))
        assertEquals(0, rejected.reboots, "a rejected image is never started")
    }

    @Test
    fun stoppingEndsADualBankTransferButNeverASingleBankOne() = runTest {
        val dual = FakeGlasses(image)
        assertEquals(FirmwareInstallOutcome.Cancelled, install(dual) { dual.blocks >= 4 })
        assertEquals(1, dual.exits)
        assertEquals(0, dual.reboots)

        events.clear()
        val single = FakeGlasses(image).apply { doubleBackup = false }
        assertEquals(FirmwareInstallOutcome.Installed("1.3.6"), install(single) { single.blocks >= 4 })
        assertEquals(0, single.exits)
        assertTrue(events.filterIsInstance<EyevueRcspUpdate.Event.Sending>().none { it.cancelable })
    }

    /** Glasses with room for one firmware restart into an update mode first; stopping there would leave them without any. */
    @Test
    fun aStopRequestedDuringTheRestartIntoTheUpdateModeIsIgnored() = runTest {
        val glasses = FakeGlasses(image).apply {
            doubleBackup = false
            restartsToUpdate = true
        }
        assertEquals(FirmwareInstallOutcome.Installed("1.3.6"), install(glasses) { glasses.inUpdateMode })
        assertContentEquals(image, glasses.received)
        assertEquals(listOf(EyevueRcspUpdate.Event.Restarting, EyevueRcspUpdate.Event.Restarting), events.filter { it is EyevueRcspUpdate.Event.Restarting })
    }

    /** iOS freezes a backgrounded app; when it runs again the glasses have given up. */
    @Test
    fun cancellingTheAppsWorkStillReleasesTheGlasses() = runTest {
        val glasses = FakeGlasses(image).apply { silentAtBlock = 4 }
        val job = launch { install(glasses) }
        delay(1_000L)
        job.cancel()
        job.join()
        assertEquals(1, glasses.exits)
    }

    @Test
    fun glassesWithoutTheServiceOrWithoutAnswersReportNothing() = runTest {
        assertNull(EyevueRcspUpdate(FakeGlasses(image).apply { hasService = false }).readInfo())
        assertNull(EyevueRcspUpdate(FakeGlasses(image).apply { answers = false }).readInfo())
        assertIs<FirmwareInstallOutcome.Failed>(install(FakeGlasses(image).apply { answers = false }))
    }

    private class FakeGlasses(private val image: ByteArray) : RcspLink {
        var versionAfter = 0x1360
        var returnsAfterReboot = true
        val dropAtBlocks = mutableSetOf<Int>()
        var silentAtBlock = -1
        var badOffsetAtBlock = -1
        var headerOffset = 0
        var inquiryCode = 0
        var resultCode = 0
        var doubleBackup = true
        var restartsToUpdate = false
        var inUpdateMode = false
        var hasService = true
        var answers = true

        val received = ByteArray(image.size)
        val startedAt = mutableListOf<Int>()
        var authentications = 0
        var updatesEntered = 0
        var exits = 0
        var reboots = 0
        var blocks = 0
        var reopenAttempts = 0

        private var version = 0x1350
        private var stage = 0
        private var parser = RcspParser()
        private var sn = 0x40
        private var next = 0
        private var confirmed = 0
        private var rebooting = false
        private val challenge = byteArrayOf(0) + ByteArray(16) { (it * 7 + 1).toByte() }

        override var isConnected = true
        override var authenticated = false
        override var onBytes: ((ByteArray) -> Unit)? = null

        override suspend fun enable() = hasService

        override suspend fun reopen(): Boolean {
            reopenAttempts++
            if (rebooting && !returnsAfterReboot) return false
            if (rebooting) version = versionAfter
            rebooting = false
            isConnected = true
            authenticated = false
            stage = 0
            parser = RcspParser()
            return true
        }

        private fun drop() {
            isConnected = false
            authenticated = false
        }

        override suspend fun write(data: ByteArray): Boolean {
            if (!isConnected) return false
            if (!answers) return true
            val replies = if (stage < 3) authenticate(data) else parser.feed(data).flatMap(::onPacket)
            replies.forEach { onBytes?.invoke(it) }
            return true
        }

        private fun authenticate(data: ByteArray): List<ByteArray> = when {
            stage == 0 && data.size == 17 -> listOf(JieliRcsp.authResponse(data)).also { stage = 1 }
            stage == 1 && data.contentEquals(JieliRcsp.AUTH_OK) -> listOf(challenge).also { stage = 2 }
            stage == 2 && data.contentEquals(JieliRcsp.authResponse(challenge)) -> {
                stage = 3
                authentications++
                listOf(JieliRcsp.AUTH_OK)
            }
            else -> emptyList()
        }

        private fun onPacket(p: RcspPacket): List<ByteArray> {
            if (!p.isCommand) {
                if (p.opcode != JieliRcsp.OP_E5_BLOCK || p.payload.isEmpty()) return emptyList()
                p.payload.copyInto(received, next - p.payload.size)
                confirmed = next
                return requestNext()
            }
            fun respond(vararg payload: Int) = JieliRcsp.encode(
                RcspPacket(p.opcode, ByteArray(payload.size) { payload[it].toByte() }, isCommand = false, hasResponse = false, sn = p.sn),
            )
            return when (p.opcode) {
                JieliRcsp.OP_GET_TARGET_INFO ->
                    listOf(respond(3, 5, version shr 8, version, 3, 8, if (doubleBackup) 1 else 0, 0, 2, 9, if (doubleBackup || (restartsToUpdate && !inUpdateMode)) 0 else 1))
                JieliRcsp.OP_E1_FILE_INFO_OFFSET ->
                    listOf(respond(headerOffset ushr 24, headerOffset ushr 16, headerOffset ushr 8, headerOffset, 0, 0x40))
                JieliRcsp.OP_E2_INQUIRE_CAN_UPDATE -> listOf(respond(inquiryCode))
                JieliRcsp.OP_E3_ENTER_UPDATE -> {
                    updatesEntered++
                    next = confirmed
                    startedAt += next
                    listOf(respond(0), command(JieliRcsp.OP_E8_CONTENT_SIZE, 0, 0, image.size shr 8, image.size)) + requestNext()
                }
                JieliRcsp.OP_SWITCH_COMM_WAY -> listOf(respond(0)).also {
                    inUpdateMode = true
                    drop()
                }
                JieliRcsp.OP_E4_EXIT_UPDATE -> listOf(respond(0)).also { exits++ }
                JieliRcsp.OP_E6_UPDATE_STATUS -> listOf(respond(resultCode))
                JieliRcsp.OP_E7_REBOOT -> {
                    reboots++
                    rebooting = true
                    listOf(respond(0)).also { drop() }
                }
                else -> emptyList()
            }
        }

        private fun requestNext(): List<ByteArray> {
            blocks++
            if (blocks in dropAtBlocks) return emptyList<ByteArray>().also { drop() }
            if (blocks == silentAtBlock) return emptyList()
            if (blocks == badOffsetAtBlock) return listOf(command(JieliRcsp.OP_E5_BLOCK, 0, 0x7F, 0, 0, 1, 0x90))
            val size = minOf(400, image.size - next)
            if (size == 0) return listOf(command(JieliRcsp.OP_E5_BLOCK, 0, 0, 0, 0, 0, 0))
            val offset = next
            next += size
            return listOf(command(JieliRcsp.OP_E5_BLOCK, 0, 0, offset shr 8, offset, size shr 8, size))
        }

        private fun command(op: Int, vararg payload: Int): ByteArray {
            sn = (sn + 1) and 0xFF
            return JieliRcsp.encode(RcspPacket(op, ByteArray(payload.size) { payload[it].toByte() }, sn = sn))
        }
    }
}
