package com.fersaiyan.cyanbridge.shared.backup

import com.fersaiyan.cyanbridge.shared.devices.memomind.webplugin.Crc32
import com.fersaiyan.cyanbridge.shared.devices.memomind.webplugin.RawInflater

/** A backup archive that cannot be read or written; [message] says why (Android shows it after "Import failed: "). */
class BackupFormatException(message: String) : IllegalStateException(message)

/** Receives the archive bytes in order (iOS: an open file). */
fun interface BackupZipSink {
    fun write(bytes: ByteArray, offset: Int, length: Int)
}

/**
 * Writes the backup ZIP that Android's `ZipInputStream` reads (LocalDataBackupManager.importFromZip).
 *
 * Every entry is STORED with its CRC-32 and sizes in the local header, so no data descriptor is needed (a STORED
 * entry with a data descriptor is refused by `ZipInputStream`). Names are UTF-8 (flag bit 11), as Java writes
 * them. Only one entry's bytes are held at a time; the central directory is written by [finish]. No ZIP64: the
 * archive must stay under 4 GB and 65,535 entries.
 */
class BackupZipWriter(
    private val sink: BackupZipSink,
    modifiedAtMs: Long,
    utcOffsetMinutes: Int = 0,
) {
    private class CentralRecord(val name: ByteArray, val crc: Long, val size: Long, val offset: Long)

    private val records = mutableListOf<CentralRecord>()
    private val names = HashSet<String>()
    private var position = 0L
    private var finished = false
    private val dosTime: Int
    private val dosDate: Int

    init {
        val (date, time) = dosDateTime(modifiedAtMs + utcOffsetMinutes * 60_000L)
        dosDate = date
        dosTime = time
    }

    /** Number of entries written so far. */
    val entryCount: Int get() = records.size

    fun putText(name: String, text: String) = putEntry(name, text.encodeToByteArray())

    fun putEntry(name: String, content: ByteArray) {
        check(!finished) { "The backup archive is already finished" }
        require(name.isNotEmpty() && !name.startsWith("/")) { "Invalid backup entry name: $name" }
        require(names.add(name)) { "Duplicate backup entry: $name" }
        val nameBytes = name.encodeToByteArray()
        if (nameBytes.size > 0xFFFF) throw BackupFormatException("Backup entry name too long: $name")
        if (records.size >= MAX_ENTRIES) throw BackupFormatException("The backup has more than $MAX_ENTRIES files")
        val size = content.size.toLong()
        if (position + LOCAL_HEADER_SIZE + nameBytes.size + size > MAX_ARCHIVE_BYTES) {
            throw BackupFormatException("The backup is larger than 4 GB")
        }
        val crc = Crc32.of(content)
        val header = LittleEndianBuffer(LOCAL_HEADER_SIZE + nameBytes.size).apply {
            u32(LOCAL_HEADER_SIGNATURE)
            u16(VERSION_STORED)
            u16(FLAG_UTF8)
            u16(METHOD_STORED)
            u16(dosTime)
            u16(dosDate)
            u32(crc)
            u32(size)
            u32(size)
            u16(nameBytes.size)
            u16(0)
            bytes(nameBytes)
        }
        sink.write(header.array, 0, header.length)
        if (content.isNotEmpty()) sink.write(content, 0, content.size)
        records += CentralRecord(nameBytes, crc, size, position)
        position += header.length + size
    }

    /** Writes the central directory and the end record. Call once, after the last entry. */
    fun finish() {
        check(!finished) { "The backup archive is already finished" }
        finished = true
        val directoryStart = position
        var directorySize = 0L
        records.forEach { record ->
            val entry = LittleEndianBuffer(CENTRAL_HEADER_SIZE + record.name.size).apply {
                u32(CENTRAL_HEADER_SIGNATURE)
                u16(VERSION_MADE_BY)
                u16(VERSION_STORED)
                u16(FLAG_UTF8)
                u16(METHOD_STORED)
                u16(dosTime)
                u16(dosDate)
                u32(record.crc)
                u32(record.size)
                u32(record.size)
                u16(record.name.size)
                u16(0) // extra
                u16(0) // comment
                u16(0) // disk
                u16(0) // internal attributes
                u32(0) // external attributes
                u32(record.offset)
                bytes(record.name)
            }
            sink.write(entry.array, 0, entry.length)
            directorySize += entry.length
        }
        if (directoryStart + directorySize + END_RECORD_SIZE > MAX_ARCHIVE_BYTES) {
            throw BackupFormatException("The backup is larger than 4 GB")
        }
        val end = LittleEndianBuffer(END_RECORD_SIZE).apply {
            u32(END_OF_CENTRAL_DIRECTORY_SIGNATURE)
            u16(0)
            u16(0)
            u16(records.size)
            u16(records.size)
            u32(directorySize)
            u32(directoryStart)
            u16(0)
        }
        sink.write(end.array, 0, end.length)
        position = directoryStart + directorySize + end.length
    }

    private companion object {
        const val VERSION_STORED = 10
        const val VERSION_MADE_BY = 20
        const val FLAG_UTF8 = 0x0800
        const val METHOD_STORED = 0
    }
}

