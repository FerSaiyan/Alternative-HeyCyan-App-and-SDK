package com.fersaiyan.cyanbridge.customization

import com.fersaiyan.cyanbridge.devices.eyevue.EyevueCameraPart
import com.fersaiyan.cyanbridge.shared.customization.GlassesFirmwareInfo
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** EyeVue: the camera-chip (Wi-Fi/camera) image (`role: wifi`), as the camera installer takes it. */
val CustomFirmwareBundle.camera: EyevueCameraPart?
    get() {
        val file = cameraFile ?: return null
        return EyevueCameraPart(file.name, file.bytes, cameraSpec ?: return null)
    }

/** The shared [CustomFirmwareBundleFormat] with Android's zip reader and digests. */
object CustomFirmwareBundleReader {
    const val MANIFEST = CustomFirmwareBundleFormat.MANIFEST

    fun read(fileName: String, bytes: ByteArray): CustomFirmwareBundle =
        CustomFirmwareBundleFormat.read(fileName, bytes, ::unzip, ::sha256Hex)

    /** Null when [bundle] was built for these glasses, otherwise why not. */
    fun mismatch(bundle: CustomFirmwareBundle, glasses: GlassesFirmwareInfo): String? =
        CustomFirmwareBundleFormat.mismatch(bundle, glasses)

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val entries = mutableMapOf<String, ByteArray>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                CustomFirmwareBundleFormat.checkEntryName(entry.name)
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = zip.read(buffer)
                    if (n < 0) break
                    total += n
                    require(total <= CustomFirmwareBundleFormat.MAX_TOTAL_BYTES) { "The firmware zip is too large" }
                    out.write(buffer, 0, n)
                }
                entries[entry.name] = out.toByteArray()
            }
        }
        return entries
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
