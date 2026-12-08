package com.fersaiyan.cyanbridge.localmodels.device

/**
 * Free storage a model needs to START, as opposed to the download-time check (package size plus headroom, and the
 * catalog's minStorageGb). Loading an installed model writes only LiteRT-LM's weight caches (LiteRtCacheFiles.dir, in
 * no_backup/), once: the
 * first Gemma 4 E2B load wrote 788 + 217 + 91 MB of XNNPACK caches (1.1 GB for a 2.58 GB package). The catalog's
 * 4.5 GB minimum must not apply after the download (2026-12-05: 4.4 GB free after downloading E2B made every question
 * fail with "Not enough free storage. Need about 4.50 GB." while the notification said ready).
 */
object ModelLoadStorage {
    /** Kept free in any case (logs, recordings, the runtime's own temporary files). */
    const val MARGIN_BYTES = 200L * 1024 * 1024

    /** Weight caches as a share of the package (E2B: 1.1 GB / 2.58 GB, rounded up). */
    const val CACHE_FRACTION = 0.45

    enum class Decision {
        /** Load as usual (caches written, or already there). */
        LOAD,
        /** Room to load but not for the weight caches: load without them (slower loads, same answers). */
        LOAD_WITHOUT_CACHE,
        /** Not even [MARGIN_BYTES] free: fail with a storage message instead of claiming ready. */
        NOT_ENOUGH,
        /** Room for the other caches but not the optional Adreno GPU weight cache: load with the runtime's default. */
        LOAD_WITHOUT_GPU_WEIGHT_CACHE,
    }

    /**
     * A GPU load that also writes a GPU weight cache (Mali always; Adreno with GpuWeightCache.adrenoCacheOn): Device Run
     * 2026-12-07, Gemma 4 E2B 2.58 GB: A35 (Mali) 2011 MB of caches, Fold6 with the Adreno weight cache +746 MB.
     */
    const val GPU_WEIGHT_CACHE_FRACTION = 0.80

    fun cacheBytes(modelBytes: Long, gpuWeightCache: Boolean = false): Long =
        (modelBytes * if (gpuWeightCache) GPU_WEIGHT_CACHE_FRACTION else CACHE_FRACTION).toLong()

    /**
     * [gpuWeightCacheOptional]: the GPU weight cache is the Adreno setting (convertWeightsOnGpu=false), which a load can
     * do without; Mali writes it whenever caches are on.
     */
    fun decide(
        freeBytes: Long, modelBytes: Long, writesCache: Boolean, cachePresent: Boolean,
        gpuWeightCache: Boolean = false, gpuWeightCacheOptional: Boolean = false,
    ): Decision = when {
        freeBytes < MARGIN_BYTES -> Decision.NOT_ENOUGH
        !writesCache || cachePresent -> Decision.LOAD
        freeBytes >= cacheBytes(modelBytes, gpuWeightCache) + MARGIN_BYTES -> Decision.LOAD
        gpuWeightCache && gpuWeightCacheOptional && freeBytes >= cacheBytes(modelBytes) + MARGIN_BYTES -> Decision.LOAD_WITHOUT_GPU_WEIGHT_CACHE
        else -> Decision.LOAD_WITHOUT_CACHE
    }

    /**
     * LiteRT-LM's cache files for [modelFileName] among [cacheFileNames] (LiteRtCacheFiles.dir: XNNPACK and GPU weight
     * caches). [gpuWeightCache]: the load also writes a GPU weight cache, which must be there too.
     */
    fun cachePresent(cacheFileNames: List<String>, modelFileName: String, gpuWeightCache: Boolean = false): Boolean {
        val base = modelFileName.substringBeforeLast('.')
        val mine = cacheFileNames.filter { it.contains(base) }
        val weights = mine.any { it.endsWith("_mldrift_weight_cache.bin") }
        return if (gpuWeightCache) weights else weights || mine.any { it.endsWith(".xnnpack_cache") }
    }

    fun notEnoughMessage(freeBytes: Long): String =
        "Not enough free storage to start the model: about ${freeBytes / (1024 * 1024)} MB free. " +
            "Free at least ${MARGIN_BYTES / (1024 * 1024)} MB and ask again."
}
