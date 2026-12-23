package com.fersaiyan.cyanbridge.shared.localmodels

/**
 * A question for the on-device model while the iPhone is locked (or the app is behind another one) and the model is set
 * to the GPU, which iOS refuses there. In this order: the same model on the CPU when it is small enough to load in the
 * background; the cloud, only when a user setting allows cloud answers; otherwise the app says why it cannot answer and
 * answers when it is opened.
 */
object LockedPhoneAnswers {
    enum class Plan { CPU, CLOUD, WAIT_FOR_APP }

    /**
     * iOS ends an app that loads too much or runs too long in the background: the model must be this small a part of the
     * phone's memory, and this much background time must be left for loading and answering.
     */
    private const val MAX_MODEL_SHARE_OF_RAM = 0.15
    const val MIN_BACKGROUND_SECONDS = 20.0

    fun plan(modelBytes: Long, ramGb: Double, backgroundSecondsLeft: Double, cloudAllowed: Boolean): Plan = when {
        cpuFits(modelBytes, ramGb, backgroundSecondsLeft) -> Plan.CPU
        cloudAllowed -> Plan.CLOUD
        else -> Plan.WAIT_FOR_APP
    }

    fun cpuFits(modelBytes: Long, ramGb: Double, backgroundSecondsLeft: Double): Boolean =
        modelBytes > 0 && ramGb > 0 &&
            modelBytes <= ramGb * 1_000_000_000.0 * MAX_MODEL_SHARE_OF_RAM &&
            backgroundSecondsLeft >= MIN_BACKGROUND_SECONDS
}