/** One file listed in a backup archive's central directory. */
class BackupZipEntry internal constructor(
    val name: String,
    val method: Int,
    val crc: Long,
    val compressedSize: Long,
    val size: Long,
    internal val localHeaderOffset: Long,
) {
    val isDirectory: Boolean get() = name.endsWith("/")
}

/**
 * Reads backups written by Android's `ZipOutputStream` (DEFLATE entries followed by data descriptors) and by
 * [BackupZipWriter]. Sizes and CRCs come from the central directory, so data descriptors need no parsing.
 * Encrypted entries and unknown compression methods are skipped; ZIP64 archives are refused; every entry that
 * is read is CRC-checked. Path safety is the caller's (LocalDataBackupFormat.isSafeRelativePath, as on Android).
 */
object BackupZipReader {
    private const val METHOD_STORED = 0
    private const val METHOD_DEFLATE = 8
    private const val ZIP64_LOCATOR_SIGNATURE = 0x07064b50L

    fun isZip(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() &&
            bytes[2] == 3.toByte() && bytes[3] == 4.toByte()

    /** The archive's files (directories and unreadable entries left out), in central directory order. */
    fun entries(archive: ByteArray): List<BackupZipEntry> {
        val end = findEnd(archive)
        val count = u16(archive, end + 10)
        val directorySize = u32(archive, end + 12)
        val directoryOffset = u32(archive, end + 16)
        val zip64 = end >= 20 && u32(archive, end - 20) == ZIP64_LOCATOR_SIGNATURE
        if (zip64 || count == 0xFFFF || directoryOffset == 0xFFFFFFFFL || directorySize == 0xFFFFFFFFL) {
            throw BackupFormatException("ZIP64 backups are not supported")
        }
        if (directoryOffset + directorySize > end) throw BackupFormatException("Corrupt backup archive directory")

        val entries = mutableListOf<BackupZipEntry>()
        var cursor = directoryOffset.toInt()
        repeat(count) {
            if (cursor + CENTRAL_HEADER_SIZE > end || u32(archive, cursor) != CENTRAL_HEADER_SIGNATURE) {
                throw BackupFormatException("Corrupt backup archive directory")
            }
            val flags = u16(archive, cursor + 8)
            val method = u16(archive, cursor + 10)
            val crc = u32(archive, cursor + 16)
            val compressedSize = u32(archive, cursor + 20)
            val size = u32(archive, cursor + 24)
            val nameLength = u16(archive, cursor + 28)
            val extraLength = u16(archive, cursor + 30)
            val commentLength = u16(archive, cursor + 32)
            val localOffset = u32(archive, cursor + 42)
            val nameEnd = cursor + CENTRAL_HEADER_SIZE + nameLength
            if (nameEnd > end) throw BackupFormatException("Corrupt backup archive directory")
            val name = archive.copyOfRange(cursor + CENTRAL_HEADER_SIZE, nameEnd).decodeToString()
            cursor = nameEnd + extraLength + commentLength
            if (cursor > end) throw BackupFormatException("Corrupt backup archive directory")
            if (compressedSize == 0xFFFFFFFFL || size == 0xFFFFFFFFL || localOffset == 0xFFFFFFFFL) {
                throw BackupFormatException("ZIP64 backups are not supported")
            }
            val encrypted = flags and 0x0001 != 0
            val supported = method == METHOD_STORED || method == METHOD_DEFLATE
            if (name.endsWith("/") || encrypted || !supported) return@repeat
            entries += BackupZipEntry(name, method, crc, compressedSize, size, localOffset)
        }
        return entries
    }

    /** The entry's content, inflated and CRC-checked. */
    fun read(archive: ByteArray, entry: BackupZipEntry, inflater: RawInflater): ByteArray {
        if (entry.size > Int.MAX_VALUE || entry.compressedSize > Int.MAX_VALUE) {
            throw BackupFormatException("${entry.name} is too large to restore")
        }
        val local = entry.localHeaderOffset
        if (local + LOCAL_HEADER_SIZE > archive.size || u32(archive, local.toInt()) != LOCAL_HEADER_SIGNATURE) {
            throw BackupFormatException("Corrupt backup entry ${entry.name}")
        }
        val nameLength = u16(archive, local.toInt() + 26)
        val extraLength = u16(archive, local.toInt() + 28)
        val dataStart = local + LOCAL_HEADER_SIZE + nameLength + extraLength
        val dataEnd = dataStart + entry.compressedSize
        if (dataEnd > archive.size) throw BackupFormatException("Corrupt backup entry ${entry.name}")
        val stored = archive.copyOfRange(dataStart.toInt(), dataEnd.toInt())
        val content = when (entry.method) {
            METHOD_STORED -> stored.also {
                if (it.size.toLong() != entry.size) throw BackupFormatException("Corrupt backup entry ${entry.name}")
            }
            else -> runCatching { inflater.inflate(stored, entry.size.toInt()) }.getOrNull()
                ?.takeIf { it.size.toLong() == entry.size }
                ?: throw BackupFormatException("Corrupt backup entry ${entry.name}")
        }
        if (Crc32.of(content) != entry.crc) throw BackupFormatException("Checksum mismatch in ${entry.name}")
        return content
    }

    private fun findEnd(archive: ByteArray): Int {
        val lowest = maxOf(0, archive.size - END_RECORD_SIZE - 0xFFFF)
        var offset = archive.size - END_RECORD_SIZE
        while (offset >= lowest) {
            if (u32(archive, offset) == END_OF_CENTRAL_DIRECTORY_SIGNATURE &&
                offset + END_RECORD_SIZE + u16(archive, offset + 20) <= archive.size
            ) {
                return offset
            }
            offset--
        }
        throw BackupFormatException("Not a ZIP archive")
    }
}

private const val LOCAL_HEADER_SIGNATURE = 0x04034b50L
private const val CENTRAL_HEADER_SIGNATURE = 0x02014b50L
private const val END_OF_CENTRAL_DIRECTORY_SIGNATURE = 0x06054b50L
private const val LOCAL_HEADER_SIZE = 30
private const val CENTRAL_HEADER_SIZE = 46
private const val END_RECORD_SIZE = 22
private const val MAX_ENTRIES = 0xFFFF - 1
private const val MAX_ARCHIVE_BYTES = 0xFFFFFFFFL

private fun u16(data: ByteArray, offset: Int): Int =
    (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

private fun u32(data: ByteArray, offset: Int): Long =
    u16(data, offset).toLong() or (u16(data, offset + 2).toLong() shl 16)

private class LittleEndianBuffer(capacity: Int) {
    val array = ByteArray(capacity)
    var length = 0
        private set

    fun u16(value: Int) {
        array[length++] = (value and 0xFF).toByte()
        array[length++] = ((value ushr 8) and 0xFF).toByte()
    }

    fun u32(value: Long) {
        u16((value and 0xFFFF).toInt())
        u16(((value ushr 16) and 0xFFFF).toInt())
    }

    fun bytes(value: ByteArray) {
        value.copyInto(array, length)
        length += value.size
    }
}

/** MS-DOS date and time fields of a local wall-clock instant (2-second resolution, 1980..2107). */
internal fun dosDateTime(localMillis: Long): Pair<Int, Int> {
    val dayMs = 86_400_000L
    val days = localMillis.floorDiv(dayMs)
    val secondOfDay = ((localMillis - days * dayMs) / 1000L).toInt()
    // Proleptic Gregorian date from days since 1970-01-01 (H. Hinnant, civil_from_days).
    val z = days + 719_468L
    val era = z.floorDiv(146_097L)
    val doe = z - era * 146_097L
    val yoe = (doe - doe / 1_460L + doe / 36_524L - doe / 146_096L) / 365L
    val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
    val mp = (5L * doy + 2L) / 153L
    val day = (doy - (153L * mp + 2L) / 5L + 1L).toInt()
    val month = (if (mp < 10L) mp + 3L else mp - 9L).toInt()
    val year = (yoe + era * 400L + if (month <= 2) 1L else 0L).toInt()
    if (year < 1980) return ((0 shl 9) or (1 shl 5) or 1) to 0
    val clampedYear = minOf(year, 2107)
    val date = ((clampedYear - 1980) shl 9) or (month shl 5) or day
    val time = ((secondOfDay / 3600) shl 11) or (((secondOfDay / 60) % 60) shl 5) or ((secondOfDay % 60) / 2)
    return date to time
}
