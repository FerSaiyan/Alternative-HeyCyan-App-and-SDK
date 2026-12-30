package com.fersaiyan.cyanbridge.shared.prefs

import com.fersaiyan.cyanbridge.shared.appearance.AccentProfiles
import com.fersaiyan.cyanbridge.shared.appearance.ThemeMode
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSyncFlow
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.settings.MemoryPrivacyMode

/** Onboarding, appearance, analytics, devices and app-wide screen state. */
object AppPrefs {
    object Main : PrefsFile("cyanbridge_prefs") {
        val onboardingCompleted = boolean("onboarding_completed", false)
        val onboardingModelId = optionalString("onboarding_model_id")
        val batteryGuideCompleted = boolean("battery_opt_guide_completed", false)
        val batteryGuideSuppressed = boolean("battery_opt_guide_suppress", false)
        val batteryGuideRemindAfter = long("battery_opt_guide_remind_after", 0L)

        /**
         * Android, 2.6.0 "local first": the one-time upgrade step ran (reader: agent/LocalFirstMigration). A saved
         * Pro choice without an active plan, which meant free Gemini Live for every question, becomes Local.
         */
        val localFirstMigrationDone = boolean("local_first_migration_done", false)

        /** The "say Start live" tip was shown once (reader: shared/ui/live/LiveVoiceTip). */
        val liveVoiceTipShown = boolean("live_voice_tip_shown", false)

        /**
         * The "no local model downloaded" dialog was shown (reader: shared/localmodels/NoLocalModelNotice); reset when a
         * model is installed, so it shows again if all models are deleted later.
         */
        val noLocalModelDialogShown = boolean("no_local_model_dialog_shown", false)

        /**
         * Local date (yyyy-MM-dd) the free cloud offer (download Gemma 4 E2B / Qwen 0.8B, or start the trial) was last
         * shown; it appears with the first free cloud question of a day (reader: app ai/router/FreeCloudOffer).
         */
        val freeCloudOfferDay = string("free_cloud_offer_day", "")

        /**
         * A free cloud offer waiting for the glasses screen ("daily" or "limit"): set when it could only be a
         * notification (app not in front), shown and cleared when the screen opens (reader: ui/main/LiveVoiceTipController).
         */
        val freeCloudOfferPending = string("free_cloud_offer_pending", "")

        /**
         * UTC date (yyyy-MM-dd) on which the relay said today's free cloud questions are used up (402
         * free_cloud_daily_limit). A weak phone that chose free cloud questions answers with its own model for the rest
         * of that UTC day (reader: app ai/router/FreeCloudRoute).
         */
        val freeCloudLimitDay = string("free_cloud_limit_day", "")

        /**
         * Settings → Media sync: the HeyCyan sync flow to use without asking. Null (the default,
         * and any unknown stored name) shows the flow picker on every Sync tap. Read lazily at
         * sync time; nothing migrates or rewrites it.
         */
        val mediaSyncFlow: PrefValue<GlassesSyncFlow?> = optionalString("media_sync_flow")
            .map(GlassesSyncFlow::fromStoredName) { it?.name }

        /** HeyCyan live stream quality (LiveVideoProfile.encode); absent keeps the glasses' own. Debug builds only. */
        val heyCyanLiveQuality = optionalString("heycyan_live_quality")
    }

    /**
     * iOS only: the welcome card was dismissed. Builds before November 2026 had no other setup, so
     * it reads as onboarding finished (shared/ui/onboarding/isOnboardingCompleted); newer builds
     * set [Main.onboardingCompleted] instead.
     */
    object IosOnboarding : PrefsFile("cyanbridge_onboarding") {
        val welcomeDone = boolean("welcome_done", false)
    }

    object Appearance : PrefsFile("appearance_settings", iosName = "cyanbridge_appearance") {
        val themeMode = string("theme_mode", ThemeMode.SYSTEM.name)
        val accentProfile = string("accent_profile", AccentProfiles.CYAN_ID)
        val dynamicColor = boolean("dynamic_color", false)
        val highContrast = boolean("high_contrast", false)
    }

    /** Android chat screens; unset colors follow the theme. */
    object ChatAppearance : PrefsFile("chat_appearance_prefs") {
        val userBubbleColor = optionalInt("user_bubble_color")
        val assistantBubbleColor = optionalInt("assistant_bubble_color")
        val wallpaperUri = string("chat_wallpaper_uri", "")
    }

