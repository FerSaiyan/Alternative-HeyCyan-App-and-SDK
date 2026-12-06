package com.fersaiyan.cyanbridge.shared.assistant

import com.fersaiyan.cyanbridge.shared.assistant.QuestionPhotoDetail.Level
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanThumbnailFrames
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuestionPhotoDetailTest {
    @Test
    fun sceneQuestionsTakeTheFastPhotoAndReadingTheSharpOne() {
        // The 2026-11-30 test questions.
        listOf(
            "O que eu estou vendo", "O que eu estou segurando", "o que tem na minha frente",
            "descreva o ambiente", "qual a cor disso", "what am I holding", null, "",
        ).forEach { assertEquals(Level.FAST, QuestionPhotoDetail.forQuestion(it), it.toString()) }
        listOf(
            "O que está escrito nesta caneca", "Leitura", "leia isso", "Qual a marca deste mouse",
            "Qual o código de barra números nesta foto", "qual a validade", "Onde está meu dedo na régua", "Transcreva o texto na foto",
            "o que tem na tela", "quanto custa", "read this label", "what's the price", "lee esto",
        ).forEach { assertEquals(Level.SHARP, QuestionPhotoDetail.forQuestion(it), it) }
    }

    @Test
    fun thumbnailPacketsAreJoinedInOrder() {
        fun frame(total: Int, index: Int, vararg data: Int): ByteArray {
            val bytes = ByteArray(11 + data.size)
            bytes[0] = 0xBC.toByte(); bytes[1] = 0xFD.toByte()
            bytes[7] = total.toByte(); bytes[8] = (total shr 8).toByte()
            bytes[9] = index.toByte(); bytes[10] = (index shr 8).toByte()
            data.forEachIndexed { i, b -> bytes[11 + i] = b.toByte() }
            return bytes
        }
        val assembler = HeyCyanThumbnailFrames.Assembler()
        assertFalse(assembler.accept(HeyCyanThumbnailFrames.parse(frame(2, 0, 0xFF, 0xD8, 1))!!))
        assertEquals(1, assembler.nextIndex)
        assertFalse(assembler.accept(HeyCyanThumbnailFrames.parse(frame(2, 0, 0xFF, 0xD8, 1))!!), "a repeat is ignored")
        assertTrue(assembler.accept(HeyCyanThumbnailFrames.parse(frame(2, 1, 2, 0xFF, 0xD9))!!))
        val jpeg = assembler.bytes()
        assertContentEquals(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 0xFF.toByte(), 0xD9.toByte()), jpeg)
        assertTrue(HeyCyanThumbnailFrames.isCompleteJpeg(jpeg))
        assertFalse(HeyCyanThumbnailFrames.isCompleteJpeg(jpeg.copyOf(jpeg.size - 1)))

        assertNull(HeyCyanThumbnailFrames.parse(byteArrayOf(0xBC.toByte(), 0x73, 0, 0, 0, 0, 2, 0, 0, 0, 0)))
        val gap = HeyCyanThumbnailFrames.Assembler()
        gap.accept(HeyCyanThumbnailFrames.parse(frame(3, 0, 1))!!)
        assertFailsWith<IllegalArgumentException> { gap.accept(HeyCyanThumbnailFrames.parse(frame(3, 2, 1))!!) }
        assertContentEquals(byteArrayOf(1, 0x2A, 0x01), HeyCyanThumbnailFrames.requestPayload(0x012A))
    }
}
