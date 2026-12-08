package com.fersaiyan.cyanbridge.localmodels.device

/**
 * The processor an on-device model starts on when the user has not chosen one (owner, 2026-12-07), on both platforms
 * (Android: LocalBackendDefaults; iOS: IosLocalModels). Below 8 GB of RAM ([RamTier], the rounded size the app shows)
 * the CPU, from 8 GB the GPU. On 4 GB Android phones the GPU path was killed for memory or failed every question while
 * the CPU answered; on 6 GB phones the GPU's first load took 24-89 s against about 1 s cached on the CPU. On iOS the
 * CPU also answers with the phone locked, where iOS refuses GPU (Metal) work.
 */
object LocalBackendRamDefault {
    /** RAM tier from which models default to the GPU. */
    const val GPU_DEFAULT_MIN_RAM_GB = 8.0

    /** True when a phone with [ramGb] (its [RamTier]) starts models on the GPU; 0 (unknown) keeps the GPU. */
    fun gpuByDefault(ramGb: Double): Boolean = !(ramGb > 0.0 && ramGb < GPU_DEFAULT_MIN_RAM_GB)
}