    /** Shared chat screens: palette indexes, -1 for the theme color. */
    object SharedChatAppearance : PrefsFile("cyanbridge_chat_appearance") {
        val userBubble = int("user_bubble", -1)
        val assistantBubble = int("assistant_bubble", -1)
        val wallpaper = boolean("wallpaper", false)
    }

    /** Tags typed on shared note screens; `*` is the note id. */
    object NoteTags : PrefsFile("cyanbridge_note_tags") {
        val tags = stringFamily("*", "")
    }

    /** Settings of the shared settings screen (reader: ui/SharedDestinationScreen). */
    object SharedSettings : PrefsFile("cyanbridge_shared_settings") {
        val providerType = string("provider_type", AgentProviderType.LOCAL_AGENT.name)
        val memoryMode = string("memory_mode", MemoryPrivacyMode.PRIVATE_LOCAL.name)
        val syncExplicit = boolean("sync_explicit", true)
        val syncDaily = boolean("sync_daily", true)
        val syncOcr = boolean("sync_ocr", false)
        val syncDerived = boolean("sync_derived", false)
        val vaultLocked = boolean("vault_locked", false)
        val transcriptStorage = boolean("transcript_storage", true)
        val redactNames = boolean("redact_names", true)
        val fullTranscriptExports = boolean("full_transcript_exports", false)
        val defaultImageQuestion = string("default_image_question", "")
    }

    /** Product analytics consent and delivery state. */
    object Analytics : PrefsFile("cyanbridge_product_analytics") {
        val sharingEnabled = boolean("sharing_enabled", true)
        val sharingChoiceMade = boolean("sharing_choice_made", false)
        val lastHeartbeatDay = string("last_heartbeat_day", "")
        val acquisitionComplete = boolean("acquisition_complete", false)
        val pendingAcquisition = string("pending_acquisition", "")

        /**
         * The counts of which setup steps and features worked (shared/analytics/UsageRecorder): the version of the question
         * the person answered (0 = not yet) and the answer.
         */
        val usageChoiceVersion = int("usage_choice_version", 0)
        val usageSharing = boolean("usage_sharing", false)

        /** Counts waiting for the next upload, and the last thing and last failure counted (UsageQueue keys). */
        val usageCounts = string("usage_counts", "{}")
        val usageLastEvent = string("usage_last_event", "")
        val usageLastProblem = string("usage_last_problem", "")
        val usageLastOpenDay = string("usage_last_open_day", "")
        val usageLastConnectedDay = string("usage_last_connected_day", "")

        /** Android: when the crash counted last happened (diagnostics/CrashRecorder keeps one). */
        val usageLastCrash = long("usage_last_crash", 0L)
    }

    /** Last selected glasses; `*` in overrides is the MAC with ':' replaced by '_'. */
    object DeviceProfile : PrefsFile("device_profile") {
        val lastMac = optionalString("last_mac")
        val lastName = optionalString("last_name")
        val lastDetectedClass = optionalString("last_detected_class")
        val lastSelectedClass = optionalString("last_selected_class")
        val lastUserOverridden = boolean("last_user_overridden", false)

        /**
         * Opt-in: when the selected HeyCyan unit requires device-auth and the HeyCyan server is
         * unavailable or declined, complete the glasses' own native symmetric handshake + local
         * bind offline (reader: glasses/offlineauth/HeyCyanOfflineAuthCoordinator). Default off so
         * default behavior on the shared branch is unchanged; needs a real front-button press.
         */
        val offlineNativeAuthEnabled = boolean("offline_native_auth_enabled", false)
        val classOverride = optionalStringFamily("override_*")

        /**
         * Manual off switch for the HeyCyan server-ticket gate unlock (glasses command-gate unlock via
         * the vendor's own signing server; reader: glasses/offlineauth/server). Default on, but the
         * path is additionally gated by [HeyCyanServerAuthConfig.isProvisioned]: it stays inert until
         * HeyCyan allowlists CyanBridge's app id and credentials are supplied at build time.
         */
        val serverTicketAuthEnabled = boolean("server_ticket_auth_enabled", true)

        /** Per-device cached server-signed ticket, keyed by normalized MAC (family "server_ticket_<mac>"). */
        val serverAuthTicket = optionalStringFamily("server_ticket_*")

        /**
         * Per-device TuneBuds project id (4 hex digits) the glasses advertised while being paired, keyed by the
         * normalized address (upper case, ':' replaced by '_'). Sent to the customization service as the model code.
         */
        val tuneBudsProjectId = optionalStringFamily("tunebuds_project_id_*")

