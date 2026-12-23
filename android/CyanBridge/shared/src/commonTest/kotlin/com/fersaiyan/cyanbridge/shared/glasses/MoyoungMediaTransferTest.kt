package com.fersaiyan.cyanbridge.shared.glasses

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val BASE = "http://192.168.31.1/files/"

/** The glasses: a sent file leaves the list, an empty list at the end of the sync erases everything. */
private class Glasses(vararg names: String) {
    val files = names.toMutableSet()
    val list = names.toMutableList()
    var knowsKeepUrl = true
    var takesOffList = true

    fun send(url: String): Int {
        val path = url.removePrefix(BASE)
        if (path.startsWith("/")) return if (!knowsKeepUrl) 400 else if (path.drop(1) in files) 200 else 404
        if (path !in files) return 404
        if (takesOffList) list -= path
        return 200
    }

    fun endSync() {
        if (list.isEmpty()) files.clear()
    }
}

private class Phone(val glasses: Glasses) : MoyoungTransferPhone {
    val stored = mutableListOf<String>()
    val copies = mutableSetOf<String>()
    val requests = mutableListOf<String>()
    var notes: String? = null
    var room = Int.MAX_VALUE
    var storeFails = emptySet<String>()

    /** The connection breaks while this file arrives: the glasses think it was sent. */
    var breaks = emptySet<String>()

    override fun hasRoom() = stored.size < room
    override fun hasCopy(file: MoyoungMediaFile) = file.name in copies
    override suspend fun download(file: MoyoungMediaFile, url: String): MoyoungDownload {
        requests += url.removePrefix(BASE)
        val status = glasses.send(url)
        if (status != 200) return MoyoungDownload.Refused(status)
        if (file.name in breaks) return MoyoungDownload.Failed("link lost")
        copies += file.name
        return MoyoungDownload.Complete
    }

    override suspend fun store(file: MoyoungMediaFile): Boolean {
        if (file.name in storeFails) return false
        copies -= file.name
        stored += file.name
        return true
    }

    override fun dropCopy(file: MoyoungMediaFile) {
        copies -= file.name
    }

    override fun loadNotes() = notes
    override fun saveNotes(notes: String) {
        this.notes = notes
    }

    override fun onProgress(done: Int, total: Int) = Unit

    suspend fun sync(): MoyoungTransferResult {
        val transfer = MoyoungMediaTransfer(this) { it.endsWith(".jpg") }
        transfer.storeKeptCopies()
        return transfer.run(BASE, glasses.list.joinToString("\n")) { !it.endsWith(".txt") }.also { glasses.endSync() }
    }
}

/** One phone, as the apps use it: each pair of glasses gets the folder of its identity. */
private class Folders : MoyoungSyncFolders {
    private val phones = mutableMapOf<String, Phone>()

    override fun names() = phones.keys.toList()
    override fun phone(folder: String) = phones.getValue(folder)

    fun phoneFor(identity: String, glasses: Glasses): Phone {
        val folder = checkNotNull(MoyoungSyncFolders.nameFor(identity))
        val before = phones[folder]
        return Phone(glasses).also { phone ->
            phone.notes = before?.notes
            phone.copies += before?.copies.orEmpty()
            phones[folder] = phone
        }
    }
}

class MoyoungMediaTransferTest {
    private val names = arrayOf("1.jpg", "2.mp4", "3.opus")

    @Test
    fun theListIsOnlyEmptiedOnceEverythingIsStored() = runTest {
        val glasses = Glasses(*names)
        val phone = Phone(glasses)
        val result = phone.sync()
        assertEquals(listOf("2.mp4", "3.opus", "1.jpg"), phone.stored)
        assertEquals(listOf("2.mp4", "3.opus", "/1.jpg", "1.jpg"), phone.requests)
        assertTrue(result.isComplete)
        assertTrue(glasses.files.isEmpty())
        assertTrue(phone.copies.isEmpty())
        assertTrue(phone.sync().foundNothingNew)
        assertEquals("", phone.notes)
    }

    @Test
    fun aFileLostOnTheWayIsAskedForAgainAndNothingIsErased() = runTest {
        val glasses = Glasses(*names)
        val phone = Phone(glasses).apply { breaks = setOf("2.mp4") }
        assertEquals(listOf("2.mp4"), phone.sync().skipped)
        assertFalse("2.mp4" in glasses.list)
        assertEquals(names.toSet(), glasses.files)

        phone.breaks = emptySet()
        assertTrue(phone.sync().isComplete)
        assertEquals(listOf("3.opus", "1.jpg", "2.mp4"), phone.stored)
        assertTrue(glasses.files.isEmpty())
    }

