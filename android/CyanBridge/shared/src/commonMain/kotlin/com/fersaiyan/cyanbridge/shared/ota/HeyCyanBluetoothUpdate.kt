package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.ota.CyanBridgeLineChip
import com.fersaiyan.cyanbridge.ota.isExactFirmwareBaseMatch
import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyGlassesFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCandidate
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCheck
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareOrigin

/** The answer to one step of the vendor SDK's Bluetooth update. */
sealed interface DfuReply {
    data object Ok : DfuReply

    /** The glasses said no ([reason] from the SDK), or did not answer in the SDK's time limit. */
    data class Failed(val reason: String) : DfuReply
}

/** The five documented update calls of the vendor SDK (QCSDK: switchToDFU … finishDFU). */
interface HeyCyanDfuPort {
    val isConnected: Boolean
    suspend fun start(): DfuReply
    suspend fun describeImage(size: Int, checksum: Int, crc16: Int): DfuReply

    /** Block [number] counts from 1. */
    suspend fun sendBlock(number: Int, block: ByteArray): DfuReply

    /** The glasses check the whole image. */
    suspend fun verify(): DfuReply

    /** The glasses switch to the new image and restart; only after a successful [verify]. */
    suspend fun activate(): DfuReply
}

/**
 * The HeyCyan Bluetooth update in the order Android's BleDfuManager uses: start, describe, blocks, verify, activate.
 * The glasses keep running the old firmware until activate, which is sent only after they accepted the whole image.
 * Any refusal, missing answer or lost link ends the update; nothing is sent twice by the app.
 */
class HeyCyanBluetoothUpdate(private val port: HeyCyanDfuPort) {
    sealed interface Result {
        /** The new image is active and the glasses restart. */
        data object Activated : Result
        data object Cancelled : Result
        data class Failed(val detail: String) : Result

        /** The last command got no clean answer: the glasses may or may not restart with the new image. */
        data object Unknown : Result
    }

    suspend fun send(image: ByteArray, cancelRequested: () -> Boolean, onProgress: (Int) -> Unit): Result {
        if (image.isEmpty() || image.size > CyanBridgeLineChip.BLUETOOTH.maxImageBytes) return Result.Failed("The firmware file has an unexpected size.")
        if (cancelRequested()) return Result.Cancelled
        step("start") { port.start() }?.let { return it }
        step("describe") { port.describeImage(image.size, checksum(image), crc16Modbus(image)) }?.let { return it }
        var number = 1
        var offset = 0
        while (offset < image.size) {
            if (cancelRequested()) return Result.Cancelled
            val end = minOf(offset + BLOCK_BYTES, image.size)
            step("block $number") { port.sendBlock(number, image.copyOfRange(offset, end)) }?.let { return it }
            offset = end
            number++
            onProgress((offset.toLong() * 100 / image.size).toInt())
        }
        step("verify") { port.verify() }?.let { return it }
        if (!port.isConnected) return Result.Failed(LINK_LOST)
        return if (port.activate() is DfuReply.Ok) Result.Activated else Result.Unknown
    }

    private suspend fun step(name: String, call: suspend () -> DfuReply): Result.Failed? {
        if (!port.isConnected) return Result.Failed(LINK_LOST)
        return when (val reply = call()) {
            DfuReply.Ok -> null
            is DfuReply.Failed -> Result.Failed("The glasses did not accept the update ($name: ${reply.reason}). They keep the firmware they had.")
        }
    }

    companion object {
        const val BLOCK_BYTES = 1024
        private const val LINK_LOST = "The Bluetooth link was lost during the update. The glasses keep the firmware they had."

        /** The sum of all bytes, 16 bits. */
        fun checksum(image: ByteArray): Int = image.fold(0) { sum, byte -> (sum + (byte.toInt() and 0xFF)) and 0xFFFF }

        fun crc16Modbus(image: ByteArray): Int {
            var crc = 0xFFFF
            for (byte in image) {
                crc = crc xor (byte.toInt() and 0xFF)
                repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1 }
            }
            return crc
        }

        /**
         * May [candidate] go to [glasses]? Only an image built for exactly the installed Bluetooth firmware: CyanBridge's
         * own update, or a customer's build. A loose .bin names no base, so it is refused here.
         */
        fun check(candidate: FirmwareCandidate, glasses: FamilyGlassesFirmware): FirmwareCheck {
            val installed = glasses.firmwareVersion.orEmpty()
            val base = candidate.baseFirmwareVersion.orEmpty()
            return when {
                candidate.family != glasses.family || glasses.family != CustomizationFamily.HEYCYAN ->
                    FirmwareCheck.Refused("This firmware is for ${candidate.family.label} glasses, but ${glasses.family.label} glasses are connected.")
                !candidate.fileName.endsWith(".bin", ignoreCase = true) -> FirmwareCheck.Refused("The HeyCyan Bluetooth image must be a .bin")
                candidate.origin == FirmwareOrigin.FILE || base.isBlank() ->
                    FirmwareCheck.Refused("CyanBridge cannot confirm which glasses this file is for. Install the .zip from the CyanBridge firmware email instead.")
                !isExactFirmwareBaseMatch(base, installed) ->
                    FirmwareCheck.Refused("This firmware was built for firmware $base, but the glasses run ${installed.ifBlank { "an unknown version" }}.")
                candidate.image.isEmpty() || candidate.image.size > CyanBridgeLineChip.BLUETOOTH.maxImageBytes ->
                    FirmwareCheck.Refused("The firmware file has an unexpected size.")
                else -> FirmwareCheck.Accepted(candidate.targetVersion, notNewer = false)
            }
        }
    }
}
