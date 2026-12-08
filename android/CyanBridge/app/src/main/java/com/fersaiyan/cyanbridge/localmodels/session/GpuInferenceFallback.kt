package com.fersaiyan.cyanbridge.localmodels.session

import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import kotlin.coroutines.cancellation.CancellationException

/**
 * A LiteRT-LM model that loads on the GPU but fails its first answer (Adreno 610, 2026-12-06: every question failed
 * with "Failed to invoke the compiled model", Status 13; the load-time GPU-to-CPU fallback never saw it) is reloaded on
 * the CPU and the request retried once. The model then stays on the CPU for this app build: a new build tries the GPU
 * again. Pure bookkeeping; [LocalChatSessionManager] does the reload.
 */
object GpuInferenceFallback {
    fun entry(modelId: String, build: Int) = "$modelId@$build"

    fun isMarked(stored: String?, modelId: String, build: Int): Boolean =
        stored.orEmpty().split(',').any { it == entry(modelId, build) }

    /** [stored] plus this model; entries of older builds are dropped. */
    fun mark(stored: String?, modelId: String, build: Int): String =
        (stored.orEmpty().split(',').filter { it.isNotBlank() && it.endsWith("@$build") && it != entry(modelId, build) } +
            entry(modelId, build)).joinToString(",")

    /** The backend to load: the CPU for a marked model that would start on the GPU. */
    fun backendFor(requested: LocalComputeBackend, marked: Boolean): LocalComputeBackend =
        if (marked && requested == LocalComputeBackend.GPU) LocalComputeBackend.CPU else requested

    /** Reload on the CPU and retry: a LiteRT-LM GPU load that has not answered yet failed for a reason other than a stop. */
    fun shouldRetryOnCpu(liteRt: Boolean, activeBackend: LocalComputeBackend?, answeredSinceLoad: Boolean, error: Throwable): Boolean =
        liteRt && activeBackend == LocalComputeBackend.GPU && !answeredSinceLoad && error !is CancellationException
}
