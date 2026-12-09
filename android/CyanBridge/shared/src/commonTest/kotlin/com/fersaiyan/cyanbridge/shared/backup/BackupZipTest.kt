package com.fersaiyan.cyanbridge.shared.backup

import com.fersaiyan.cyanbridge.shared.devices.memomind.webplugin.RawInflater
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackupZipTest {
    private val noInflate = RawInflater { _, _ -> error("stored entries need no inflater") }

    private fun write(entries: List<Pair<String, ByteArray>>, modifiedAtMs: Long = 1_765_190_430_000L): ByteArray {
        val parts = mutableListOf<ByteArray>()
        val writer = BackupZipWriter({ bytes, offset, length -> parts += bytes.copyOfRange(offset, offset + length) }, modifiedAtMs)
        entries.forEach { (name, content) -> writer.putEntry(name, content) }
        writer.finish()
        return parts.fold(ByteArray(0)) { archive, part -> archive + part }
    }

    private fun u16(data: ByteArray, offset: Int) = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    private fun u32(data: ByteArray, offset: Int) = u16(data, offset).toLong() or (u16(data, offset + 2).toLong() shl 16)

    @Test
    fun writtenArchiveReadsBack() {
        val audio = ByteArray(1_000) { (it * 31).toByte() }
        val archive = write(
            listOf(
                LocalDataBackupFormat.MANIFEST_ENTRY to "{}".encodeToByteArray(),
                LocalDataBackupFormat.MEMORY_PREFIX + "daily_facts/2026-12-08.md" to "- Olá café ☕".encodeToByteArray(),
                LocalDataBackupFormat.RECORDINGS_PREFIX + "meeting-1.m4a" to audio,
                LocalDataBackupFormat.MEMORY_PREFIX + "empty.md" to ByteArray(0),
            ),
        )
        assertTrue(BackupZipReader.isZip(archive))
        val entries = BackupZipReader.entries(archive)
        assertEquals(4, entries.size)
        assertEquals(LocalDataBackupFormat.MEMORY_PREFIX + "daily_facts/2026-12-08.md", entries[1].name)
        assertEquals("- Olá café ☕", BackupZipReader.read(archive, entries[1], noInflate).decodeToString())
        assertContentEquals(audio, BackupZipReader.read(archive, entries[2], noInflate))
        assertEquals(0, BackupZipReader.read(archive, entries[3], noInflate).size)
    }

    /** java.util.zip.ZipInputStream (Android's import) needs STORED entries with sizes in the local header. */
    @Test
    fun localHeadersCarrySizesAndNoDataDescriptor() {
        val content = "hello".encodeToByteArray()
        val archive = write(listOf("cyanbridge_backup_v1/chats.json" to content))
        assertEquals(0x04034b50L, u32(archive, 0))
        val flags = u16(archive, 6)
        assertEquals(0x0800, flags and 0x0800, "UTF-8 names")
        assertEquals(0, flags and 0x0008, "no data descriptor")
        assertEquals(0, u16(archive, 8), "STORED")
        assertEquals(0x3610a686L, u32(archive, 14), "CRC-32 of hello")
        assertEquals(5L, u32(archive, 18))
        assertEquals(5L, u32(archive, 22))
    }

    @Test
    fun readsDeflatedEntriesWithSizesFromTheCentralDirectory() {
        // An Android-style entry: method 8, data descriptor flag, zero sizes in the local header.
        val content = "compressed elsewhere".encodeToByteArray()
        val archive = write(listOf("a.txt" to content))
        val central = archive.size - 22 - (46 + "a.txt".length)
        fun put16(offset: Int, value: Int) {
            archive[offset] = value.toByte()
            archive[offset + 1] = (value shr 8).toByte()
        }
        put16(6, 0x0808)
        put16(8, 8)
        for (offset in 14 until 26) archive[offset] = 0
        put16(central + 8, 0x0808)
        put16(central + 10, 8)
        var inflated = false
        val identity = RawInflater { compressed, expectedSize ->
            inflated = true
            assertEquals(content.size, expectedSize)
            compressed
        }
        val entry = BackupZipReader.entries(archive).single()
        assertEquals(8, entry.method)
        assertContentEquals(content, BackupZipReader.read(archive, entry, identity))
        assertTrue(inflated)
    }

    @Test
    fun checksumMismatchIsRefused() {
        val archive = write(listOf("a.txt" to "abcdef".encodeToByteArray()))
        archive[30 + "a.txt".length] = 'z'.code.toByte()
        val entry = BackupZipReader.entries(archive).single()
        assertFailsWith<BackupFormatException> { BackupZipReader.read(archive, entry, noInflate) }
    }

    @Test
    fun directoriesAreSkippedAndNonArchivesRefused() {
        val archive = write(listOf("dir/" to ByteArray(0), "dir/file.md" to "x".encodeToByteArray()))
        assertEquals(listOf("dir/file.md"), BackupZipReader.entries(archive).map { it.name })
        assertFalse(BackupZipReader.isZip("{\"format\":\"cyanbridge-ios-backup-v1\"}".encodeToByteArray()))
        assertFailsWith<BackupFormatException> { BackupZipReader.entries("not a zip".encodeToByteArray()) }
    }

    @Test
    fun duplicateNamesAreRefused() {
        val writer = BackupZipWriter({ _, _, _ -> }, 0L)
        writer.putText("a.txt", "1")
        assertFailsWith<IllegalArgumentException> { writer.putText("a.txt", "2") }
    }

    @Test
    fun dosTimeMatchesTheLocalWallClock() {
        // 2026-12-08 10:20:30 (wall clock).
        val (date, time) = dosDateTime(1_796_725_230_000L)
        assertEquals(((2026 - 1980) shl 9) or (12 shl 5) or 8, date)
        assertEquals((10 shl 11) or (20 shl 5) or 15, time)
    }
}
