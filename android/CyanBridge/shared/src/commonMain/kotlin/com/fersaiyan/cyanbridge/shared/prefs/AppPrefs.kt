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
         * Settings → Media sync: the HeyCyan sync flow to use without asking. Null (the default,
         * and any unknown stored name) shows the flow picker on every Sync tap. Read lazily at
         * sync time; nothing migrates or rewrites it.
         */
        val mediaSyncFlow: PrefValue<GlassesSyncFlow?> = optionalString("media_sync_flow")
            .map(GlassesSyncFlow::fromStoredName) { it?.name }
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
        val providerType = string("provider_type", AgentProviderType.PRO_SUBSCRIPTION.name)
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
         * Per-install token minted on first use for the HeyCyan server-ticket bootstrap (getGlassesKey).
         * Empty until a provisioned build mints one; makes each install a distinct identity to the
         * vendor's per-token rate/anti-abuse accounting instead of a shared constant.
         */
        val serverAuthDeviceToken = string("server_auth_device_token", "")
    }

    object VersionCheck : PrefsFile("version_check") {
        val lastCheckTime = long("last_version_check_time", 0L)
        val remindedVersion = string("reminded_version", "")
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
        Analytics, DeviceProfile, VersionCheck, RelayServer, MetaPermissionRequests, SettingsSections,
        LocalModelsSections, MetaRegistration, Accessibility, MentraSdkDevice,
    )
}

/** Every preferences file the apps read or write. */
object AllPrefs {
    val files: List<PrefsFile> =
        AppPrefs.files + AssistantPrefs.files + AgentPrefs.files + ProPrefs.files +
            MemoryPrefs.files + MediaPrefs.files + PluginPrefs.files
}
