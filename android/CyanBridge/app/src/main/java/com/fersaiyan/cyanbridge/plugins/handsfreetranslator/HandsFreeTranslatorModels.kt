package com.fersaiyan.cyanbridge.plugins.handsfreetranslator

data class TranslationEntry(
    val timestampMs: Long,
    val originalText: String,
    val translatedText: String,
    val sourceLanguage: String,
    val targetLanguage: String,
    val confidence: Float,
    /** Who said it with "Answer only my voice" on ([SpeakerLabelPolicy.stored]: "you" / "other"); null: no label. */
    val speaker: String? = null,
)

data class TranslationPreset(
    val id: String,
    val name: String,
    val sourceLanguage: String,
    val targetLanguage: String,
    val phrases: List<String>,
)
