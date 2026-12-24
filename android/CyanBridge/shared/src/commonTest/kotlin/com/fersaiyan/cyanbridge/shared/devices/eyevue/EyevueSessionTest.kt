package com.fersaiyan.cyanbridge.shared.devices.eyevue

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class EyevueSessionTest {
    private class Rig(test: TestScope) : EyevueSession.Listener {
        val sent = mutableListOf<ByteArray>()
        val photos = mutableListOf<ByteArray>()
        var wakes = 0
        var linkUp = true

        /** What the glasses do with a command. */
        var answer: (ByteArray) -> Unit = {}
        val session = EyevueSession(
            scope = test.backgroundScope,
            write = { packet ->
                if (linkUp) {
                    sent += packet
                    answer(packet)
                }
                linkUp
            },
            listener = this,
            clock = { test.currentTime },
        )

        override fun onPhoto(jpeg: ByteArray) {
            photos += jpeg
        }

        override fun onWakeWord() {
            wakes++
        }

        fun reply(command: Int, vararg payload: Int) = session.onCommandBytes(
            EyevueProtocol.buildDatagram(command, ByteArray(payload.size) { payload[it].toByte() }).also { it[0] = 0xAC.toByte() },
        )

        fun photo(image: ByteArray, skip: Int? = null, start: Boolean = true, end: Boolean = true) {
            fun be32(value: Int) = byteArrayOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())
            if (start) session.onPhotoBytes(EyevuePhotoAssembler.buildFrame(0x97, be32(image.size) + 0))
            image.indices.step(EyevuePhotoAssembler.CHUNK_BYTES).forEachIndexed { index, address ->
                if (index == skip) return@forEachIndexed
                val chunk = image.copyOfRange(address, minOf(address + EyevuePhotoAssembler.CHUNK_BYTES, image.size))
                session.onPhotoBytes(EyevuePhotoAssembler.buildFrame(0x98, be32(address) + chunk))
            }
            if (end) session.onPhotoBytes(EyevuePhotoAssembler.buildFrame(0x99, byteArrayOf(0)))
        }

        val aiPhotoCommands get() = sent.count { it.contentEquals(EyevueProtocol.buildAiPhotoPacket()) }
    }

    private val image = ByteArray(1_200) { it.toByte() }.also {
        it[it.size - 2] = 0xFF.toByte()
        it[it.size - 1] = 0xD9.toByte()
    }

    private fun TestScope.connected() = Rig(this).also {
        it.session.onLinkUp()
        runCurrent()
    }

    @Test
    fun connectAsksForEverythingTheDashboardShows() = runTest {
        val rig = Rig(this)
        rig.session.onLinkUp()
        rig.session.startUp(600)
        assertEquals(listOf(89, 100, 23, 22, 113, 2, 85, 64), rig.sent.map { it[4].toInt() and 0xFF })
        assertContentEquals(byteArrayOf(0xAB.toByte(), 0x55, 0, 4, 2, 2, 0x58, 0x5C), rig.sent[5])

        rig.reply(100, 'S'.code, '3'.code, 0, 0, 'C'.code, 'Y'.code, '0'.code, '2'.code)
        rig.reply(66, 0, 45)
        rig.reply(85, 1, 3, 6, 1, 3, 6, 1)
        rig.reply(83, 1, 80)
        rig.reply(4, 0x31)
        // Recording started with the button on the glasses.
        rig.reply(69, 0, 0, 1)
        val state = rig.session.state.value
        assertEquals("S3" to "CY02", state.project to state.customer)
        assertEquals(45, state.mediaCount)
        assertEquals("1.3.6", state.deviceInfo?.bluetoothVersion)
        assertEquals(80 to true, state.batteryPercent to state.isCharging)
        assertEquals(true, state.wearingDetection)
        assertTrue(state.isVideoRecording)
        rig.sent.clear()
        rig.session.toggleVideoRecording()
        assertContentEquals(EyevueProtocol.buildStopVideoPacket(), rig.sent.single())

        rig.session.onDisconnected()
        assertEquals(EyevueSessionState(), rig.session.state.value)
    }

    @Test
    fun shutterSavesOnTheGlassesAndAiPhotoIsSentToThePhone() = runTest {
        val rig = connected()
        rig.answer = { if (it[4].toInt() == 0x22 && it[5].toInt() == 0x31) rig.photo(image) }
        rig.session.takeSavedPhoto()
        assertContentEquals(byteArrayOf(0xAB.toByte(), 0x55, 0, 3, 0x22, 0x30, 0x52), rig.sent.single())
        val photo = rig.session.capturePhoto()
        assertContentEquals(byteArrayOf(0xAB.toByte(), 0x55, 0, 3, 0x22, 0x31, 0x53), rig.sent.last())
        assertContentEquals(image, photo.jpeg)
        // It belongs to the caller, not to a second question.
        assertEquals(0, rig.photos.size)
    }

    @Test
    fun aSilentCameraEndsAfterOneRetry() = runTest {
        val rig = connected()
        val photo = rig.session.capturePhoto()
        assertNull(photo.jpeg)
        assertEquals(EyevuePhotoProblem.NO_ANSWER, photo.problem)
        assertEquals(2, rig.aiPhotoCommands)
        assertTrue(currentTime <= 9_000, "gave up after $currentTime ms")
        assertEquals(false, rig.session.photoTransferActive.value)
    }

    @Test
    fun aPhotoWithAHoleIsTakenAgain() = runTest {
        val rig = connected()
        rig.answer = { if (it[4].toInt() == 0x22) rig.photo(image, skip = if (rig.aiPhotoCommands == 1) 1 else null) }
        val photo = rig.session.capturePhoto()
        assertContentEquals(image, photo.jpeg)
        assertEquals(false, photo.hasGap)
        assertEquals(2, photo.attempts)
    }

    @Test
    fun aLostEndStillEndsAndTheLeftoversAreNoNewQuestion() = runTest {
        val rig = connected()
        rig.answer = { if (it[4].toInt() == 0x22) rig.photo(image, skip = 0, end = false) }
        val photo = rig.session.capturePhoto()
        assertTrue(photo.hasGap)
        assertEquals(2, rig.aiPhotoCommands)
        rig.photo(image, skip = 0, start = false)
        assertEquals(0, rig.photos.size)
    }

    @Test
    fun aButtonPhotoAndTheWakeWordReachTheListener() = runTest {
        val rig = connected()
        rig.photo(image)
        assertContentEquals(image, rig.photos.single())
        rig.reply(151, 0)
        assertEquals(1, rig.wakes)
    }

    @Test
    fun aLostLinkEndsThePhotoAtOnce() = runTest {
        val rig = connected()
        val photo = async { rig.session.capturePhoto() }
        runCurrent()
        rig.session.onDisconnected()
        assertEquals(EyevuePhotoProblem.NOT_SENT, photo.await().problem)
        assertTrue(currentTime < 1_000)
    }

    @Test
    fun theMicrophoneStreamIsNotAWakeWord() = runTest {
        val rig = connected()
        val packets = mutableListOf<ByteArray>()
        rig.answer = { if (it[4].toInt() == 0x57) rig.reply(151, 0) }
        assertTrue(rig.session.startMicrophone { packets += it })
        assertContentEquals(byteArrayOf(0xAB.toByte(), 0x55, 0, 3, 0x57, 0, 0x57), rig.sent.last())
        rig.session.onCommandBytes(EyevueProtocol.buildDatagram(70, ByteArray(80)))
        assertEquals(80, packets.single().size)
        rig.session.stopMicrophone()
        assertContentEquals(byteArrayOf(0xAB.toByte(), 0x55, 0, 3, 0x56, 0, 0x56), rig.sent.last())
        rig.reply(151, 0)
        rig.session.onCommandBytes(EyevueProtocol.buildDatagram(70, ByteArray(80)))
        assertEquals(1, packets.size)
        assertEquals(0, rig.wakes)
    }

    @Test
    fun hotspotStartReadsTheNameTheRefusalAndTheSilence() = runTest {
        val rig = connected()
        rig.answer = { rig.session.onCommandBytes(EyevueProtocol.buildDatagram(37, "DH-wI-00".encodeToByteArray())) }
        assertEquals(EyevueWifiStart.Name("DH-wI-00"), rig.session.startHotspot(live = false))
        assertContentEquals(byteArrayOf(0xAB.toByte(), 0x55, 0, 3, 0x39, 0x30, 0x69), rig.sent.last())
        assertEquals(EyevueWifiStart.Name("DH-wI-00"), rig.session.startHotspot(live = true))
        assertContentEquals(byteArrayOf(0xAB.toByte(), 0x55, 0, 3, 0x67, 0x30, 0x97.toByte()), rig.sent.last())

        rig.answer = { rig.reply(57, 0) }
        assertEquals(EyevueWifiStart.Refused, rig.session.startHotspot(live = false))
        rig.answer = { rig.reply(57, 1) }
        assertEquals(EyevueWifiStart.NoAnswer, rig.session.startHotspot(live = false))
        rig.linkUp = false
        assertEquals(EyevueWifiStart.NotSent, rig.session.startHotspot(live = false))
    }

    @Test
    fun theCameraUpdateHotspotAnswersWithItsNameAndItsResultCountsOnlyAfterTheImageWasSent() = runTest {
        val rig = connected()
        rig.answer = { rig.session.onCommandBytes(EyevueProtocol.buildDatagram(37, "DH-wI-00".encodeToByteArray())) }
        assertEquals(EyevueWifiStart.Name("DH-wI-00"), rig.session.startCameraUpdateHotspot(1_000))
        assertContentEquals(EyevueProtocol.valuePacket(99, 0x30), rig.sent.last())
        rig.answer = {}
        assertEquals(EyevueWifiStart.NoAnswer, rig.session.startCameraUpdateHotspot(1_000))
        rig.answer = { rig.reply(150, 0) } // Below half a battery.
        assertEquals(EyevueWifiStart.Refused, rig.session.startCameraUpdateHotspot(45_000))
        rig.answer = {}

        rig.reply(150, 1) // From an earlier update.
        rig.session.armCameraUpdateResult()
        assertNull(rig.session.awaitCameraUpdateResult(1_000))
        rig.session.armCameraUpdateResult()
        rig.reply(150, 1)
        assertEquals(true, rig.session.awaitCameraUpdateResult(1_000))
        rig.session.armCameraUpdateResult()
        rig.reply(150, 0)
        assertEquals(false, rig.session.awaitCameraUpdateResult(1_000))
    }
}
