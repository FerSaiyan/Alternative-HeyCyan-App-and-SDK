package com.fersaiyan.cyanbridge.plugins.livecaptionrelay

data class CaptionEntry(
    val timestampMs: Long,
    val originalText: String,
    val translatedText: String?,
    val sourceLanguage: String,
    val targetLanguage: String?,
    val confidence: Float,
    /** Who said it with "Answer only my voice" on ([SpeakerLabelPolicy.stored]: "you" / "other"); null: no label. */
    val speaker: String? = null,
)
