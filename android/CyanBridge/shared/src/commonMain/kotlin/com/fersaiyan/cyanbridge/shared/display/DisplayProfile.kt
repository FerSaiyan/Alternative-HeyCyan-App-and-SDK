package com.fersaiyan.cyanbridge.shared.display

/**
 * What one screen of a pair of display glasses holds. [columns] counts narrow characters (wide CJK characters count 2)
 * and stays below the display's average glyphs per line, so that mixed text does not overflow; [maxBytes] is the UTF-8
 * budget of the glasses' text command.
 */
data class DisplayProfile(
    val columns: Int,
    val lines: Int,
    val maxBytes: Int,
    /** The wearer can press buttons drawn on the screen (Meta's wristband). */
    val buttons: Boolean = false,
    /** The glasses wrap text themselves; [columns] is then only what decides how much fits a page. */
    val wrapsText: Boolean = false,
    /** Shortest time between two screens; quicker updates are dropped for the newest one. */
    val minUpdateMs: Long = 300L,
) {
    /** All text on one screen: what a preview draws. */
    val maxCells: Int get() = columns * lines
}
