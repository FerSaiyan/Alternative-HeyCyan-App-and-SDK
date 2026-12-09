package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.backup.BackupFormatException
import com.fersaiyan.cyanbridge.shared.backup.BackupZipEntry
import com.fersaiyan.cyanbridge.shared.backup.BackupZipReader
import com.fersaiyan.cyanbridge.shared.backup.LocalDataBackupFormat
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The backup reader with the system zlib on an archive written by java.util.zip.ZipOutputStream exactly as Android's
 * LocalDataBackupManager writes it (DEFLATE entries followed by data descriptors, a directory entry, an empty file).
 * The fixture was written by JDK 17's ZipOutputStream with Android's entry names; the memory file is "- Likes coffee
 * number N" for N in 0..199 and the recording is 300 bytes of a 64-bit LCG (seed 42), both rebuilt below.
 */
@OptIn(ExperimentalEncodingApi::class)
class IosZlibInflaterTest {
    private val archive = Base64.decode(ANDROID_BACKUP_ZIP)

    @Test
    fun readsAnAndroidBackupArchive() {
        val entries = BackupZipReader.entries(archive)
        assertEquals(
            listOf(
                LocalDataBackupFormat.MANIFEST_ENTRY,
                LocalDataBackupFormat.CHATS_ENTRY,
                LocalDataBackupFormat.MEMORY_PREFIX + "user_facts.md",
                LocalDataBackupFormat.RECORDINGS_PREFIX + "meeting_20261208_101010.m4a",
                LocalDataBackupFormat.MEMORY_PREFIX + "empty.md",
            ),
            entries.map { it.name },
            "the directory entry is skipped",
        )
        fun content(name: String) = BackupZipReader.read(archive, entries.single { it.name == name }, IosZlibInflater)

        assertNull(LocalDataBackupFormat.manifestPlatform(content(LocalDataBackupFormat.MANIFEST_ENTRY).decodeToString()))
        val thread = LocalDataBackupFormat.parseChats(content(LocalDataBackupFormat.CHATS_ENTRY).decodeToString()).single()
        assertEquals("Café / plans", thread.title)
        assertEquals("Olá", thread.messages.single().content)
        assertEquals(facts(), content(LocalDataBackupFormat.MEMORY_PREFIX + "user_facts.md").decodeToString())
        assertContentEquals(audio(), content(LocalDataBackupFormat.RECORDINGS_PREFIX + "meeting_20261208_101010.m4a"))
        assertEquals(0, content(LocalDataBackupFormat.MEMORY_PREFIX + "empty.md").size)
    }

    @Test
    fun refusesAnEntryThatInflatesToAnotherSize() {
        val facts = BackupZipReader.entries(archive).single { it.name.endsWith("user_facts.md") }
        val shorter = BackupZipEntry(facts.name, facts.method, facts.crc, facts.compressedSize, facts.size - 1, facts.localHeaderOffset)
        assertFailsWith<BackupFormatException> { BackupZipReader.read(archive, shorter, IosZlibInflater) }
        assertFailsWith<IllegalStateException> { IosZlibInflater.inflate(byteArrayOf(1, 2, 3), 10) }
    }

    @Test
    fun detectsACorruptedEntry() {
        val facts = BackupZipReader.entries(archive).single { it.name.endsWith("user_facts.md") }
        val damaged = archive.copyOf()
        // A byte inside the compressed data (after the 30-byte local header and the name).
        val index = (facts.localHeaderOffset + 30 + facts.name.length + 40).toInt()
        damaged[index] = (damaged[index].toInt() xor 0x5A).toByte()
        assertFailsWith<BackupFormatException> { BackupZipReader.read(damaged, facts, IosZlibInflater) }
    }

    private fun facts(): String = buildString {
        append("# User Facts\n\n")
        repeat(200) { append("- Likes coffee number ").append(it).append('\n') }
    }

    private fun audio(): ByteArray {
        var seed = 42L
        return ByteArray(300) {
            seed = seed * 6364136223846793005L + 1442695040888963407L
            (seed ushr 56).toByte()
        }
    }

