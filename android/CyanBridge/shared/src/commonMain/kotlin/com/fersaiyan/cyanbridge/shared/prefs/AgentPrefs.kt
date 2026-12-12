package com.fersaiyan.cyanbridge.shared.prefs

/** Local agent, on-device models and their run state. */
object AgentPrefs {
    /** Android facade: agent/LocalAgentPrefs. */
    object LocalAgent : PrefsFile("local_agent_prefs") {
        val providerType = optionalString("provider_type")
        /** GlassesAssistantMode name, same on both apps; unset means the custom AI provider (local or Pro models). */
        val glassesAssistantMode = string(
            "glasses_assistant_mode",
            "CUSTOM_AI_PROVIDER",
            iosFile = IOS_GLASSES_SUITE,
            iosKey = "assistant_mode",
        )
        val requireConfirmation = boolean("require_confirmation", true)
        val maxSteps = int("max_steps", 8).clamped(1, 200)
        val automationEnabled = boolean("automation_enabled", false)
        val embeddingDecisionEnabled = boolean("embedding_decision_enabled", false)
        val embeddingModelPath = string("embedding_model_path", "")
        val embeddingMarginThreshold = float("embedding_margin_threshold", 0.10f)

        /** Legacy Accessibility capture switch; Tasker AutoDiary uses [taskerAutoDiaryEnabled]. */
        val autoCaptureEnabled = boolean("auto_capture_enabled", false)
        val taskerAutoDiaryEnabled = boolean("tasker_auto_diary_enabled", false)
        val captureIntervalMin = int("capture_interval_min", 10).clamped(1, 24 * 60)
        val captureBlacklist = optionalStringSet("capture_blacklist")
        val hideSystemApps = boolean("hide_system_apps", true)
        val dailyFactsReminderEnabled = boolean("daily_facts_reminder_enabled", true)
        val dailySummaryAutoRefreshHours = int("daily_summary_auto_refresh_hours", 3).clamped(1, 24)

        val status = string("status", "Unknown")
        val lastError = string("last_error", "(none)")
        val lastApprovalVoicePrompt = string("last_approval_voice_prompt", "")
        val lastApprovalVoiceReply = string("last_approval_voice_reply", "")
        val lastContextInjectionDebug = string("last_context_injection_debug", "")
        val lastContextInjectionAtMs = long("last_context_injection_at_ms", 0L)
        val requireActionConfirmation = boolean("require_action_confirmation", true)
        val autoExecuteLowRisk = boolean("auto_execute_low_risk", true)
        val whatsAppNotificationReadAloud = boolean("whatsapp_notification_read_aloud", false)

        /** Last planner media status; screenshots are opted in from the Tasker profile. */
        val screenshotStatus = string("screenshot_status", "Text-only planning")
        val shizukuFallbackEnabled = boolean("shizuku_fallback_enabled", false)
        val shizukuStatus = string("shizuku_status", "Disabled")

        /** On-device runtime toggle and model id. */
        val enabled = boolean("enabled", false)
        val modelId = optionalString("model_id")
    }

    object LocalAgentSecrets : PrefsFile("local_agent_secrets", secure = true)

    /** Debug-only trace switch read by LocalAgentShadowTrace. */
    object ShadowTrace : PrefsFile("local_agent_hil_shadow") {
        val youtubeShadowEnabled = boolean("youtube_shadow_enabled", false)
    }

    object TaskHistory : PrefsFile("local_agent_task_history") {
        val entriesJson = string("entries_json", "[]")
    }

    object Skills : PrefsFile("local_agent_skills") {
        val skillsJson = string("skills_json", "[]")
    }

    /** llama.cpp's opt-in Vulkan GPU path and its crash marker (reader: localmodels/engine/LlamaGpuGuard). */
    object LlamaGpu : PrefsFile("llama_gpu_guard") {
        /** App version code of a GPU step in progress; still set after the process died = the GPU crashed it. */
        val inFlightVersion = long("in_flight_version", -1L)
        /** App version code on which the GPU crashed the app; the GPU stays off for that version. */
        val crashedVersion = long("crashed_version", -1L)
        val optedIn = boolean("opted_in", false)
    }

    object LocalModels : PrefsFile("local_models_prefs") {
        val modelPath = string("model_path", "")
        /** Also the fallback compute backend for models saved before per-model settings. */
        val useGpu = boolean("use_gpu", false)
        val maxTokens = int("max_tokens", 4096)
        val temperature = float("temperature", 0.7f)
        val lastBenchmark = string("last_benchmark", "")
    }

    object LocalModelSettings : PrefsFile("local_model_settings") {
        val settingsByModel = string("settings_by_model", "{}")
        val huggingFaceToken = string("hf_token", "")
    }

