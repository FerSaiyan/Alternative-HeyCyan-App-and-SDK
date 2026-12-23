package com.fersaiyan.cyanbridge.localagent.dailysummary

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.fersaiyan.cyanbridge.shared.ui.localagent.DailySummaryWork
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import java.util.concurrent.atomic.AtomicReference

class DailySummaryRegenerateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = supervisorScope {
        val date = inputData.getString(KEY_DATE)?.trim().orEmpty()
        if (date.isBlank()) {
            return@supervisorScope Result.failure(workDataOf(KEY_ERROR to "Missing summary date"))
        }

        val progress = DailySummaryProgress.start(
            engine = DailySummaryGenerator.engine(applicationContext),
            providerHint = DailySummaryGenerator.providerHint(applicationContext),
            date = date,
        )
        val bullets = AtomicReference<DailySummaryEngine.BulletProgress?>(null)
        setProgress(progressData(progress.queued))

        val ticker = launch {
            while (isActive) {
                setProgress(progressData(progress.now(bullets.get())))
                delay(500L)
            }
        }

        val generation = DailySummaryGenerator.generateAndStore(
            context = applicationContext,
            date = date,
            onBulletProgress = bullets::set,
        )
        ticker.cancel()

        return@supervisorScope generation.fold(
            onSuccess = { file ->
                setProgress(progressData(progress.completed(bullets.get())))
                Result.success(
                    workDataOf(
                        KEY_DATE to date,
                        KEY_OUTPUT_PATH to file.absolutePath,
                    ),
                )
            },
            onFailure = { err ->
                Result.failure(
                    workDataOf(
                        KEY_DATE to date,
                        KEY_ERROR to (err.message ?: "Failed to regenerate summary"),
                    ),
                )
            },
        )
    }

    private fun progressData(work: DailySummaryWork): Data = workDataOf(
        KEY_PROGRESS_PERCENT to work.percent.coerceIn(0, 100),
        KEY_ETA_MS to work.etaMs.coerceAtLeast(0L),
        KEY_STAGE to work.stage,
        KEY_PROVIDER to work.provider,
        KEY_SAMPLE_COUNT to work.sampleCount.coerceAtLeast(0),
        KEY_BULLET_DONE to work.bulletDone.coerceAtLeast(0),
        KEY_BULLET_TOTAL to work.bulletTotal.coerceAtLeast(0),
    )

    companion object {
        const val KEY_DATE = "key_date"
        const val KEY_OUTPUT_PATH = "key_output_path"
        const val KEY_ERROR = "key_error"

        const val KEY_PROGRESS_PERCENT = "key_progress_percent"
        const val KEY_ETA_MS = "key_eta_ms"
        const val KEY_STAGE = "key_stage"
        const val KEY_PROVIDER = "key_provider"
        const val KEY_SAMPLE_COUNT = "key_sample_count"
        const val KEY_BULLET_DONE = "key_bullet_done"
        const val KEY_BULLET_TOTAL = "key_bullet_total"

        fun uniqueWorkName(date: String): String = "daily_summary_regen_${date.trim()}"

        fun buildRequest(date: String) = OneTimeWorkRequestBuilder<DailySummaryRegenerateWorker>()
            .setInputData(workDataOf(KEY_DATE to date.trim()))
            .build()
    }
}
