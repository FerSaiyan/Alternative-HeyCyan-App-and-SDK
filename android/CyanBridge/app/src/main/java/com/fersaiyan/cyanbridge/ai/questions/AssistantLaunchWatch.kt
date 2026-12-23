package com.fersaiyan.cyanbridge.ai.questions

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.delay

/**
 * Did the assistant really open? `startActivity` does not throw when Google refuses the start (its screen closes at
 * once) or when Android blocks it because CyanBridge is not on the screen, so this looks at what the phone does next:
 * another app starts recording, or CyanBridge's own screen loses the front and does not get it back.
 */
internal class AssistantLaunchWatch(
    private val phone: PhoneState,
    private val timeoutMs: Long = TIMEOUT_MS,
) {
    interface PhoneState {
        /** CyanBridge's screen is in front and usable (screen on, unlocked). */
        val appInFront: Boolean

        /** The screen is on and unlocked. */
        val screenUsable: Boolean

        /** Audio sessions recording now, of any app. */
        val recordings: Set<Int>

        /** Android refuses starts from this app now: it is not on the screen and may not draw over other apps. */
        val startsBlocked: Boolean
    }

    /** What the phone looked like before the start. */
    inner class Start internal constructor(private val wasInFront: Boolean, private val recordings: Set<Int>, val blocked: Boolean) {
        /**
         * [countAway] off: Android shows its app chooser for this start, which covers CyanBridge without any assistant.
         * Null when nothing can tell: [countRecording] is off and CyanBridge was not in front.
         */
        suspend fun opened(countRecording: Boolean, countAway: Boolean = true): Boolean? {
            if (!countRecording && !wasInFront) return if (blocked) false else null
            var waited = 0L
            var awayMs = 0L
            while (waited < timeoutMs) {
                delay(STEP_MS)
                waited += STEP_MS
                if (countRecording && (phone.recordings - recordings).isNotEmpty()) return true
                // A refused start covers the app for a moment only. On the lock screen "not in front" says nothing.
                awayMs = if (countAway && wasInFront && phone.screenUsable && !phone.appInFront) awayMs + STEP_MS else 0L
                if (awayMs >= STAYS_AWAY_MS) return true
            }
            return false
        }
    }

    fun beforeStart() = Start(phone.appInFront, phone.recordings, phone.startsBlocked)

    companion object {
        const val TIMEOUT_MS = 6_000L
        const val STEP_MS = 250L
        const val STAYS_AWAY_MS = 1_500L
    }
}

internal class AndroidPhoneState(private val context: Context, private val screen: () -> Activity?) : AssistantLaunchWatch.PhoneState {
    override val appInFront: Boolean get() = screenAtLeast(Lifecycle.State.RESUMED) && screenUsable

    override val screenUsable: Boolean
        get() = context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

    override val recordings: Set<Int>
        get() = context.getSystemService(AudioManager::class.java)?.activeRecordingConfigurations.orEmpty()
            .filter { it.clientAudioSource != HOTWORD_SOURCE }
            .map { it.clientAudioSessionId }.toSet()

    override val startsBlocked: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            !screenAtLeast(Lifecycle.State.STARTED) && !Settings.canDrawOverlays(context)

    companion object {
        /** MediaRecorder.AudioSource.HOTWORD (hidden): "Hey Google" listening is not the assistant opening. */
        const val HOTWORD_SOURCE = 1999
    }

    private fun screenAtLeast(state: Lifecycle.State): Boolean =
        (screen() as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(state) == true
}