    object LocalModelRegistry : PrefsFile("local_models_registry") {
        val installedModels = string("installed_models", "[]")
        val selectedModelId = optionalString("selected_model_id")

        /**
         * App version code on which each installed model (`*` is its id) was last prepared for this phone, or its
         * preparation was skipped or failed (reader: localmodels/readiness/LocalModelReadinessMonitor). Unset = never:
         * questions wait while its first preparation runs.
         */
        val preparedVersion = optionalLongFamily("prepared_*")

        /**
         * What the last finished preparation of each model was done with (localmodels/readiness/PreparationFingerprint;
         * "failed:" + it after a failure). Unset: never prepared, skipped, or deferred because another model was loaded.
         * A different value makes the app prepare again in the background; questions never wait for that.
         */
        val preparedFingerprint = optionalStringFamily("fingerprint_*")

        /**
         * The preparation speed probe of each model on this phone (localmodels/readiness/PhoneSpeed; SpeedProbeResult
         * encoding with the fingerprint of the preparation that ran it). Unset: never probed (or probed before 2.6.1).
         */
        val speedProbe = optionalStringFamily("speed_probe_*")

        /**
         * Media encoders in each LiteRT package (`*` is its path): "<size>|<mtime>|<audio>|<vision>", written off the
         * main thread (localmodels/engine/LiteRtMediaSupportCache) so main-thread routing never opens the bundle.
         */
        val mediaSupport = optionalStringFamily("media_support_*")

        /**
         * A preparation is compiling each model (localmodels/readiness/PreparationDeathGuard): "<pid>|<backend>|<fingerprint>",
         * written before the load and removed when it ends. Still set in a later process = that process died during it.
         */
        val preparing = optionalStringFamily("preparing_*")

        /** Abnormal process deaths (ANR, crash, low memory...) during the preparation: "<count>|<fingerprint>". */
        val preparationDeaths = optionalStringFamily("preparation_deaths_*")

        /**
         * The model was moved to the CPU after the GPU preparation died twice on this phone: "<previous backend>|<explicit>",
         * restored by "Try GPU again" in its settings. Unset: no such move.
         */
        val cpuFallback = optionalStringFamily("cpu_fallback_*")

        /** GPU prompt-state persistence on this phone: "<decision key>|true" when restoring beat prefilling (PromptStateFiles). */
        val gpuStateRestore = optionalString("gpu_state_restore")
    }

    /** Parakeet transcription: CPU after the NPU build failed on this phone (unset = the best one); the encoder being opened. */
    object ParakeetTranscription : PrefsFile("parakeet_transcription") {
        val encoderFallback = optionalString("encoder_fallback")
        /** Set (synchronously) while an NPU encoder opens: still set at the next plan means the process died opening it. */
        val openingEncoder = optionalString("opening_encoder")
        /** The user's choice in Meeting Spark Notes (ParakeetModels.Processors name); unset = NPU with a CPU backup. */
        val processorChoice = optionalString("processor_choice")
    }

    /**
     * NPU-only chat packages with a GPU copy installed (reader: localmodels/session/LocalChatSessionManager): the one
     * that failed to start on this phone ("<model id>@<app version code>", retried on the next app version) and the
     * one being opened ("<model id>@<pid>"; still set from another process = that process died opening it).
     */
    object NpuModelFallback : PrefsFile("npu_model_fallback") {
        val brokenModel = optionalString("broken_model")
        val openingModel = optionalString("opening_model")
        /** `<model id>@<versionCode>` entries, comma separated: a GPU load whose first answer failed (CPU from then on). */
        val gpuInferenceFailed = optionalString("gpu_inference_failed")
    }

    /** Projector GGUF path per installed model id. */
    object LocalModelProjectors : PrefsFile("local_model_projectors") {
        val pathByModelId = optionalStringFamily("*")
    }

    /** `*` is the sanitized model id; benchmark keys use `<model>_<backend>_benchmark`. */
    object LocalModelMtp : PrefsFile("local_model_mtp_settings") {
        val mode = optionalStringFamily("*_mode")
        val benchmarkSignature = optionalStringFamily("*_signature")
        val benchmarkOffTps = longFamily("*_off_tps", 0L)
        val benchmarkOnTps = optionalLongFamily("*_on_tps")
        val benchmarkOffTtft = longFamily("*_off_ttft", -1L)
        val benchmarkOnTtft = longFamily("*_on_ttft", -1L)
        val benchmarkRecommend = booleanFamily("*_recommend", true)
        val benchmarkOnFailure = optionalStringFamily("*_on_failure")
    }

    val files: List<PrefsFile> = listOf(
        LocalAgent, LocalAgentSecrets, ShadowTrace, TaskHistory, Skills,
        LocalModels, LocalModelSettings, LocalModelRegistry, ParakeetTranscription, NpuModelFallback, LocalModelProjectors, LocalModelMtp,
    )
}