        /**
         * Per-install token minted on first use for the HeyCyan server-ticket bootstrap (getGlassesKey).
         * Empty until a provisioned build mints one; makes each install a distinct identity to the
         * vendor's per-token rate/anti-abuse accounting instead of a shared constant.
         */
        val serverAuthDeviceToken = string("server_auth_device_token", "")

        /**
         * AQC mode per device, keyed by normalized MAC: HeyCyan-protocol glasses with AQC firmware
         * (Prism Pro app), which sync over their own hotspot. Set by the AQC pairing choice or when
         * the firmware version starts with "AQC".
         */
        val aqcMode = booleanFamily("aqc_mode_*", false)

        /**
         * Per device, keyed by normalized MAC: the last media sync that worked went over the glasses'
         * hotspot, so the next one starts there instead of Wi-Fi Direct. Cleared by a Wi-Fi Direct success.
         */
        val hotspotPreferred = booleanFamily("hotspot_preferred_*", false)

        /**
         * Per device, keyed by normalized MAC: the phone has joined these glasses' hotspot at least once, so Android
         * already holds the user's approval and the "Connect to device" dialog should not appear again. Until then
         * CyanBridge explains the dialog before it asks the glasses to start their hotspot.
         */
        val hotspotJoinApproved = booleanFamily("hotspot_join_approved_*", false)

        /**
         * "Not now" on the glasses firmware update offer: when to ask again, per device and installed
         * build (`*` = normalized MAC + "_" + firmware version; reader: ota/CyanBridgeLineUpdate).
         */
        val firmwareOfferSnoozedUntil = longFamily("fw_offer_snooze_*", 0L)

        /** HeyCyan camera chip version last read from these glasses (`*` = normalized MAC; reader: glasses/HeyCyanCameraVersions). */
        val cameraFirmware = stringFamily("camera_fw_*", "")

        /**
         * The controls walkthrough was offered for these glasses and answered or dismissed, so it is not
         * offered again (`*` = normalized MAC; reader: glasses/guide/GlassesControlsGuideService).
         */
        val controlsGuideOffered = booleanFamily("controls_guide_offered_*", false)

        /**
         * Device-local bookkeeping for the firmware-update reconnect census (reader/writer:
         * ota/CyanBridgeLineUpdate, encoded by shared devices/firmware/FirmwareCensus). After a
         * completed Bluetooth update, holds the unit's MAC + expected target/base build so the next
         * connect can tell whether the glasses came back on the new build. Never sent to analytics;
         * only non-identifying base/target version strings are. Cleared after it is recorded or expires.
         */
        val firmwareUpdateAwaitingReconnect = string("fw_update_awaiting_reconnect", "")
    }

    object VersionCheck : PrefsFile("version_check") {
        val lastCheckTime = long("last_version_check_time", 0L)
        val remindedVersion = string("reminded_version", "")

        /**
         * The rate popup before "Get it on Google Play" (ui/RatePrompt): Google's review card was shown once (it never
         * says whether the person rated), so the popup is not shown again.
         */
        val ratePromptReviewed = boolean("rate_prompt_reviewed", false)

        /** "Remind me later" (or dismissed): when (epoch ms) and for which update; asked again at a later update after 14 days. */
        val ratePromptSnoozedAt = long("rate_prompt_snoozed_at", 0L)
        val ratePromptSnoozedVersion = string("rate_prompt_snoozed_version", "")

        /** iPhone: the version whose update was opened from the app; Apple's rating card is asked for once it runs. */
        val rateAfterUpdateTo = string("rate_after_update_to", "")
    }

    /**
     * The phone-speed table from the website (/api/public/phone-speed, the phone_speed_db.json format; reader:
     * localmodels/readiness/PhoneSpeedEstimates); the bundled asset is used until one is fetched.
     */
    object PhoneSpeed : PrefsFile("phone_speed") {
        /** App version code that last fetched the table; it is fetched again only after an update. */
        val fetchedVersion = long("fetched_version", 0L)
        val payload = string("payload", "")
    }

    /** Cached vendor glasses scan-name catalogue from the website (hints only; see GlassesNameHints). */
    object GlassesCatalog : PrefsFile("glasses_catalog") {
        val lastFetch = long("last_fetch", 0L)
        val etag = string("etag", "")
        val payload = string("payload", "")
    }

