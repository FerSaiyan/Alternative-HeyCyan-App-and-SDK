package com.fersaiyan.cyanbridge.localmodels.settings

import com.fersaiyan.cyanbridge.localmodels.device.LocalBackendRamDefault

/**
 * The backend a LiteRT-LM model starts on when the user has not chosen one (owner, 2026-12-07).
 *
 * Below 8 GB of RAM (the rounded tier the app shows, DeviceSnapshot.ramTierGb / RamTier) the CPU: on 4 GB phones the
 * GPU path was LMK-killed on Mali and failed every question on Adreno 610 ("Failed to invoke the compiled model"),
 * while the CPU loaded Gemma 4 E2B in 10-22 s at a 1.7-2.0 GB peak and answered text and audio questions (Device Run,
 * 2026-12-06: Xperia 10 II, XCover Pro, A14 5G, moto g05). The owner moved 6 GB phones to the CPU too (2026-12-07):
 * on A35, Pixel 6a and Xperia 10 V the GPU's first load took 24-89 s (7-13 s cached) and left 0.2-0.8 GB available
 * at peak, while the CPU loaded in about 1 s cached and answered audio questions in 1.6-2.1 s (GPU 1.2-2.7 s).
 * From 8 GB the GPU is the default. The rule itself is shared with iOS ([LocalBackendRamDefault]).
 */
object LocalBackendDefaults {
    /** RAM tier from which LiteRT-LM models default to the GPU. */
    const val GPU_DEFAULT_MIN_RAM_GB = LocalBackendRamDefault.GPU_DEFAULT_MIN_RAM_GB

    /** [ramGb] 0 (unknown) keeps the GPU default. */
    fun liteRt(ramGb: Double): LocalComputeBackend =
        if (LocalBackendRamDefault.gpuByDefault(ramGb)) LocalComputeBackend.GPU else LocalComputeBackend.CPU

    /**
     * The backend a saved setting stands for. Settings saved without [explicit] (the starter download stores a whole
     * settings object, and builds before 2026-12-07 stored the default too) follow the current default, so a default
     * change reaches existing installs; a backend the user picked in the model settings is kept.
     */
    fun resolve(stored: LocalComputeBackend?, explicit: Boolean, default: LocalComputeBackend): LocalComputeBackend =
        if (stored != null && explicit) stored else default
}
