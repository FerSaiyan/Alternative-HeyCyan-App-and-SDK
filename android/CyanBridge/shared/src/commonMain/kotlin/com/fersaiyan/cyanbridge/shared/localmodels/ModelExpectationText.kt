package com.fersaiyan.cyanbridge.shared.localmodels

import com.fersaiyan.cyanbridge.shared.format.formatFixed
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import kotlin.math.ceil
import kotlin.math.max
import org.jetbrains.compose.resources.getString

/** Sizes and rates as the strip and the download popup show them: GB with one decimal from 1 GB, else whole MB. */
object ModelSetupFormat {
    private const val MB = 1_000_000.0
    private const val GB = 1_000_000_000.0

    /** The number and whether it is in GB (else MB). */
    fun size(bytes: Long): Pair<String, Boolean> =
        if (bytes >= GB) formatFixed(bytes / GB, 1) to true else formatFixed(max(0.0, bytes / MB), 0) to false

    /** MB/s: one decimal below 10 MB/s. */
    fun rateMbPerS(bytesPerSecond: Double): String {
        val mb = max(0.0, bytesPerSecond / MB)
        return formatFixed(mb, if (mb < 10.0) 1 else 0)
    }

    /** Whole minutes for a duration (at least 1). */
    fun minutes(seconds: Double): Int = max(1, ceil(seconds / 60.0).toInt())

    suspend fun sizeText(bytes: Long): String {
        val (number, gb) = size(bytes)
        return getString(if (gb) Res.string.model_setup_gb else Res.string.model_setup_mb, number)
    }
}

/** The popup's lines for a [ModelExpectation] (onboarding dialog and Settings ▸ Local models' ScreenDialog). */
object ModelExpectationText {
    data class Texts(val title: String, val lines: List<String>, val confirm: String) {
        val message: String get() = lines.joinToString("\n\n")
    }

    suspend fun texts(e: ModelExpectation): Texts {
        val size = ModelSetupFormat.sizeText(e.downloadBytes)
        val rate = e.measuredRateBytesPerSecond?.takeIf { it > 0.0 }
        val lines = mutableListOf<String>()
        lines += if (rate != null) {
            getString(Res.string.model_expect_download_time, size, ModelSetupFormat.minutes(e.downloadBytes / rate))
        } else {
            getString(Res.string.model_expect_download, size)
        }
        if (e.optimizes) lines += getString(Res.string.model_expect_prepare, ModelSetupTracker.prepareMinutes(e.prepareSeconds))
        // Unknown phones are measured in the optimization step (no line without one).
        val answers = answersLine(e)
        if (answers != null) lines += answers else if (e.optimizes) lines += getString(Res.string.model_expect_unknown)
        if (e.tooSlow) lines += getString(Res.string.model_expect_slow, FreeCloudFallback.DAILY_FREE_QUESTIONS)
        return Texts(getString(Res.string.model_expect_title), lines, getString(Res.string.model_expect_confirm))
    }

    private suspend fun answersLine(e: ModelExpectation): String? {
        val voice = e.voiceMs ?: return null
        val prefix = when (e.source) {
            ModelExpectation.Source.MEASURED -> getString(Res.string.model_expect_source_measured)
            ModelExpectation.Source.PHONE -> getString(Res.string.model_expect_source_phone)
            ModelExpectation.Source.SIMILAR -> getString(Res.string.model_expect_source_similar)
            ModelExpectation.Source.UNKNOWN -> return null
        }
        return "$prefix ${timesText(voice, e.photoMs)}"
    }

    /** "voice answers in about X s, photo answers in about Y s." with WeakPhone's rounding. */
    suspend fun timesText(voiceMs: Long, photoMs: Long?): String =
        if (photoMs != null) {
            getString(Res.string.model_expect_times, WeakPhone.voiceSeconds(voiceMs), WeakPhone.photoSeconds(photoMs))
        } else {
            getString(Res.string.model_expect_times_voice, WeakPhone.voiceSeconds(voiceMs))
        }
}
