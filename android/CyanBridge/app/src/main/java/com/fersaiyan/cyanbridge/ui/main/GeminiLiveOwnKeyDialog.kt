package com.fersaiyan.cyanbridge.ui.main

import android.app.Activity
import android.widget.Toast
import androidx.compose.ui.text.input.KeyboardType
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveOwnKeyPrefs
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs

/**
 * Own Gemini API key settings (direct Live route).
 *
 * Without a key the dashboard button opens the key editor straight away. With a key it opens a
 * menu: change key, choose the Live model, choose the Live Translate target language (only for
 * the interpreter model) and remove key. The stored key is never shown back; only its last four
 * characters appear.
 */
internal object GeminiLiveOwnKeyDialog {
    fun show(activity: Activity, onChanged: (active: Boolean) -> Unit) {
        if (GeminiLiveOwnKeyPrefs.apiKey(activity).isBlank()) {
            showKeyEditor(activity, onChanged)
        } else {
            showMenu(activity, onChanged)
        }
    }

    private fun showMenu(activity: Activity, onChanged: (active: Boolean) -> Unit) {
        val model = GeminiLiveOwnKeyPrefs.model(activity)
        val translation = GeminiLiveOwnKeyPrefs.isTranslationModel(model)
        val entries = buildList<Pair<String, () -> Unit>> {
            add(activity.getString(R.string.gemini_live_own_key_change) to { showKeyEditor(activity, onChanged) })
            add(
                activity.getString(R.string.gemini_live_own_key_model, GeminiLiveOwnKeyPrefs.modelLabel(model)) to
                    { showModelChoice(activity) },
            )
            if (translation) {
                val target = GeminiLiveOwnKeyPrefs.translateTarget(activity)
                add(
                    activity.getString(R.string.gemini_live_own_key_translate_target, GeminiLiveOwnKeyPrefs.languageLabel(target)) to
                        { showTargetChoice(activity) },
                )
            }
            add(activity.getString(R.string.gemini_live_own_key_remove) to { removeKey(activity, onChanged) })
        }
        ExpressiveDialogs.list(
            activity = activity,
            title = activity.getString(R.string.gemini_live_own_key_title),
            message = activity.getString(R.string.gemini_live_own_key_current, GeminiLiveOwnKeyPrefs.maskedKey(activity)),
            items = entries.map { it.first },
            onSelect = { index -> entries.getOrNull(index)?.second?.invoke() },
            dismiss = ExpressiveDialogs.Action(activity.getString(android.R.string.cancel)),
        )
    }

    private fun showKeyEditor(activity: Activity, onChanged: (active: Boolean) -> Unit) {
        ExpressiveDialogs.textInput(
            activity = activity,
            title = activity.getString(R.string.gemini_live_own_key_title),
            message = activity.getString(R.string.gemini_live_own_key_message),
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
        )
    }

    private fun showModelChoice(activity: Activity) {
        val models = GeminiLiveOwnKeyPrefs.MODELS
        val current = models.indexOfFirst { it.id == GeminiLiveOwnKeyPrefs.model(activity) }.coerceAtLeast(0)
        ExpressiveDialogs.singleChoice(
            activity = activity,
            title = activity.getString(R.string.gemini_live_own_key_model_title),
            items = models.map { it.label },
            initialIndex = current,
            onChosen = { index ->
                val chosen = models[index]
                GeminiLiveOwnKeyPrefs.setModel(activity, chosen.id)
                val notice = if (chosen.translation) {
                    R.string.gemini_live_own_key_translate_notice
                } else {
                    R.string.gemini_live_own_key_model_saved
                }
                Toast.makeText(activity, notice, Toast.LENGTH_LONG).show()
                // The interpreter needs a target language: offer it right away.
                if (chosen.translation) showTargetChoice(activity)
            },
            dismiss = ExpressiveDialogs.Action(activity.getString(android.R.string.cancel)),
        )
    }

    private fun showTargetChoice(activity: Activity) {
        val languages = GeminiLiveOwnKeyPrefs.TRANSLATE_LANGUAGES
        val current = languages.indexOfFirst { it.first == GeminiLiveOwnKeyPrefs.translateTarget(activity) }.coerceAtLeast(0)
        ExpressiveDialogs.singleChoice(
            activity = activity,
            title = activity.getString(R.string.gemini_live_own_key_translate_target_title),
            items = languages.map { (code, name) -> "$name ($code)" },
            initialIndex = current,
            onChosen = { index -> GeminiLiveOwnKeyPrefs.setTranslateTarget(activity, languages[index].first) },
            dismiss = ExpressiveDialogs.Action(activity.getString(android.R.string.cancel)),
        )
    }

    private fun removeKey(activity: Activity, onChanged: (active: Boolean) -> Unit) {
        GeminiLiveOwnKeyPrefs.clear(activity)
        onChanged(false)
        Toast.makeText(activity, R.string.gemini_live_own_key_removed, Toast.LENGTH_SHORT).show()
    }
}
