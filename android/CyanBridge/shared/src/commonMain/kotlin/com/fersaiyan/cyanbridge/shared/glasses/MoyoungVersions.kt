package com.fersaiyan.cyanbridge.shared.glasses

/** The versions of both chips of MoYoung glasses. [camera] is null when the glasses did not say. */
data class MoyoungVersions(val firmware: String, val camera: String?) {
    /** As shown on the dashboard, remembered per pair on Android and answered by the iOS SDK bridge. */
    val label: String get() = FIRMWARE + firmware + camera?.let { "\n$CAMERA$it" }.orEmpty()

    companion object {
        private const val FIRMWARE = "Firmware: "
        private const val CAMERA = "Camera: "

        /** Null without a firmware version. */
        fun of(firmware: String?, camera: String?): MoyoungVersions? {
            val read = firmware?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return MoyoungVersions(read, camera?.trim()?.takeIf { it.isNotEmpty() })
        }

        /** Reads a [label] back. */
        fun parse(label: String): MoyoungVersions? {
            fun value(name: String) = label.lineSequence().firstOrNull { it.startsWith(name) }?.removePrefix(name)
            return of(value(FIRMWARE), value(CAMERA))
        }
    }
}