    @Test
    fun aFileThatCannotBeStoredKeepsItsCopyAndIsStoredWithoutTheGlassesLater() = runTest {
        val glasses = Glasses(*names)
        val phone = Phone(glasses).apply { storeFails = setOf("1.jpg", "3.opus") }
        assertEquals(listOf("3.opus", "1.jpg"), phone.sync().notStored)
        assertEquals(setOf("1.jpg", "3.opus"), phone.copies)
        assertEquals(names.toSet(), glasses.files)

        phone.storeFails = emptySet()
        val requests = phone.requests.size
        assertEquals(2, MoyoungMediaTransfer(phone) { true }.storeKeptCopies())
        assertEquals(requests, phone.requests.size)
        assertEquals(names.toSet(), phone.stored.toSet())
        phone.sync()
        assertEquals(3, phone.stored.size)
        assertTrue(glasses.files.isEmpty())
    }

    @Test
    fun aFullPhoneStopsTheSync() = runTest {
        val glasses = Glasses(*names)
        val phone = Phone(glasses).apply { room = 1 }
        val result = phone.sync()
        assertTrue(result.phoneFull)
        assertEquals(listOf("2.mp4"), phone.stored)
        assertEquals(listOf("1.jpg", "3.opus"), glasses.list)
        assertEquals(names.toSet(), glasses.files)
    }

    @Test
    fun glassesThatRefuseTheKeepAddressStillGiveTheirLastFile() = runTest {
        val glasses = Glasses(*names).apply { knowsKeepUrl = false }
        val phone = Phone(glasses)
        assertTrue(phone.sync().isComplete)
        assertEquals(3, phone.stored.size)
    }

    @Test
    fun glassesThatKeepTheirListAreNotCopiedAgain() = runTest {
        val glasses = Glasses(*names).apply { takesOffList = false }
        val phone = Phone(glasses)
        phone.sync()
        val requests = phone.requests.size
        assertTrue(phone.sync().foundNothingNew)
        assertEquals(requests, phone.requests.size)
        assertEquals(3, phone.stored.size)
    }

    @Test
    fun aListedFileTheGlassesDoNotHaveBlocksNothing() = runTest {
        val glasses = Glasses(*names).apply { files -= "2.mp4" }
        val phone = Phone(glasses)
        assertEquals(listOf("2.mp4"), phone.sync().skipped)
        assertEquals(listOf("3.opus", "1.jpg"), phone.stored)
        assertEquals("", phone.sync().run { phone.notes }.orEmpty().lines().filter { it.startsWith("?") }.joinToString())
    }

    @Test
    fun anotherPairOfGlassesLeavesTheFirstPairsFilesAlone() = runTest {
        val folders = Folders()
        val a = Glasses(*names)
        folders.phoneFor("C8:05:04:03:02:01", a).apply {
            breaks = setOf("2.mp4")
            storeFails = setOf("3.opus")
        }.sync()
        assertFalse("2.mp4" in a.list)

        // B lists a file with the name of A's kept copy, and does not have the one A owes.
        val b = Glasses("3.opus", "9.jpg")
        val phoneB = folders.phoneFor("C8:05:04:03:02:02", b)
        assertTrue(phoneB.sync().isComplete)
        assertEquals(listOf("3.opus", "/9.jpg", "9.jpg"), phoneB.requests)

        val phoneA = folders.phoneFor("c8:05:04:03:02:01", a)
        assertEquals(1, folders.storeKeptCopies { it.endsWith(".jpg") })
        assertTrue(phoneA.sync().isComplete)
        assertEquals(setOf("2.mp4", "3.opus"), phoneA.stored.toSet())
        assertTrue(a.files.isEmpty())
    }

    @Test
    fun theFolderOfAPairIsSafeAndNeverShared() {
        assertEquals("C8_3a05", MoyoungSyncFolders.nameFor("c8:05"))
        assertEquals("_2e_2e_2fA", MoyoungSyncFolders.nameFor("../a"))
        assertEquals(null, MoyoungSyncFolders.nameFor(" "))
        assertEquals(null, MoyoungSyncFolders.nameFor(null))
    }

    @Test
    fun thePhoneKeepsItsOwnRandomWifiPassword() {
        val first = MoyoungWifi.password("12345678")
        assertTrue(first.length in 8..31)
        assertEquals(first, MoyoungWifi.password(first))
        assertFalse(first == MoyoungWifi.password("12345678"))
    }
}
