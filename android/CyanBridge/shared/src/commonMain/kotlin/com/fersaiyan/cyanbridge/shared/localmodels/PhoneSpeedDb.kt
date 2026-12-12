package com.fersaiyan.cyanbridge.shared.localmodels

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One measured phone in the bundled `phone_speed_db.json` (Device Run benches): end of speech -> first spoken phrase
 * of a voice question ([voiceS]) and of a question that needs a photo ([photoS]), with the model ready, and the
 * preparation step's length ([prepareS]). Field names are fixed by the bench pipeline.
 */
@Serializable
data class PhoneSpeedRow(
    /** Build.MODEL, e.g. SM-F956B. */
    val model: String = "",
    @SerialName("soc_manufacturer") val socManufacturer: String = "",
    @SerialName("soc_model") val socModel: String = "",
    @SerialName("ram_tier_gb") val ramTierGb: Double = 0.0,
    /** The backend the app picks by default on this phone: GPU, CPU or NPU. */
    @SerialName("backend_default") val backendDefault: String = "",
    @SerialName("model_id") val modelId: String = "",
    @SerialName("prepare_s") val prepareS: Double? = null,
    @SerialName("voice_s") val voiceS: Double? = null,
    @SerialName("photo_s") val photoS: Double? = null,
    @SerialName("photo_attached_voice_s") val photoAttachedVoiceS: Double? = null,
    /** Set by the bench pipeline on rows whose terms forbid publishing them (Google Tensor NPU): never shipped, never matched. */
    val internal: Boolean = false,
    /**
     * "measured" (Device Run benches; the bundled file, which has no such field) or "predicted" (the website's table,
     * /api/public/phone-speed: one row per chip and RAM tier extrapolated from public benchmark scores, shown as a
     * rough estimate). Matched by chip only, never as a similar phone ([PhoneSpeedDb.match]).
     */
    val basis: String = "measured",
) {
    val predicted: Boolean get() = basis.equals("predicted", ignoreCase = true)
}

@Serializable
data class PhoneSpeedDbFile(
    val version: Int = 1,
    val generated: String = "",
    val rows: List<PhoneSpeedRow> = emptyList(),
)

/**
 * How a [PhoneSpeedRow] was matched to this phone: its chip, a variant of its chip (same base code, e.g. MT6769V/CB
 * and MT6769V/CZ or MT6769), its model name, or similar phones (a rough estimate).
 */
enum class PhoneSpeedMatchKind { SOC, SOC_FAMILY, MODEL, SIMILAR }

data class PhoneSpeedMatch(val row: PhoneSpeedRow, val kind: PhoneSpeedMatchKind)

/** What the matcher knows about this phone (Android: Build.SOC_MANUFACTURER/SOC_MODEL on API 31+, Build.MODEL). */
data class PhoneSpeedDevice(
    val socManufacturer: String?,
    val socModel: String?,
    val model: String?,
    val ramTierGb: Double,
    /** The backend the model would use here (LocalComputeBackend name: GPU, CPU, NPU_EXPERIMENTAL). */
    val backend: String?,
)

/** Reads `phone_speed_db.json` and finds this phone's expected answer times for a model. */
object PhoneSpeedDb {
    private val json = Json { ignoreUnknownKeys = true }

    /** The rows of [text] without internal ones; empty when the file can't be read. */
    fun parse(text: String): List<PhoneSpeedRow> =
        runCatching { json.decodeFromString(PhoneSpeedDbFile.serializer(), text).rows }
            .getOrDefault(emptyList())
            .filter { !it.internal && it.voiceS != null }

    /**
     * This phone's row for [modelId]: same chip (manufacturer and model) first, then a variant of the chip (same base
     * code; measured rows before predicted ones in both), then the same Build.MODEL, then
     * phones with the same backend class and RAM tier (the nearest lower tier when none has the same; the slowest of
     * them, so the estimate errs on the slow side). Null when nothing fits.
     */
    fun match(rows: List<PhoneSpeedRow>, device: PhoneSpeedDevice, modelId: String): PhoneSpeedMatch? {
        val forModel = rows.filter { !it.internal && it.modelId == modelId && it.voiceS != null }
        if (forModel.isEmpty()) return null
        val socMan = device.socManufacturer?.trim().orEmpty()
        val socModel = device.socModel?.trim().orEmpty()
        if (socMan.isNotEmpty() && socModel.isNotEmpty() && !socModel.equals("unknown", ignoreCase = true)) {
            val sameSoc = forModel.filter {
                it.socManufacturer.trim().equals(socMan, ignoreCase = true) && it.socModel.trim().equals(socModel, ignoreCase = true)
            }
            best(sameSoc.measuredFirst(), device)?.let { return PhoneSpeedMatch(it, PhoneSpeedMatchKind.SOC) }
        }
        // A variant of the chip: the row whose base code is the longest prefix of this chip's (MT6833GP finds its own
        // row before MT6833's; MT6789V/CD finds MT6789).
        val family = chipFamily(socModel)
        if (family != null) {
            val candidates = forModel.mapNotNull { row ->
                val rowFamily = chipFamily(row.socModel) ?: return@mapNotNull null
                val sameMaker = socMan.isEmpty() || row.socManufacturer.isBlank() ||
                    row.socManufacturer.trim().equals(socMan, ignoreCase = true)
                if (sameMaker && rowFamily.length >= MIN_CHIP_CODE && family.startsWith(rowFamily)) row to rowFamily.length else null
            }
            val longest = candidates.maxOfOrNull { it.second }
            val sameFamily = candidates.filter { it.second == longest }.map { it.first }
            best(sameFamily.measuredFirst(), device)?.let { return PhoneSpeedMatch(it, PhoneSpeedMatchKind.SOC_FAMILY) }
        }
        // The fallbacks read measured phones only: predicted rows are per chip, and the slowest of them would stand
        // in for every unknown phone.
        val measured = forModel.filter { !it.predicted }
        val name = device.model?.trim().orEmpty()
        if (name.isNotEmpty()) {
            val sameModel = measured.filter { it.model.trim().equals(name, ignoreCase = true) }
            best(sameModel, device)?.let { return PhoneSpeedMatch(it, PhoneSpeedMatchKind.MODEL) }
        }
        val backend = backendClass(device.backend) ?: return null
        if (device.ramTierGb <= 0.0) return null
        val sameBackend = measured.filter { backendClass(it.backendDefault) == backend }
        val tier = sameBackend.filter { it.ramTierGb == device.ramTierGb }.ifEmpty {
            val lower = sameBackend.filter { it.ramTierGb < device.ramTierGb }
            val nearest = lower.maxOfOrNull { it.ramTierGb } ?: return null
            lower.filter { it.ramTierGb == nearest }
        }
        return tier.maxByOrNull { it.voiceS ?: 0.0 }?.let { PhoneSpeedMatch(it, PhoneSpeedMatchKind.SIMILAR) }
    }

