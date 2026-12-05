package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * Phone vibration for urgent Walking warnings (the glasses have no motor). Accessibility usage: the system applies
 * the wearer's vibration settings (the "Vibration & haptics" switch and intensity), and accessibility vibrations
 * are not dropped by silent ringer mode.
 */
object WalkingAidHaptics {
    private const val TAG = "WalkingAidHaptics"
    const val WARNING_VIBRATION_MS = 300L

    /** Kinds that also vibrate: something approaching in the path, and a step or curb. */
    fun vibratesFor(kind: String?): Boolean = kind == "approaching" || kind == "ground"

    fun vibrateWarning(context: Context) {
        if (!WalkingAidPreferences.isPhoneVibrationEnabled(context)) return
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }
        if (vibrator == null || !vibrator.hasVibrator()) return
        val effect = VibrationEffect.createOneShot(WARNING_VIBRATION_MS, VibrationEffect.DEFAULT_AMPLITUDE)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ACCESSIBILITY))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(
                    effect,
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY).build(),
                )
            }
        }.onFailure { Log.w(TAG, "Warning vibration failed: ${it.message}") }
    }
}