    private companion object {
        const val ANDROID_BACKUP_ZIP =
        "UEsDBBQACAgIAOIFiV0AAAAAAAAAAAAAAAAiAAAAY3lhbmJyaWRnZV9iYWNrdXBfdjEvbWFuaWZlc3QuanNvbqvmUlBQSssvyk0s" +
        "UbJSUEquTMxLKspMSU+NT0pMzi4tUNIBKShLLSrOzM8DqjAE85OLUhNLUlPiE0vic4tBouZmpoaWBhDAVQsAUEsHCD86g+5KAAAA" +
        "VQAAAFBLAwQUAAgICADiBYldAAAAAAAAAAAAAAAAHwAAAGN5YW5icmlkZ2VfYmFja3VwX3YxL2NoYXRzLmpzb26r5lJQUCrJKEpN" +
        "TClWslKIrgbygSKZKUCOkkGaYaqSDkSkJLMkJxUk6JyYdnilQoy+QkFOYl4xTDoZaEJJakp8YglQjaG5mamhARRAFZQWpGBRYArE" +
        "QPnaWJAqpdzU4uLE9FSQQ6ohliNcVJQPsT402DUIbml+XklqHshAJf+cwwvxu8UQZlUtsl3xyfmlYBMMuWoBUEsHCIk/mhuUAAAA" +
        "DAEAAFBLAwQUAAgICADiBYldAAAAAAAAAAAAAAAALgAAAGN5YW5icmlkZ2VfYmFja3VwX3YxL2ZpbGVzL2xvY2FsX2FnZW50X21l" +
        "bW9yeS8DAFBLBwgAAAAAAgAAAAAAAABQSwMEFAAICAgA4gWJXQAAAAAAAAAAAAAAADsAAABjeWFuYnJpZGdlX2JhY2t1cF92MS9m" +
        "aWxlcy9sb2NhbF9hZ2VudF9tZW1vcnkvdXNlcl9mYWN0cy5tZH3WS27UQABF0XlW0RLjSL4ulz8bYJQpC4CoI0UIkGjYP9nAYfo8" +
        "uv6Uz6fbl8f99+3z19c/j6en59vL+/f74/b66+3tfr/9/Pvj28fFBXvYV+wD+4Z9Yt+xH9hP7Je6GKzilJyaU3SqTtmpO4Wn8lXl" +
        "K5+1yleVrypfVb6qfFX5qvJV5UPlQ+WDr7nKh8qHyofKh8qHyofKN5VvKt9UvvELV/mm8k3lm8o3lW8qnyqfKp8qnyqfPNxUPlU+" +
        "VT5VPlW+q3xX+a7yXeW7ynee6yrfVb6rfFf5ofJD5YfKD5UfKj9UfvCXpvJD5YfKT5WfKj9Vfqr8VPmp8lPlJ//mKj9Vfqn8Uvml" +
        "8kvll8ovlV8qv1R+ETKWDCmz0DILMbNQMws5s9AzC0GzUDQLSbPwHvyHc7wHBp1FZ9LZdEadVWfW0XURdlF2kXbRdhF3UXeRd9F3" +
        "EXhReJF40XgReVF5kXnReRF6UXqRetF6EXtRe5F70XsRfFF8kXzRfBF9UX2RfdF9EX5RfpF+0X4Rf1F/kX/RfxGAUYCRgNGAEYFR" +
        "gZGB0YERglGCkYLRghGDUYORg9GDEYRRhJGE0YQRhVGFkYXRhRGGUYaRhtGGEYdRh5GH0YcRiFGIkYjRiBGJUYmRiX048R9QSwcI" +
        "jvh2IuQBAADwEwAAUEsDBBQACAgIAOIFiV0AAAAAAAAAAAAAAABEAAAAY3lhbmJyaWRnZV9iYWNrdXBfdjEvZXh0ZXJuYWwvcmVj" +
        "b3JkaW5ncy9tZWV0aW5nXzIwMjYxMjA4XzEwMTAxMC5tNGEBLAHT/pE5aaGuBgUneQZbh+tTy2TJEWu1V21pWGOGiHxqnu61aaQG" +
        "oS5b7qYm9t3vY9VkBTcfgHMngghvUcAMQ3IA2sFqLvzwQjTd3gXhZlUZqF35hXKYW72YgeO0pOaoGucDHtpUuzsA1d9dkk59a6UM" +
        "6pRVq6nA9Gntzsl0rR0mpD7vV4C0iy6f4agHxgkRcBg6/IXrib02Yr2XZwWrm1rfzJqHhLwh8UtiHKGOUwlQ5X/74teDB4nyaDwD" +
        "EO7O43yWgmB25H9S7QKIGx6V3onpt9OV/KdkD7t0xeKKGWpeJd0RpyESGkG6NsAF7/OEr8/A67ZoOPb/r9e4Q6Hsc/ar15YG8UmN" +
        "PaO8MC0cdN6i6CvtlBVfnBBltBNPQVreUkxrBMNreuBSo4HIz56FdVBLBwhg9c/NMQEAACwBAABQSwMEFAAICAgA4gWJXQAAAAAA" +
        "AAAAAAAAADYAAABjeWFuYnJpZGdlX2JhY2t1cF92MS9maWxlcy9sb2NhbF9hZ2VudF9tZW1vcnkvZW1wdHkubWQDAFBLBwgAAAAA" +
        "AgAAAAAAAABQSwECFAAUAAgICADiBYldPzqD7koAAABVAAAAIgAAAAAAAAAAAAAAAAAAAAAAY3lhbmJyaWRnZV9iYWNrdXBfdjEv" +
        "bWFuaWZlc3QuanNvblBLAQIUABQACAgIAOIFiV2JP5oblAAAAAwBAAAfAAAAAAAAAAAAAAAAAJoAAABjeWFuYnJpZGdlX2JhY2t1" +
        "cF92MS9jaGF0cy5qc29uUEsBAhQAFAAICAgA4gWJXQAAAAACAAAAAAAAAC4AAAAAAAAAAAAAAAAAewEAAGN5YW5icmlkZ2VfYmFj" +
        "a3VwX3YxL2ZpbGVzL2xvY2FsX2FnZW50X21lbW9yeS9QSwECFAAUAAgICADiBYldjvh2IuQBAADwEwAAOwAAAAAAAAAAAAAAAADZ" +
        "AQAAY3lhbmJyaWRnZV9iYWNrdXBfdjEvZmlsZXMvbG9jYWxfYWdlbnRfbWVtb3J5L3VzZXJfZmFjdHMubWRQSwECFAAUAAgICADi" +
        "BYldYPXPzTEBAAAsAQAARAAAAAAAAAAAAAAAAAAmBAAAY3lhbmJyaWRnZV9iYWNrdXBfdjEvZXh0ZXJuYWwvcmVjb3JkaW5ncy9t" +
        "ZWV0aW5nXzIwMjYxMjA4XzEwMTAxMC5tNGFQSwECFAAUAAgICADiBYldAAAAAAIAAAAAAAAANgAAAAAAAAAAAAAAAADJBQAAY3lh" +
        "bmJyaWRnZV9iYWNrdXBfdjEvZmlsZXMvbG9jYWxfYWdlbnRfbWVtb3J5L2VtcHR5Lm1kUEsFBgAAAAAGAAYAOAIAAC8GAAAAAA=="
    }
}
