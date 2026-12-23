package com.fersaiyan.cyanbridge.localagent.dailysummary

import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs
import com.fersaiyan.cyanbridge.shared.json.optInt
import com.fersaiyan.cyanbridge.shared.json.optJsonObject
import com.fersaiyan.cyanbridge.shared.json.optLong
import com.fersaiyan.cyanbridge.shared.json.parseJsonArray
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlin.math.roundToLong

object DailySummaryBulletRunHistory {
    private data class Run(
        val totalBullets: Int,
        val totalMs: Long,
        val createdAtMs: Long,
    )

    private const val MAX_RUNS = 20

    fun record(
        totalBullets: Int,
        totalMs: Long,
    ) {
        if (totalBullets <= 0 || totalMs <= 0L) return
        val current = loadRuns().toMutableList()
        current += Run(
            totalBullets = totalBullets.coerceAtLeast(1),
            totalMs = totalMs.coerceAtLeast(1L),
            createdAtMs = platformCurrentTimeMillis(),
        )
        val trimmed = current.takeLast(MAX_RUNS)
        MemoryPrefs.DailySummaryBulletRuns.runsJson.set(encode(trimmed))
    }

    fun estimateEtaMs(
        bulletTotal: Int,
        sampleWindow: Int = 3,
    ): Long {
        if (bulletTotal <= 0) return 0L

        val recent = loadRuns().takeLast(sampleWindow.coerceIn(1, 10))
        if (recent.isEmpty()) {
            return (bulletTotal * 1200L).coerceAtLeast(800L)
        }

        val rates = recent.mapNotNull { run ->
            if (run.totalBullets <= 0) null else run.totalMs.toDouble() / run.totalBullets.toDouble()
        }
        val avgMsPerBullet = rates.average().takeIf { it.isFinite() && it > 0.0 } ?: 1200.0
        return (avgMsPerBullet * bulletTotal.toDouble()).roundToLong().coerceAtLeast(600L)
    }

    private fun loadRuns(): List<Run> {
        val raw = MemoryPrefs.DailySummaryBulletRuns.runsJson.get()
        val arr = runCatching { parseJsonArray(raw) }.getOrElse { JsonArray(emptyList()) }
        val out = ArrayList<Run>(arr.size)
        for (i in 0 until arr.size) {
            val obj = arr.optJsonObject(i) ?: continue
            out += Run(
                totalBullets = obj.optInt("total_bullets", 0),
                totalMs = obj.optLong("total_ms", 0L),
                createdAtMs = obj.optLong("created_at_ms", 0L),
            )
        }
        return out
    }

    private fun encode(runs: List<Run>): String {
        return buildJsonArray {
            runs.forEach { run ->
                addJsonObject {
                    put("total_bullets", run.totalBullets)
                    put("total_ms", run.totalMs)
                    put("created_at_ms", run.createdAtMs)
                }
            }
        }.toString()
    }
}
