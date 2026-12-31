package com.fersaiyan.cyanbridge.shared.glasses

import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** What a download of one file came to. */
sealed interface MoyoungDownload {
    /** The phone has a complete copy. */
    data object Complete : MoyoungDownload

    /** The glasses answered with an error, e.g. 404. */
    data class Refused(val status: Int) : MoyoungDownload

    data class Failed(val reason: String) : MoyoungDownload

    /** The phone has no room for this file. */
    data object NoRoom : MoyoungDownload
}

/** Where the phone keeps the notes and copies of each pair of glasses: one folder per pair. */
interface MoyoungSyncFolders {
    /** The folders of all pairs synced so far. */
    fun names(): List<String>
    fun phone(folder: String): MoyoungTransferPhone

    companion object {
        /**
         * The folder of the glasses with this address or identifier; null when they are not known. There is no common
         * folder to fall back to: one pair would then answer for the files another pair still owes.
         */
        fun nameFor(identity: String?): String? = identity?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
            ?.map { if (it in 'A'..'Z' || it in '0'..'9' || it == '-') it.toString() else "_" + it.code.toString(16) }
            ?.joinToString("")
    }
}

/** Stores what earlier syncs of any pair downloaded and could not store. Needs no glasses. */
suspend fun MoyoungSyncFolders.storeKeptCopies(isPhoto: (String) -> Boolean): Int =
    names().sumOf { MoyoungMediaTransfer(phone(it), isPhoto).storeKeptCopies() }

/** The phone's side of [MoyoungMediaTransfer], for one pair of glasses. */
interface MoyoungTransferPhone {
    /** False when the phone is nearly full. */
    fun hasRoom(): Boolean

    /** A complete copy of [file] is on the phone, not stored yet. */
    fun hasCopy(file: MoyoungMediaFile): Boolean

    /** Downloads [url] to the copy of [file]; the copy only appears when it is complete. */
    suspend fun download(file: MoyoungMediaFile, url: String): MoyoungDownload

    /** Puts the copy where the user finds it. False when that failed; the copy stays then. */
    suspend fun store(file: MoyoungMediaFile): Boolean

    fun dropCopy(file: MoyoungMediaFile)

    /** The notes of earlier syncs, and saves them; written before the glasses are asked for a file. */
    fun loadNotes(): String?
    fun saveNotes(notes: String)

    fun onProgress(done: Int, total: Int)
}

/** [notStored]: downloaded and kept on the phone, but not stored; [skipped]: not downloaded. */
data class MoyoungTransferResult(
    val stored: Int,
    val skipped: List<String>,
    val notStored: List<String>,
    val phoneFull: Boolean,
) {
    val isComplete: Boolean get() = skipped.isEmpty() && notStored.isEmpty() && !phoneFull
    val foundNothingNew: Boolean get() = isComplete && stored == 0
}

/**
 * Copies the files MoYoung glasses list, without losing one.
 *
 * The glasses take a file off their list as soon as they have sent it (a small one even when the phone received only a
 * part), and when the list is empty at the end of a sync they erase everything. So:
 * - each file is stored on the phone before the next is asked for;
 * - what was asked for and not stored is noted, and asked for again by name: the glasses still have it;
 * - one file is copied through [MoyoungMediaFile.keepUrl], which leaves it on the list, and only taken off once
 *   everything is stored.
 */
class MoyoungMediaTransfer(private val phone: MoyoungTransferPhone, private val isPhoto: (String) -> Boolean) {
    private var notes = MoyoungSyncNotes.parse(phone.loadNotes())
    private val tally = MediaSyncTally()
    private val notStored = mutableListOf<String>()
    private var phoneFull = false
    private var done = 0
    private var total = 0

    /** Stores what an earlier sync of these glasses downloaded and could not store. */
    suspend fun storeKeptCopies(): Int {
        MoyoungMediaList.parse("", notes.owed.joinToString("\n")).filter(phone::hasCopy).forEach { file ->
            if (phone.store(file)) {
                note(notes.stored(file.path))
                tally.imported()
            }
        }
        return tally.imported
    }

    /** [config]: the glasses' list. [isMedia]: the files the app can store. */
    suspend fun run(baseUrl: String, config: String, isMedia: (String) -> Boolean): MoyoungTransferResult {
        val listed = MoyoungMediaList.parse(baseUrl, config).filter { isMedia(it.name) }
        val listedPaths = listed.map { it.path }.toSet()
        note(notes.onlyStoredOf(listedPaths))

        val owed = MoyoungMediaList.parse(baseUrl, (notes.owed - listedPaths).joinToString("\n"))
        val new = listed.filter { it.path !in notes.stored && it.path !in notes.released }
        // A photo rather than a long video: this file is downloaded twice.
        val last = new.lastOrNull { isPhoto(it.name) } ?: new.lastOrNull()
        total = owed.size + new.size
        phone.onProgress(0, total)

        for (file in owed) if (!take(file, isListed = false)) return result()
        for (file in new) if (file != last && !take(file, isListed = true)) return result()
        if (last != null && !takeLast(last)) return result()
        if (notes.owed.isEmpty()) listed.filter { it.path in notes.stored }.forEach { release(it) }
        return result()
    }

    private fun result() = MoyoungTransferResult(tally.imported, tally.skipped, notStored.toList(), phoneFull)

    private fun note(next: MoyoungSyncNotes) {
        if (next == notes) return
        notes = next
        phone.saveNotes(next.toString())
    }

