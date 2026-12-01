package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.GeminiLive
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.GeminiLiveSecrets
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

/**
 * Optional "bring your own key" route for Gemini Live. When enabled with a non-blank key, the
 * app connects straight to Google's Live API and bills the user's own Google account: no
 * CyanBridge sign-in, relay quota or 10-image free-tier cap applies.
 *
 * The key lives in the secure (Keystore-backed) [GeminiLiveSecrets] file, which is excluded from
 * cloud backup and device transfer, and it is never logged or put in a URL.
 */
object GeminiLiveOwnKeyPrefs {
    /** Current Live model per https://aistudio.google.com/docs/live-api/get-started-websocket. */
    const val DEFAULT_MODEL = "models/gemini-3.8-live"

    fun apiKey(context: Context): String = GeminiLiveSecrets.apiKey[context].trim()

    fun isEnabled(context: Context): Boolean = GeminiLive.useOwnApiKey[context]

    /** True only when the toggle is on and a key is stored: the route the next session will use. */
    fun isActive(context: Context): Boolean = isEnabled(context) && apiKey(context).isNotBlank()

    fun model(context: Context): String = normalizeModel(GeminiLive.ownKeyModel[context])

    /**
     * Saves the key and toggles the route. A blank key clears the stored key and turns the route
     * off, so the relay is used again.
     */
    fun save(context: Context, apiKey: String, model: String? = null) {
        val key = apiKey.trim()
        GeminiLiveSecrets.apiKey[context] = key
        // Null keeps the stored model choice; blank resets it to [DEFAULT_MODEL].
        model?.let { GeminiLive.ownKeyModel[context] = it.trim() }
        GeminiLive.useOwnApiKey[context] = key.isNotBlank()
    }

    fun clear(context: Context) = save(context, "")

    /** Accepts "gemini-…" or "models/gemini-…"; blank means [DEFAULT_MODEL]. */
    fun normalizeModel(raw: String): String {
        val model = raw.trim()
        if (model.isBlank()) return DEFAULT_MODEL
        return if (model.startsWith("models/")) model else "models/$model"
    }

    /** Shows only the last four characters, e.g. "••••abcd", for status lines. */
    fun maskedKey(context: Context): String {
        val key = apiKey(context)
        return if (key.length <= 4) "••••" else "••••" + key.takeLast(4)
    }
}
