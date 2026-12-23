package com.fersaiyan.cyanbridge.localagent.dailysummary

import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.ui.localagent.DailySummaryWork

/** How far a running summary is, from the bullets already written and how long recent runs took. */
class DailySummaryProgress private constructor(
    private val estimate: DailySummaryRunHistory.Estimate,
    private val expectedTotalMs: Long,
    private val bulletTotal: Int,
) {
    private val startedAtMs = platformCurrentTimeMillis()

    val queued: DailySummaryWork
        get() = work(percent = 1, etaMs = expectedTotalMs, stage = "Preparing prompt", bulletDone = 0, bulletTotal = bulletTotal)

    fun completed(done: DailySummaryEngine.BulletProgress?): DailySummaryWork = work(
        percent = 100,
        etaMs = 0L,
        stage = "Completed",
        bulletDone = done?.done ?: 0,
        bulletTotal = done?.total ?: bulletTotal,
    )

    fun now(bullets: DailySummaryEngine.BulletProgress?): DailySummaryWork {
        val elapsed = (platformCurrentTimeMillis() - startedAtMs).coerceAtLeast(0L)
        val total = expectedTotalMs.coerceAtLeast(2_000L)
        val bulletDone = (bullets?.done ?: 0).coerceAtLeast(0)
        val bulletTotal = (bullets?.total ?: bulletTotal).coerceAtLeast(0)
        if (bulletTotal > 0 && bulletDone < bulletTotal) {
            val ratio = bulletDone.toDouble() / bulletTotal.toDouble()
            return work(
                percent = (ratio * 85.0).toInt().coerceIn(1, 94),
                etaMs = DailySummaryBulletRunHistory.estimateEtaMs((bulletTotal - bulletDone).coerceAtLeast(0)),
                stage = "Inferring bullets ($bulletDone/$bulletTotal)",
                bulletDone = bulletDone,
                bulletTotal = bulletTotal,
            )
        }
        return work(
            percent = ((elapsed.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(1, 95),
            etaMs = (total - elapsed).coerceAtLeast(0L),
            stage = if (elapsed < estimate.expectedPromptMs) "Processing prompt" else "Generating summary",
            bulletDone = bulletDone,
            bulletTotal = bulletTotal,
        )
    }

    private fun work(percent: Int, etaMs: Long, stage: String, bulletDone: Int, bulletTotal: Int) = DailySummaryWork(
        state = DailySummaryWork.State.RUNNING,
        percent = percent,
        etaMs = etaMs,
        stage = stage,
        provider = estimate.provider,
        sampleCount = estimate.sampleCount,
        bulletDone = bulletDone,
        bulletTotal = bulletTotal,
    )

    companion object {
        fun start(engine: DailySummaryEngine, providerHint: String, date: String): DailySummaryProgress {
            val inputTokens = engine.estimateInputTokensForDate(date)
            val bulletTotal = engine.estimateBulletEventsForDate(date)
            val estimate = DailySummaryRunHistory.estimate(providerHint = providerHint, inputTokens = inputTokens)
            return DailySummaryProgress(
                estimate = estimate,
                expectedTotalMs = estimate.expectedTotalMs + DailySummaryBulletRunHistory.estimateEtaMs(bulletTotal),
                bulletTotal = bulletTotal,
            )
        }
    }
}
