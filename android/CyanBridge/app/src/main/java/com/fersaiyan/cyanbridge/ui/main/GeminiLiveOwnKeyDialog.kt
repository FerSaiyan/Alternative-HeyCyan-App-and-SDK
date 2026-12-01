package com.fersaiyan.cyanbridge.ui.main

import android.app.Activity
import android.widget.Toast
import androidx.compose.ui.text.input.KeyboardType
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveOwnKeyPrefs
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs

/**
 * Editor for the user's own Gemini API key (direct Live route). The stored key is never shown
 * back in the field; only its last four characters appear in the message. Saving a key turns the
 * route on, and "Remove key" clears it so Live goes back to the CyanBridge relay.
 */
internal object GeminiLiveOwnKeyDialog {
    fun show(activity: Activity, onChanged: (active: Boolean) -> Unit) {
        val hasKey = GeminiLiveOwnKeyPrefs.apiKey(activity).isNotBlank()
        val message = buildString {
            append(activity.getString(R.string.gemini_live_own_key_message))
            if (hasKey) {
                append("\n\n")
                append(activity.getString(R.string.gemini_live_own_key_current, GeminiLiveOwnKeyPrefs.maskedKey(activity)))
            }
        }
        ExpressiveDialogs.textInput(
            activity = activity,
            title = activity.getString(R.string.gemini_live_own_key_title),
            message = message,
            label = activity.getString(R.string.gemini_live_own_key_label),
            confirmLabel = activity.getString(R.string.gemini_live_own_key_save),
            keyboardType = KeyboardType.Password,
            onConfirm = { input ->
                val key = input.trim()
                when {
                    key.isBlank() -> activity.getString(R.string.gemini_live_own_key_empty)
                    key.any { it.isWhitespace() } -> activity.getString(R.string.gemini_live_own_key_invalid)
                    else -> {
                        GeminiLiveOwnKeyPrefs.save(activity, key)
                        onChanged(true)
                        Toast.makeText(activity, R.string.gemini_live_own_key_saved, Toast.LENGTH_SHORT).show()
                        null
                    }
                }
            },
            dismiss = ExpressiveDialogs.Action(activity.getString(android.R.string.cancel)),
            neutral = if (hasKey) {
                ExpressiveDialogs.Action(activity.getString(R.string.gemini_live_own_key_remove)) {
                    GeminiLiveOwnKeyPrefs.clear(activity)
                    onChanged(false)
                    Toast.makeText(activity, R.string.gemini_live_own_key_removed, Toast.LENGTH_SHORT).show()
                }
            } else {
                null
            },
        )
    }
}
