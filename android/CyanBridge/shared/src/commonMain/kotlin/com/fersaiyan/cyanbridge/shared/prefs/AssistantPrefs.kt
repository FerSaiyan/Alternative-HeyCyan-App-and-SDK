package com.fersaiyan.cyanbridge.shared.prefs

import com.fersaiyan.cyanbridge.ai.image.ImageThumbnailQuality
import com.fersaiyan.cyanbridge.shared.ai.AiProviderType
import com.fersaiyan.cyanbridge.shared.ai.CliRelayBackend
import com.fersaiyan.cyanbridge.shared.ai.DEFAULT_RELAY_URL
import com.fersaiyan.cyanbridge.shared.glasses.AiWakeWordRoute

/** The iOS app keeps its glasses settings together in this suite. */
internal const val IOS_GLASSES_SUITE = "cyanbridge_ios_glasses"
private const val IOS_REMOTE_OPENAI_SUITE = "cyanbridge_remote_openai"

/** Assistant routing, wake word, image questions, language and remote model server. */
object AssistantPrefs {
    object Provider : PrefsFile("ai_provider_prefs") {
        val provider = string("provider", AiProviderType.CLI_RELAY.wire)
        val relayBaseUrl = string("relay_base_url", DEFAULT_RELAY_URL)
        val relayBackend = string("relay_backend", CliRelayBackend.GEMINI.wire)
    }

    object WakeWord : PrefsFile("ai_wake_word") {
        val route = optionalString("route", iosFile = IOS_GLASSES_SUITE, iosKey = "ai_wake_word_route")
            .map(AiWakeWordRoute::fromRaw) { it.name }
    }

    /** Android reader: ai/vision/ImageQuestionPreferences. */
    object ImageQuestions : PrefsFile("image_questions") {
        val defaultQuestion = optionalString("default_question")
        val thumbnailQuality = int(
            "thumbnail_quality",
            ImageThumbnailQuality.CLEARER.sdkValue,
            iosFile = IOS_GLASSES_SUITE,
            iosKey = "image_thumbnail_quality",
        )
        val legacyVisionProfileMigrated = boolean("legacy_vision_profile_migrated", false)
    }

    /** Replaced by [ImageQuestions.defaultQuestion]; read once for migration. */
    object LegacyVisionProfile : PrefsFile("vision_profile") {
        val customInstructions = optionalString("custom_instructions")
    }

    /** Stores the AppLanguage enum name; absent means the system language. */
    object Language : PrefsFile("app_language", iosName = "cyanbridge_app_language") {
        val selected = optionalString("selected_language")
    }

    object GeminiLive : PrefsFile("gemini_live") {
        /** Economy is the default Live route for Pro users. */
        val proEconomy = boolean("pro_economy", true)
        val imageDelaySeconds = int("live_image_delay", 0)
    }

    /**
     * OpenAI-compatible server behind the Local provider. The API key is in [RemoteOpenAiSecrets]
     * on Android and in the Keychain on iOS.
     */
    object RemoteOpenAi : PrefsFile("remote_openai_prefs") {
        val baseUrl = string("base_url", "", iosFile = IOS_REMOTE_OPENAI_SUITE)
        /** Plaintext copy written by old builds; moved to [RemoteOpenAiSecrets] on first read. */
        val legacyApiKey = string("api_key", "")
        val model = string("model", "", iosFile = IOS_REMOTE_OPENAI_SUITE)
        val enabled = boolean("enabled", false, iosFile = IOS_REMOTE_OPENAI_SUITE)
        val studioBridgeEnabled = boolean("studio_bridge_enabled", false)
    }

    object RemoteOpenAiSecrets : PrefsFile("remote_openai_secrets", secure = true) {
        val apiKey = string("api_key", "")
    }

    /** Glasses voice-question routing (Android reader: ai/router/QuestionRoutingPrefs). */
    object QuestionRouting : PrefsFile("question_routing") {
        /** A QuestionRoutingMode name; unset means SMART. */
        val mode = optionalString("mode")
        /** A WebSearchEngine name for the `[search]` route; unset means Google. */
        val webSearchEngine = optionalString("web_search_engine")
        /** "Answer only my voice"; applies only while a voice profile is enrolled. */
        val answerOnlyMyVoice = boolean("answer_only_my_voice", true)
        /** App versionCode in which the NPU voice model failed to load here (that build uses the CPU model); -1 none. */
        val speakerNpuBrokenBuild = int("speaker_npu_broken_build", -1)
        /** App versionCode in which the GPU voice model failed to load here (that build uses the CPU model); -1 none. */
        val speakerGpuBrokenBuild = int("speaker_gpu_broken_build", -1)
        /** Listen for a follow-up after an answer, without "Hey Cyan" (shared/assistant/SpokenFollowUps). */
        val followUps = boolean("follow_ups", true)
    }

    /** Voice shortcuts (photo keywords and commands) as a JSON list (shared/assistant/VoiceShortcuts.kt); iOS only so far. */
    object VoiceShortcuts : PrefsFile("voice_shortcuts") {
        val list = optionalString("entries")
    }

    /** The weather answers' last location, rounded to 2 decimals ("lat,lon,epochMillis"), for the locked phone. */
    object Weather : PrefsFile("weather") {
        val lastLocation = optionalString("last_location")
    }

    val files: List<PrefsFile> = listOf(
        Provider, WakeWord, ImageQuestions, LegacyVisionProfile, Language, GeminiLive,
        RemoteOpenAi, RemoteOpenAiSecrets, QuestionRouting, VoiceShortcuts, Weather,
    )
}
