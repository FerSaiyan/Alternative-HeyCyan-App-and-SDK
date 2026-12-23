package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import kotlin.math.roundToInt

/** Clock directions ("at 2 o'clock") from a box's horizontal centre and the glasses camera's field of view. */
object WalkingAidDirections {
    /**
     * Horizontal camera field of view per glasses family, in degrees: the only table of these values.
     *
     * - Mentra Live: 118, the Mentra Bluetooth SDK's `CameraFov.DEFAULT_FOV` (= `MAX_FOV`, the "WIDE" preset;
     *   bluetooth-sdk 3.2.0-dev.227). CyanBridge does not change the camera FOV. The SDK does not say whether the
     *   value is horizontal or diagonal.
     * - Every other family (HeyCyan, EyeVue, TuneBuds, Meta Ray-Ban, MoYoung, MYVU, ...): no value in the repo, the
     *   vendor SDKs or their docs, so [DEFAULT_HORIZONTAL_FOV_DEGREES] is used. UNVERIFIED: measure on the glasses.
     */
    private val HORIZONTAL_FOV_DEGREES: Map<DeviceClass, Float> = mapOf(
        DeviceClass.MENTRA_LIVE to 118f,
    )

    /** Unverified default for glasses without a known field of view (typical wide smart-glasses camera). */
    const val DEFAULT_HORIZONTAL_FOV_DEGREES = 100f

    fun horizontalFovDegrees(deviceClass: DeviceClass?): Float =
        HORIZONTAL_FOV_DEGREES[deviceClass] ?: DEFAULT_HORIZONTAL_FOV_DEGREES

    /**
     * Clock hour for a box centred at [centerX] (0 = left edge, 1 = right edge): angle = (x - 0.5) * FOV, 30 degrees
     * per hour, 12 = ahead, 1-3 on the right, 9-11 on the left (clamped to 9..3).
     */
    fun clockHour(centerX: Float, fovDegrees: Float): Int {
        if (!centerX.isFinite() || !fovDegrees.isFinite()) return 12
        val angle = (centerX.coerceIn(0f, 1f) - 0.5f) * fovDegrees
        val offset = (angle / 30f).roundToInt().coerceIn(-3, 3)
        return if (offset <= 0) 12 + offset else offset
    }
}
