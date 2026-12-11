package com.fersaiyan.cyanbridge.shared.transcription

/**
 * Parakeet-TDT-0.6B-v3 (NVIDIA, CC-BY-4.0) files that run on any CPU, from the public HF repo
 * Fertroll10/cyanbridge-npu-models pinned at [REVISION] (manifest entries parakeet-tdt-0.6b-v3-*). Android adds its
 * per-SoC NPU encoders (app: ParakeetModels); iOS runs these two through LiteRT on the CPU (XNNPACK).
 */
object ParakeetCatalog {
    const val REVISION = "24c3b9e164f0c3ddef643962f7ffeef034cc515e"
    private const val BASE = "https://huggingface.co/Fertroll10/cyanbridge-npu-models/resolve"

    class File(val path: String, val sha256: String, val bytes: Long) {
        val localName: String get() = path.substringAfterLast('/')
        val url: String get() = "$BASE/$REVISION/$path"
    }

    /** The encoder (5 s window: mel [1, 128, 500] -> [1, 1024, 63]) with int8 weights, for XNNPACK. */
    val CPU_ENCODER = File(
        "cpu_gpu/ANY/parakeet_tdt_0.6b_v3_encoder_5s_i8.tflite",
        "65f05858fa24a463df6c6cc55e16f92fde67fb30c19552ac2247e9b17cc93c18", 595_323_032L,
    )

    /** The TDT decoder split into enc_proj / pred / joint signatures (same int8 weights as the published step decoder). */
    val DECODER = File(
        "cpu_gpu/ANY/parakeet_tdt_0.6b_v3_decoder_split_i8.tflite",
        "445fd4b041ffbb8f724d388f3ad2c5173151e0ade47f4bbe5ffc53b753103005", 18_543_384L,
    )

    /** Parakeet v3's 25 European languages; others (zh, ko, ja, ...) need another transcription. */
    val LANGUAGES = setOf(
        "bg", "hr", "cs", "da", "nl", "en", "et", "fi", "fr", "de", "el", "hu", "it", "lv", "lt", "mt", "pl", "pt", "ro",
        "sk", "sl", "es", "sv", "ru", "uk",
    )

    /** Whether [languageTag] (BCP 47, e.g. "pt-BR", or an iOS identifier such as "pt_BR") is one of [LANGUAGES]. */
    fun supports(languageTag: String?): Boolean {
        val language = languageTag?.trim()?.substringBefore('-')?.substringBefore('_')?.lowercase().orEmpty()
        return language.isNotEmpty() && language in LANGUAGES
    }

    /** The vocabulary (8192 SentencePiece pieces, one per line), a compose resource: `Res.readBytes(VOCAB_RESOURCE)`. */
    const val VOCAB_RESOURCE = "files/parakeet/parakeet_tdt_v3_vocab.txt"

    /** The vocabulary file's text as a list. */
    fun parseVocab(text: String): List<String> =
        text.split('\n').map { it.removeSuffix("\r") }.dropLastWhile { it.isEmpty() }
            .also { check(it.size == 8192) { "Parakeet vocabulary has ${it.size} pieces, expected 8192" } }
}
