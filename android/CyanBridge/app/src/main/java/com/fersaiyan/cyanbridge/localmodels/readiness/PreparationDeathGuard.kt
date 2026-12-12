package com.fersaiyan.cyanbridge.localmodels.readiness

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.LocalModelRegistry
import com.fersaiyan.cyanbridge.shared.prefs.edit
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.remove
import com.fersaiyan.cyanbridge.shared.prefs.set

/**
 * The in-progress marker of a model's preparation and what a process death during it does ([InterruptedPreparation]):
 * the marker is written before the load and removed when the preparation ends; one still set from another process at
 * the next app open or preparation is that process's death.
 */
object PreparationDeathGuard {
    private const val TAG = "PreparationDeathGuard"

    fun begin(context: Context, model: InstalledLocalModel, fingerprint: PreparationFingerprint) {
        val marker = InterruptedPreparation.Marker(Process.myPid(), fingerprint.backend, fingerprint.encode())
        // Synchronous: the process may die seconds later.
        LocalModelRegistry.edit(context, commit = true) { this[LocalModelRegistry.preparing[model.id]] = marker.encode() }
    }

    fun end(context: Context, model: InstalledLocalModel) {
        LocalModelRegistry.preparing[model.id].remove(context)
    }

    /** Evaluates a marker left by a dead process (app open, before a preparation). */
    fun checkAfterRestart(context: Context, model: InstalledLocalModel) {
        val marker = InterruptedPreparation.Marker.decode(LocalModelRegistry.preparing[model.id][context]) ?: return
        if (marker.pid == Process.myPid()) return
        LocalModelRegistry.preparing[model.id].remove(context)
        val reason = exitReason(context, marker.pid)
        val abnormal = InterruptedPreparation.abnormal(Build.VERSION.SDK_INT, reason)
        val decision = InterruptedPreparation.afterDeath(marker, abnormal, LocalModelRegistry.preparationDeaths[model.id][context])
        LocalModelRegistry.preparationDeaths[model.id][context] = decision.deaths
        Log.w(TAG, "Preparation of ${model.id} ended with its process (reason=$reason, ${marker.backend}): ${decision.outcome}")
        when (decision.outcome) {
            InterruptedPreparation.Outcome.IGNORED, InterruptedPreparation.Outcome.COUNTED -> Unit
            InterruptedPreparation.Outcome.CPU_FALLBACK -> {
                val settings = LocalModelSettingsRepository.getForModel(context, model.id)
                LocalModelRegistry.cpuFallback[model.id][context] = "${settings.computeBackend.name}|${settings.computeBackendExplicit}"
                LocalModelSettingsRepository.saveForModel(
                    context,
                    model.id,
                    settings.copy(computeBackend = LocalComputeBackend.CPU, computeBackendExplicit = true),
                )
            }
            InterruptedPreparation.Outcome.FAILED -> {
                LocalModelRegistry.preparedFingerprint[model.id][context] = PreparationFingerprint.FAILED_PREFIX + marker.fingerprint
                LocalModelReadinessMonitor.markPrepared(context, model.id)
            }
        }
    }

    /** The model runs on the CPU because its GPU preparation died twice (its settings show why, with "Try GPU again"). */
    fun movedToCpu(context: Context, modelId: String): Boolean = LocalModelRegistry.cpuFallback[modelId][context] != null

    /** "Try GPU again": the backend from before the move, and the death count starts over. */
    fun retryGpu(context: Context, modelId: String) {
        val stored = LocalModelRegistry.cpuFallback[modelId][context]?.split('|') ?: return
        val backend = runCatching { LocalComputeBackend.valueOf(stored[0]) }.getOrDefault(LocalComputeBackend.GPU)
        val settings = LocalModelSettingsRepository.getForModel(context, modelId)
        LocalModelSettingsRepository.saveForModel(
            context,
            modelId,
            settings.copy(computeBackend = backend, computeBackendExplicit = stored.getOrNull(1).toBoolean()),
        )
        forget(context, modelId)
    }

    /** The user picked another backend in the settings: the note goes and the count starts over. */
    fun forget(context: Context, modelId: String) {
        LocalModelRegistry.cpuFallback[modelId].remove(context)
        LocalModelRegistry.preparationDeaths[modelId].remove(context)
    }

    private fun exitReason(context: Context, pid: Int): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .getHistoricalProcessExitReasons(context.packageName, pid, 1)
                .firstOrNull()?.reason
        }.getOrNull()
    }
}
