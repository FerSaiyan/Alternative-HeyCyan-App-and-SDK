package com.fersaiyan.cyanbridge.shared.devices.moyoung

import com.fersaiyan.cyanbridge.bridge.core.BridgeError
import com.fersaiyan.cyanbridge.shared.display.DisplayContent
import com.fersaiyan.cyanbridge.shared.display.DisplayHandling
import com.fersaiyan.cyanbridge.shared.display.DisplayScreen
import com.fersaiyan.cyanbridge.shared.display.DisplayScreens
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MoyoungDisplayTest {
    private class Glasses(val hasDisplay: Boolean = true) : MoyoungDisplayPort {
        val sent = mutableListOf<MoyoungPacket>()
        var refuses = false
        val display = MoyoungDisplay(this)

        override suspend fun send(packet: MoyoungPacket): Boolean {
            sent += packet
            if (packet.group == 1 && packet.command == 11 && hasDisplay) {
                display.onPacket(MoyoungPacket(1, 11, ProtoWriter().bool(1, true).build()))
            }
            return !refuses
        }

        fun commands() = sent.map { it.command }.also { sent.clear() }
        suspend fun show(content: DisplayContent) = display.show(DisplayScreen(content, DisplayScreens.text(content)))
    }

    private suspend fun connected() = Glasses().also {
        it.display.onConnected()
        it.sent.clear()
    }

    @Test
    fun packetsHaveTheHeaderAndComeBackFromPieces() {
        val packet = MoyoungPacket(6, 8, ByteArray(300) { it.toByte() })
        val bytes = packet.encode()
        assertContentEquals(byteArrayOf(0x4D, 0x59, 0x2C, 0x01, 6, 8), bytes.copyOf(6))
        val assembler = MoyoungPacketAssembler()
        assertTrue(assembler.add(bytes.copyOf(100)).isEmpty())
        assertTrue(assembler.add(bytes.copyOfRange(100, 200)).isEmpty())
        val both = assembler.add(bytes.copyOfRange(200, bytes.size) + MoyoungPacket(-1, 0).encode())
        assertContentEquals(packet.payload, both.first().payload)
        assertTrue(both.last().isResult)
        // A packet that lost its rest does not spoil the next one.
        assembler.add(bytes.copyOf(100))
        assertEquals(1, assembler.add(MoyoungPacket(1, 11).encode()).size)
        assertTrue(assembler.add(byteArrayOf(1, 2, 3)).isEmpty())
    }

    @Test
    fun protobufFieldsRoundTrip() {
        val bytes = ProtoWriter().uint(1, 300).uint(2, -1).bool(3, false).text(4, "né").build()
        assertContentEquals(byteArrayOf(0x08, 0xAC.toByte(), 0x02), bytes.copyOf(3))
        val fields = ProtoReader(bytes)
        assertEquals(300, fields.int(1))
        assertEquals(-1, fields.int(2))
        assertFalse(fields.bool(3))
        assertEquals("né", fields.bytes(4).decodeToString())
        // A cut message keeps what came before the cut.
        assertEquals(300, ProtoReader(bytes.copyOf(bytes.size - 1)).int(1))
    }

    @Test
    fun onlyGlassesThatSaySoHaveADisplay() = runTest {
        val without = Glasses(hasDisplay = false)
        without.display.onConnected()
        assertNull(without.display.profile)
        assertEquals(listOf(11), without.commands())
        val with = Glasses()
        with.display.onConnected()
        assertEquals(listOf(11, 7, 11), with.commands())
        with.display.onPacket(MoyoungPacket(6, 7, ProtoWriter().uint(1, 512).build()))
        assertEquals(512, with.display.profile?.maxBytes)
        with.display.onDisconnected()
        assertNull(with.display.profile)
    }

    @Test
    fun anAnswerIsADialogueWithItsQuestion() = runTest {
        val glasses = connected()
        glasses.show(DisplayContent.Answer("It is noon.", "What time is it?"))
        val (question, answer) = glasses.sent.map { ProtoReader(it.payload) }
        assertEquals("What time is it?", question.bytes(5).decodeToString())
        assertEquals(0, question.int(3))
        assertEquals("It is noon.", answer.bytes(5).decodeToString())
        assertEquals(1, answer.int(3))
        assertTrue(answer.bool(4))
        assertEquals(question.int(1), answer.int(1))
    }

    @Test
    fun runningTextStaysInOneDialogue() = runTest {
        val glasses = connected()
        glasses.show(DisplayContent.Caption("one", final = false))
        glasses.show(DisplayContent.Caption("one two", final = false))
        assertEquals(1, glasses.sent.map { ProtoReader(it.payload).int(1) }.toSet().size)
        assertFalse(ProtoReader(glasses.sent.last().payload).bool(4))
    }

    @Test
    fun translationsAndDirectionsOpenAndCloseTheirScreens() = runTest {
        val glasses = connected()
        val translation = DisplayContent.Translation("Hallo", "Hello", sourceLanguage = "en-US", targetLanguage = "de")
        assertEquals(DisplayHandling.NATIVE, glasses.display.handling(translation))
        assertEquals(DisplayHandling.PAGES, glasses.display.handling(translation.copy(targetLanguage = "")))
        glasses.show(translation)
        assertEquals("EN", ProtoReader(glasses.sent.first().payload).bytes(2).decodeToString())
        assertEquals(listOf(15, 16), glasses.commands())
        glasses.show(translation.copy(current = "Hallo du"))
        assertEquals(listOf(16), glasses.commands())
        glasses.show(DisplayContent.Navigation(DisplayContent.Navigation.Turn.LEFT, "Main Street", "120 m", distanceMeters = 120))
        val guidance = ProtoReader(glasses.sent.last().payload)
        assertEquals(17, guidance.int(2))
        assertEquals(120, guidance.int(4))
        assertEquals(listOf(15, 24, 27), glasses.commands())
        glasses.display.clear()
        assertEquals(listOf(24), glasses.commands())
        glasses.display.clear()
        assertEquals(emptyList(), glasses.commands())
    }

    @Test
    fun notificationsUseTheAppsNumberAndFitTheirScreen() = runTest {
        val glasses = connected()
        glasses.show(DisplayContent.Notification("WhatsApp", "Ann", "x".repeat(500), "com.whatsapp"))
        glasses.show(DisplayContent.Notification("Bank", "Paid", "ok", "com.example.bank"))
        val (known, other) = glasses.sent.map { ProtoReader(it.payload) }
        assertEquals(8, known.int(1))
        assertEquals("Ann", known.bytes(2).decodeToString())
        assertTrue(known.bytes(3).size <= 240)
        assertEquals(128, other.int(1))
        assertEquals("Bank: Paid", other.bytes(2).decodeToString())
    }

    @Test
    fun aRefusalIsAnError() = runTest {
        val glasses = connected()
        glasses.refuses = true
        assertFailsWith<BridgeError.ProtocolError> { glasses.show(DisplayContent.Status("text")) }
    }

    @Test
    fun theLinkWaitsForTheAnswerOfEachCommand() = runTest {
        val written = mutableListOf<ByteArray>()
        val received = mutableListOf<MoyoungPacket>()
        var open = true
        val exchange = MoyoungPacketExchange(answerTimeoutMs = 1_000, onPacket = { received += it }) { bytes -> open.also { written += bytes } }
        val asked = async { exchange.send(MoyoungPacket(1, 11)) }
        val shown = async { exchange.send(MoyoungPacket(6, 8)) }
        testScheduler.runCurrent()
        assertEquals(1, written.size)
        exchange.onBytes(MoyoungPacket(1, 11, byteArrayOf(8, 1)).encode())
        assertTrue(asked.await())
        testScheduler.runCurrent()
        assertEquals(2, written.size)
        exchange.onBytes(MoyoungPacket(-1, 0, byteArrayOf(1, 0, 0, 0)).encode())
        assertFalse(shown.await())
        assertEquals(2, received.size)
        // No answer, a lost link and a closed one.
        assertFalse(exchange.send(MoyoungPacket(6, 8)))
        val lost = async { exchange.send(MoyoungPacket(6, 8)) }
        testScheduler.runCurrent()
        exchange.reset()
        assertFalse(lost.await())
        open = false
        assertFalse(exchange.send(MoyoungPacket(6, 8)))
    }
}