    /** False when the sync should stop. */
    private suspend fun take(file: MoyoungMediaFile, isListed: Boolean): Boolean {
        if (phone.hasCopy(file)) return store(file) { it.stored(file.path) }
        if (!phone.hasRoom()) return stopForSpace()
        note(notes.asked(file.path))
        return when (val answer = download(file, file.url)) {
            MoyoungDownload.Complete -> store(file) { it.released(file.path) }
            MoyoungDownload.NoRoom -> stopForSpace()
            is MoyoungDownload.Refused -> {
                // Not sent, so it is still on the list, or gone from the glasses.
                note(notes.forgotten(file.path))
                if (!isListed && answer.status == NOT_FOUND) true else tally.skip(file.name)
            }
            is MoyoungDownload.Failed -> tally.skip(file.name)
        }
    }

    /** The file that keeps the list from being empty. */
    private suspend fun takeLast(file: MoyoungMediaFile): Boolean {
        if (phone.hasCopy(file)) return store(file) { it.stored(file.path) }
        if (!phone.hasRoom()) return stopForSpace()
        return when (download(file, file.keepUrl)) {
            MoyoungDownload.Complete -> store(file) { it.stored(file.path) }
            MoyoungDownload.NoRoom -> stopForSpace()
            // These glasses only know the listed address, which takes it off the list.
            is MoyoungDownload.Refused -> if (notes.owed.isEmpty()) take(file, isListed = true) else tally.skip(file.name)
            is MoyoungDownload.Failed -> tally.skip(file.name)
        }
    }

    private suspend fun download(file: MoyoungMediaFile, url: String): MoyoungDownload {
        var answer = phone.download(file, url)
        repeat(ATTEMPTS - 1) { if (answer is MoyoungDownload.Failed) answer = phone.download(file, url) }
        return answer
    }

    private suspend fun store(file: MoyoungMediaFile, noted: (MoyoungSyncNotes) -> MoyoungSyncNotes): Boolean {
        if (phone.store(file) || phone.store(file)) {
            note(noted(notes))
            tally.imported()
            phone.onProgress(++done, total)
            return true
        }
        // The copy stays, and the next sync stores it.
        note(notes.asked(file.path))
        notStored += file.name
        return notStored.size < MediaSyncTally.MAX_IN_A_ROW
    }

    /** Asks for a stored file once more, so that the glasses take it off their list. */
    private suspend fun release(file: MoyoungMediaFile) {
        if (!phone.hasRoom()) return
        if (phone.download(file, file.url) == MoyoungDownload.Complete) note(notes.released(file.path))
        phone.dropCopy(file)
    }

    private fun stopForSpace(): Boolean {
        phoneFull = true
        return false
    }

    private companion object {
        const val ATTEMPTS = 2
        const val NOT_FOUND = 404
    }
}

/**
 * What earlier syncs left open. [owed]: asked for, not stored. [stored]: stored, but still on the glasses' list.
 * [released]: also asked for once as listed; glasses that list it even then do not take files off their list.
 */
data class MoyoungSyncNotes(
    val owed: Set<String> = emptySet(),
    val stored: Set<String> = emptySet(),
    val released: Set<String> = emptySet(),
) {
    fun asked(path: String) = copy(owed = owed + path)
    fun forgotten(path: String) = MoyoungSyncNotes(owed - path, stored - path, released - path)
    fun stored(path: String) = forgotten(path).let { it.copy(stored = it.stored + path) }
    fun released(path: String) = forgotten(path).let { it.copy(released = it.released + path) }
    fun onlyStoredOf(listed: Set<String>) = copy(stored = stored intersect listed, released = released intersect listed)

    override fun toString(): String =
        (owed.map { "$OWED$it" } + stored.map { "$STORED$it" } + released.map { "$RELEASED$it" }).joinToString("\n")

    companion object {
        private const val OWED = "? "
        private const val STORED = "+ "
        private const val RELEASED = "- "

        fun parse(text: String?): MoyoungSyncNotes {
            fun marked(mark: String) = text.orEmpty().lines().filter { it.startsWith(mark) }.map { it.removePrefix(mark) }.toSet()
            return MoyoungSyncNotes(marked(OWED), marked(STORED), marked(RELEASED))
        }
    }
}

/** Why MoYoung glasses did not open their Wi-Fi for a sync. */
enum class MoyoungWifiRefusal {
    LOW_BATTERY, BUSY, NOT_STARTED;

    companion object {
        /** From the [reason] the iPhone's MoyoungGlassesBridge.swift names the glasses' error codes with. */
        fun of(reason: String?): MoyoungWifiRefusal = when (reason) {
            "low battery" -> LOW_BATTERY
            "busy" -> BUSY
            else -> NOT_STARTED
        }
    }
}

/**
 * The Wi-Fi the glasses open for a sync. The phone chooses its name and password and the glasses take them as sent, so
 * there is nothing to ask the user. Each at most 31 bytes, or the glasses refuse.
 */
object MoyoungWifi {
    private const val PASSWORD_LENGTH = 16

    /** This phone's password: [saved] once it is a random one, else a new one to save. */
    @OptIn(ExperimentalUuidApi::class)
    fun password(saved: String): String =
        if (saved.length == PASSWORD_LENGTH) saved else Uuid.random().toHexString().take(PASSWORD_LENGTH)
}