    /**
     * Anonymous glasses usage census delivery state (reader: analytics/AnalyticsClient; see
     * docs/GLASSES_CENSUS.md on the website). Only written when [Analytics.sharingEnabled] is on.
     * Holds the last uploaded snapshot's UTC day + content hash (so an unchanged snapshot is sent at
     * most daily, like the heartbeat) and a batched JSON map of pending media-sync outcome counts.
     * No MAC address, name, or firmware string is stored here.
     */
    object GlassesCensus : PrefsFile("glasses_census") {
        val lastSnapshotDay = string("last_snapshot_day", "")
        val lastSnapshotHash = string("last_snapshot_hash", "")
        val pendingSyncCounts = string("pending_sync_counts", "{}")

        /**
         * Batched JSON map of pending firmware-update census counts, keyed by
         * `family|base|target|phase|outcome` (see shared devices/firmware/FirmwareCensus). Same
         * mechanism as [pendingSyncCounts]. Only non-identifying version strings; no MAC or name.
         */
        val pendingFirmwareCounts = string("pending_firmware_counts", "{}")
    }

    /** Relay used for firmware patches; unset means the default relay. */
    object RelayServer : PrefsFile("relay_server") {
        val baseUrl = optionalString("base_url")
    }

    /** `*` is an Android permission that was requested at least once. */
    object MetaPermissionRequests : PrefsFile("meta_permission_requests") {
        val requested = booleanFamily("*", false)
    }

    /** Hybrid Meta registration (reader: shared/glasses/MetaRegistration). */
    object MetaRegistration : PrefsFile("meta_registration") {
        /** A MetaSetupChoice name. */
        val setupChoice = string("setup_choice", "NONE")

        /** A MetaRegistrationPath name: the path Meta AI took on the last registration. */
        val recordedPath = string("recorded_path", "UNKNOWN")

        /** The user confirmed on the Meta setup that they are at least 18 (Terms of Use); required to register. */
        val ageConfirmed = boolean("age_confirmed", false)
    }

    /** Expanded sections of Settings (reader: ui/SettingsDestination); `*` is the section key. */
    object SettingsSections : PrefsFile("settings_sections") {
        val expanded = booleanFamily("*", true)
    }

    object LocalModelsSections : PrefsFile("local_models_sections") {
        val expanded = booleanFamily("section_*", false)
    }

    /**
     * The answer to "Do you need vision assistance?" (reader: shared/accessibility/VisionAssistancePreferences).
     * It reveals a disability, so it stays on the device: never synced or sent to analytics.
     */
    object Accessibility : PrefsFile("cyanbridge_accessibility") {
        /** A VisionAssistanceChoice name. */
        val visionAssistanceChoice = string("vision_assistance_choice", "UNSET")

        /** A UsagePurpose name: what the person answered to "How will you use CyanBridge?" during setup. */
        val usagePurpose = optionalString("usage_purpose")
    }

    /**
     * The latest AI answers spoken through the glasses, newest first, as a JSON array
     * (reader: shared/assistant/AssistantAnswerLog). Kept on the device only, like the chats.
     */
    object AnswerHistory : PrefsFile("assistant_answer_history") {
        val answersJson = string("answers_json", "[]")
    }

    /**
     * The Mentra SDK's record of the paired display glasses (reader: devices/mentra on Android),
     * restored with `setDefaultDevice` before `connectDefault` on launch.
     */
    object MentraSdkDevice : PrefsFile("mentra_sdk_device") {
        /** The SDK's `DeviceModel.deviceType`. */
        val model = optionalString("model")
        val deviceName = optionalString("name")
        val address = optionalString("address")
        val projectName = optionalString("project_name")
    }

    val files: List<PrefsFile> = listOf(
        Main, IosOnboarding, Appearance, ChatAppearance, SharedChatAppearance, NoteTags, SharedSettings,
        Analytics, DeviceProfile, VersionCheck, PhoneSpeed, GlassesCatalog, GlassesCensus, RelayServer, MetaPermissionRequests, SettingsSections,
        LocalModelsSections, MetaRegistration, Accessibility, AnswerHistory, MentraSdkDevice,
    )
}

/** Every preferences file the apps read or write. */
object AllPrefs {
    val files: List<PrefsFile> =
        AppPrefs.files + AssistantPrefs.files + AgentPrefs.files + ProPrefs.files +
            MemoryPrefs.files + MediaPrefs.files + PluginPrefs.files
}
