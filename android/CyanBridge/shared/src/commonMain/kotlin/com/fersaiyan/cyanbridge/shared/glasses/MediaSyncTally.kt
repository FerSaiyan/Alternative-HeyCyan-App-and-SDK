package com.fersaiyan.cyanbridge.shared.glasses

/**
 * What one media sync brought over and what it had to leave out.
 *
 * One unreadable file (a video cut off when the glasses lost power, an entry whose file is gone) must not keep the
 * rest on the glasses, so it is left out and named at the end. The glasses' server keeps serving the other files after
 * one that fails, and leaving transfer mode afterwards deletes nothing (tested 2026-12-22). [MAX_IN_A_ROW] failures in a row are no longer one bad file but a
 * connection or a server that stopped working, so the sync ends there.
 */
class MediaSyncTally {
    var imported = 0
        private set
    private val names = mutableListOf<String>()
    private var inARow = 0

    val skipped: List<String> get() = names.toList()

    fun imported() {
        imported++
        inARow = 0
    }

    /** Leaves [fileName] out. False when too many failed in a row and the sync should stop. */
    fun skip(fileName: String): Boolean {
        names += fileName
        return ++inARow < MAX_IN_A_ROW
    }

    companion object {
        const val MAX_IN_A_ROW = 3
        private const val NAMES_SHOWN = 5

        const val SKIPPED_TITLE = "Some files were not synced"

        /** For the user, after a sync that imported [imported] files and left [skipped] out. */
        fun skippedMessage(imported: Int, skipped: List<String>): String {
            val names = skipped.take(NAMES_SHOWN).joinToString("\n") +
                if (skipped.size > NAMES_SHOWN) "\nand ${skipped.size - NAMES_SHOWN} more" else ""
            val done = if (imported == 1) "1 file was imported." else "$imported files were imported."
            return if (skipped.size == 1) {
                "$done This one could not be:\n\n$names\n\nIt may be damaged on the glasses."
            } else {
                "$done These could not be:\n\n$names\n\nThey may be damaged on the glasses."
            }
        }
    }
}
