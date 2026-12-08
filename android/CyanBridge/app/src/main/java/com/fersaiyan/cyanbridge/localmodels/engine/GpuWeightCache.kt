package com.fersaiyan.cyanbridge.localmodels.engine

import android.content.Context
import android.os.Build
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
import com.fersaiyan.cyanbridge.shared.prefs.get

/**
 * GPU weight cache (patched LiteRT-LM patch C, CHANGES.md). By default the GPU executor converts the weights on the GPU
 * at every load and, on Adreno, writes no weight cache; with convertWeightsOnGpu=false it writes them once (~750 MB for
 * Gemma 4 E2B, a ~38 s first load on the Fold6) and later loads map them (warm init 4.8-5.9 s -> 2.1 s, TTFT 0.64 ->
 * 0.47 s, ~630 MB more PSS). Mali writes the cache either way. Pref question_routing/adreno_weight_cache, on by default since 2026-12-07 (the
 * preparation step does the slow first load; the load storage gate reserves ~750 MB or loads without it).
 */
object GpuWeightCache {
    /** Instrumentation: forces the setting (null: the pref decides). */
    @Volatile var override: Boolean? = null

    /** Snapdragon SoCs have Adreno GPUs. */
    val isAdreno: Boolean by lazy {
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else ""
        soc.equals("QTI", ignoreCase = true) || soc.equals("Qualcomm", ignoreCase = true) ||
            Build.HARDWARE.startsWith("qcom", ignoreCase = true)
    }

    /** convertWeightsOnGpu=false is set on this phone's GPU loads (needs the patched runtime). */
    fun adrenoCacheOn(context: Context): Boolean =
        LiteRtLmPatches.GPU_WEIGHT_CONFIG && isAdreno && (override ?: QuestionRouting.adrenoWeightCache[context])

    /** A GPU load writes a GPU weight cache file: Mali always, Adreno with [adrenoCacheOn]. */
    fun writesWeightCache(context: Context): Boolean = !isAdreno || adrenoCacheOn(context)
}