    /** Typical preparation length for [modelId] with [backend] when this phone has no row: the slowest such phone. */
    fun typicalPrepareSeconds(rows: List<PhoneSpeedRow>, modelId: String, backend: String?): Double? {
        val forModel = rows.filter { !it.internal && it.modelId == modelId && it.prepareS != null }
        val cls = backendClass(backend)
        return (forModel.filter { backendClass(it.backendDefault) == cls }.ifEmpty { forModel }).maxOfOrNull { it.prepareS!! }
    }

    /**
     * A chip's base code, upper case: the part before '/' without a trailing variant letter after a digit
     * ("MT6769V/CB" and "mt6769" -> "MT6769"); null for an empty or "unknown" chip.
     */
    fun chipFamily(socModel: String?): String? {
        val base = socModel?.substringBefore('/')?.trim()?.uppercase().orEmpty()
        if (base.isEmpty() || base == "UNKNOWN") return null
        return if (base.length > 2 && base.last().isLetter() && base[base.length - 2].isDigit()) base.dropLast(1) else base
    }

    /** Shortest base code the variant match accepts (MT6769, SM8650, S5E8835). */
    private const val MIN_CHIP_CODE = 5

    private fun List<PhoneSpeedRow>.measuredFirst(): List<PhoneSpeedRow> = filter { !it.predicted }.ifEmpty { this }

    /** GPU, CPU or NPU (NPU_EXPERIMENTAL counts as NPU). */
    fun backendClass(backend: String?): String? {
        val b = backend?.trim()?.uppercase().orEmpty()
        return when {
            b.isEmpty() -> null
            b.startsWith("NPU") -> "NPU"
            b.startsWith("GPU") -> "GPU"
            b.startsWith("CPU") -> "CPU"
            else -> b
        }
    }

    /** Among rows of the same phone: the same RAM tier, then the same backend, then the slowest. */
    private fun best(rows: List<PhoneSpeedRow>, device: PhoneSpeedDevice): PhoneSpeedRow? {
        if (rows.isEmpty()) return null
        val byTier = rows.filter { it.ramTierGb == device.ramTierGb }.ifEmpty { rows }
        val byBackend = backendClass(device.backend)?.let { b -> byTier.filter { backendClass(it.backendDefault) == b } }.orEmpty().ifEmpty { byTier }
        val byName = byBackend.filter { device.model != null && it.model.equals(device.model.trim(), ignoreCase = true) }.ifEmpty { byBackend }
        return byName.maxByOrNull { it.voiceS ?: 0.0 }
    }
}

/**
 * What the download popup tells the user before a local model downloads (onboarding and Settings ▸ Local models): the
 * download size and time, the one-time preparation, and expected answer times on this phone. Built by the platform
 * (Android: localmodels/readiness/PhoneSpeedEstimates), formatted by the shared ModelExpectationText.
 */
data class ModelExpectation(
    val modelName: String,
    val downloadBytes: Long,
    /** The last measured download rate in this app session (bytes/s); null: "depends on your connection". */
    val measuredRateBytesPerSecond: Double? = null,
    /** The model has the one-time optimization step (LiteRT models; llama.cpp models load without one). */
    val optimizes: Boolean = true,
    /** The preparation step's typical length here; null: unknown (a typical length is shown). */
    val prepareSeconds: Double? = null,
    val voiceMs: Long? = null,
    val photoMs: Long? = null,
    val source: Source = Source.UNKNOWN,
    /** Voice answers would take too long (the speed probe's too_slow threshold): mention free cloud questions. */
    val tooSlow: Boolean = false,
) {
    enum class Source {
        /** This phone's own speed check (a model prepared here before). */
        MEASURED,

        /** Benches of this phone (same chip or model). */
        PHONE,

        /** Phones with the same RAM and processor type: a rough estimate. */
        SIMILAR,

        /** Not measured: the app measures it in the optimization step. */
        UNKNOWN,
    }
}

/** The measured answer times shown in Settings ▸ Local models for the selected model (PhoneSpeed.verdict). */
data class PhoneSpeedLine(val voiceMs: Long, val photoMs: Long?)
