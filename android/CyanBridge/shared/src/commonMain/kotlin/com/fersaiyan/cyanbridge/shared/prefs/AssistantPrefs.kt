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
        /** Debug builds: the LatencyExperiments test flag (early start, scoring while recording); off by default. */
        val latencyExperiments = boolean("latency_experiments", true)
        /**
         * Settings > "Keep AI ready while glasses are connected" (owner 2026-12-07, default on): keep the local model
         * loaded and primed while glasses are connected (ModelResidency), with a connected-device foreground service
         * and its notification so Android keeps the app and the model during background glasses sessions.
         */
        val keepAiReady = boolean("keep_ai_ready", true)
        /**
         * MTP in AUTO mode on GPU engines (LocalMtpResolver). Off by default (owner 2026-12-07: MTP gave no audible gain
         * on spoken answers and cost 0.7-1 s per load); an explicit per-model ON in the model settings still wins.
         */
        val gpuMtp = boolean("gpu_mtp", false)
        /**
         * CPU text engines encode photos on the GPU (LocalVision, "hybrid"). Unset: LocalVision.defaultHybrid (on for the
         * 6 GB tier, owner 2026-12-07); a stored value overrides it.
         */
        val hybridVision = boolean("hybrid_vision", false)
        /**
         * Patched LiteRT-LM: on Adreno GPUs keep the converted GPU weights in a cache file (convertWeightsOnGpu=false:
         * warm loads 4.6 -> 2.6 s on the Fold6, ~750 MB on disk, written by the preparation step's cold load; the load's
         * storage gate reserves for it). On by default (owner 2026-12-07).
         */
        val adrenoWeightCache = boolean("adreno_weight_cache", true)
        /**
         * Test flag, off (2026-12-07, owner decision pending): ask the glasses for a photo as soon as a spoken question
         * is recorded and the microphone route is released, next to the route decision (SpokenQuestionSettings
         * .photoAtSpeechEnd). Not in the settings screen.
         */
        val photoAtSpeechEnd = boolean("photo_at_speech_end", false)
        /**
         * The weak-phone setup screen's answer ("cloud" or "local"; empty = not asked), owner 2026-12-08: "cloud" sends
         * glasses voice and camera questions to free cloud while the day's free questions last (FreeCloudFallback.routes).
         * Shown after the preparation's speed probe rates the phone too slow; changed in Settings > Local models.
         */
        val weakPhoneChoice = string("weak_phone_choice", "")
        /**
         * Where [weakPhoneChoice] was set: "popup" (the weak-phone screen) or "settings" (Settings > Local models);
         * empty = not recorded. "cloud" from either source defers the local model's load until the day's free cloud
         * questions are used up (shared localmodels/FreeCloudLoadDeferral, owner 2026-12-08); empty does not.
         */
        val weakPhoneChoiceSource = string("weak_phone_choice_source", "")
        /**
         * The weak-phone screen is waiting for the glasses screen (the model id it is about; app
         * localmodels/readiness/WeakPhoneNotice): set when it could only be a notification, cleared when answered.
         */
        val weakPhonePending = string("weak_phone_pending", "")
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
