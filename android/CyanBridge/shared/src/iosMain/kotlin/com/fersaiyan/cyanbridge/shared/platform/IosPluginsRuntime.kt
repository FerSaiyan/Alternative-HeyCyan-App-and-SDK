package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.transcription.IosMeetingTranscriber
import com.fersaiyan.cyanbridge.shared.transcription.IosParakeet
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerLabel
import com.fersaiyan.cyanbridge.shared.plugins.PluginLanguages
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerLabelPolicy
import com.fersaiyan.cyanbridge.ai.speaker.TranslatorPhrasePolicy
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridge
import com.fersaiyan.cyanbridge.shared.ai.ChatAiService
import com.fersaiyan.cyanbridge.shared.ai.RelayClient
import com.fersaiyan.cyanbridge.shared.ai.RelayMedia
import com.fersaiyan.cyanbridge.shared.billing.ProTranscriptionModels
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs
import com.fersaiyan.cyanbridge.shared.ai.ChatMessage
import com.fersaiyan.cyanbridge.shared.assistant.PluginCommand
import com.fersaiyan.cyanbridge.shared.assistant.SpokenConversation
import com.fersaiyan.cyanbridge.shared.plugins.pluginVoiceHint
import com.fersaiyan.cyanbridge.shared.assistant.SpokenRoute
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_voice_microphone_paused
import com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks
import com.fersaiyan.cyanbridge.shared.display.DisplayContent
import com.fersaiyan.cyanbridge.shared.display.DisplayPriority
import com.fersaiyan.cyanbridge.shared.display.GlassesCaptions
import com.fersaiyan.cyanbridge.shared.display.GlassesDisplay
import com.fersaiyan.cyanbridge.shared.live.IosGeminiLive
import com.fersaiyan.cyanbridge.shared.live.video.IosGlassesLiveVideo
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidVideoMode
import com.fersaiyan.cyanbridge.shared.plugins.SharedNativePlugins
import com.fersaiyan.cyanbridge.shared.generated.resources.compose_plugin_name_handsfree_translator
import com.fersaiyan.cyanbridge.shared.generated.resources.compose_plugin_name_live_caption_relay
import com.fersaiyan.cyanbridge.shared.generated.resources.compose_plugin_name_meeting_spark_notes
import com.fersaiyan.cyanbridge.shared.generated.resources.compose_meeting_transcriber
import com.fersaiyan.cyanbridge.shared.generated.resources.meeting_rec_transcription_failed
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_caption_status
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_for_them
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_listening
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_listening_partial
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_shortcut_captions_desc
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_shortcut_meeting_desc
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_shortcut_start_capture
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_shortcut_start_captions
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_shortcut_start_translator
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_shortcut_start_walking
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_shortcut_stop_capture
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_shortcut_stop_captions
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_shortcut_stop_translator
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_shortcut_stop_walking
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_shortcut_summarize
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_shortcut_translator_desc
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_shortcut_walking_desc
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_translation_failed
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_plugins_translation_status
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_paused_for_question
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_remind_me_name
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_remind_me_spoken_reminder
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_session_auto_stopped
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_already_on
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_failed
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_finish_setup
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_name_captions
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_name_errand
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_name_notes
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_name_translate
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_name_walk
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_needs_mic
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_no_task
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_notes_summary
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_reminder_at
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_started
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_stopped
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_task_added
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_turn_on_first
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_voice_unsupported
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_title
import com.fersaiyan.cyanbridge.shared.plugins.CaptionEntry
import com.fersaiyan.cyanbridge.shared.plugins.CommunityPluginCardData
import com.fersaiyan.cyanbridge.shared.plugins.CommunityPluginCatalogParser
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginShortcutAction
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginShortcutButton
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginShortcutUiState
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginSupport
import com.fersaiyan.cyanbridge.shared.plugins.PluginHistory
import com.fersaiyan.cyanbridge.shared.plugins.PluginSessionLimits
import com.fersaiyan.cyanbridge.shared.plugins.PluginTranslation
import com.fersaiyan.cyanbridge.shared.plugins.PluginVoiceCommands
import com.fersaiyan.cyanbridge.shared.plugins.PreferencesRemindMeStorage
import com.fersaiyan.cyanbridge.shared.plugins.PluginVoiceHost
import com.fersaiyan.cyanbridge.shared.plugins.PluginVoiceReply
import com.fersaiyan.cyanbridge.shared.plugins.PluginVoiceRoute
import com.fersaiyan.cyanbridge.shared.plugins.PluginVoiceRoutes
import com.fersaiyan.cyanbridge.shared.plugins.QuestionPluginPause
import com.fersaiyan.cyanbridge.shared.plugins.RemindMeAlarms
import com.fersaiyan.cyanbridge.shared.plugins.RemindMeClock
import com.fersaiyan.cyanbridge.shared.plugins.RemindMeList
import com.fersaiyan.cyanbridge.shared.plugins.RemindMeOutcome
import com.fersaiyan.cyanbridge.shared.plugins.RemindMeReminder
import com.fersaiyan.cyanbridge.shared.plugins.TranslationEntry
import com.fersaiyan.cyanbridge.shared.plugins.settings.nativePluginEnabledPrefs
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidModelOption
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidReadinessResult
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettingsMessage
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettingsPlatform
import com.fersaiyan.cyanbridge.shared.prefs.MediaPrefs
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.ui.plugins.settings.PluginShortcutSlot
import com.fersaiyan.cyanbridge.shared.ui.plugins.settings.PluginVoicesUi
import com.fersaiyan.cyanbridge.shared.voiceprofile.IosVoiceProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionRecordPermissionGranted
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSCalendarUnitWeekday
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSDateFormatterMediumStyle
import platform.Foundation.NSDateFormatterNoStyle
import platform.Foundation.NSDateFormatterShortStyle
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIApplication
import platform.UserNotifications.UNAuthorizationOptionAlert
import platform.UserNotifications.UNAuthorizationOptionSound
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationSound
import platform.UserNotifications.UNTimeIntervalNotificationTrigger
import platform.UserNotifications.UNUserNotificationCenter

/**
 * The plugins that work on iPhone. Take one out and its card says "Coming soon on iPhone": it cannot be switched on, does
 * not run and is not offered by voice (also when an earlier build or a restored backup left it switched on).
 */
@OptIn(kotlin.experimental.ExperimentalNativeApi::class)
internal val IOS_READY_PLUGINS: Set<String> = setOfNotNull(
    NativePluginIds.ERRAND_BRAIN,
    NativePluginIds.MEETING_SPARK_NOTES,
    NativePluginIds.HANDS_FREE_TRANSLATOR,
    NativePluginIds.LIVE_CAPTION_RELAY,
    NativePluginIds.VISUAL_DIARY,
    // Blind users rely on it: debug builds only until it passed the walks on a real iPhone with real glasses.
    NativePluginIds.WALKING_AID.takeIf { kotlin.native.Platform.isDebugBinary },
)

/** No plugin works on iPhone yet: the whole tab says "coming soon". */
internal val IOS_PLUGINS_COMING_SOON: Boolean get() = IOS_READY_PLUGINS.isEmpty()

/**
 * iOS runtime of the native plugins, aligned with Android 2.6.1 (LiveCaptionRelayService, HandsFreeTranslatorService
 * with TranslatorTwoWay, MeetingCaptureService + MeetingNotesWorker, RemindMe, WalkingAidService, PluginVoiceCommands,
 * PluginSessions, PluginQuestionPause and the glasses-tab shortcut):
 * - the Plugins switch only turns a plugin on; its voice tag (`[captions] start`, …) or the glasses-tab shortcut starts
 *   it, and turning it off stops it;
 * - captions and the translator listen in their source language and leave out the wearer's own phrases when a voice
 *   profile is set up (two-way: the wearer's phrases go to the other person on the loudspeaker); they pause during a
 *   glasses question and stop by themselves after 15 minutes unless kept running; on Pro (Android
 *   PluginSpeechMode.CLOUD, owner 2026-12-11) each phrase Apple's recognizer ends is transcribed again from its audio by
 *   the chosen cloud speech-to-text model (Apple's words are kept when that fails);
 * - Remind Me is filled from glasses questions only; due reminders are spoken through the glasses, with a local
 *   notification when the app is not running (spoken when it is opened again);
 * - Meeting Spark Notes is the meeting recorder plus its notes.
 */
class IosPluginsRuntime internal constructor(
    private val chatAiService: ChatAiService,
    /** The selected glasses, for Walking Aid's live video and link. */
    private val selectedGlassesDevice: () -> IosGlassesDevice,
    private val relayBaseUrl: String,
    private val onShortcutChanged: (NativePluginShortcutUiState?) -> Unit,
    /** Asks the selected glasses for an AI photo; the image arrives through [onGlassesImage]. */
    private val requestGlassesPhoto: suspend () -> Boolean,
    private val selectedClass: () -> DeviceClass,
    private val meetingRecorder: IosMeetingRecorder,
    /** A glasses question is running: the listening plugins pause meanwhile (Android PluginQuestionPause). */
    private val questionBusy: () -> Boolean,
    private val glassesBattery: () -> Int?,
) : SharedPluginsPlatform, NativePluginSettingsPlatform, PluginVoiceHost {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val httpClient = PlatformHttpClient()
    private val speechQueue = Mutex()
    private val catalog = PluginPrefs.Community.store()

    override val availablePluginIds: Set<String> = IOS_READY_PLUGINS
    override val comingSoonPluginIds: Set<String> = SharedNativePlugins.order.toSet() - IOS_READY_PLUGINS

    private val _enabled = MutableStateFlow(readEnabled())
    override val enabledPluginIds: StateFlow<Set<String>> = _enabled.asStateFlow()

    override val selectedGlasses: DeviceClass? get() = selectedClass().takeIf { it != DeviceClass.UNKNOWN }
    override val nativePluginSettings: NativePluginSettingsPlatform get() = this

    private fun readEnabled(): Set<String> =
        availablePluginIds.filterTo(LinkedHashSet(), ::isCatalogEnabled)

    private fun isCatalogEnabled(id: String) = id in availablePluginIds && catalog[PluginPrefs.Community.nativePluginEnabled[id]]

    // ── Plugins switch and settings ──

    /** Android CommunityPluginsDestination.applyNativePluginToggle. */
    override fun setPluginEnabled(id: String, enabled: Boolean) {
        if (id !in availablePluginIds) return
        catalog[PluginPrefs.Community.nativePluginEnabled[id]] = enabled
        // Walking Aid's own flag means "running": enabling leaves it alone.
        if (!(enabled && id == NativePluginIds.WALKING_AID)) nativePluginEnabledPrefs[id]?.set(enabled)
        if (id == NativePluginIds.VISUAL_DIARY) PluginPrefs.VisualDiary.enabled.set(enabled)
        if (!enabled) stopPlugin(id)
        // As on Android: switching it on fetches the detector it cannot start without.
        if (enabled && id == NativePluginIds.WALKING_AID && !IosWalkingAidModels.isDetectorInstalled) walkingAid.download()
        pluginSwitched(id, enabled)
        if (enabled) scope.launch { pluginVoiceHint(id)?.let { AppDialogs.toast(it, long = true) } }
    }

    override fun stopPlugin(pluginId: String) {
        when (pluginId) {
            NativePluginIds.WALKING_AID -> stopWalkingAid()
            NativePluginIds.VISUAL_DIARY -> diary.settingsChanged()
            // Off means off: a meeting that is being recorded ends (and is kept).
            NativePluginIds.MEETING_SPARK_NOTES -> if (meetingRecorder.meetingState.value.isRecording) meetingRecorder.stopMeetingCapture()
            NativePluginIds.LIVE_CAPTION_RELAY, NativePluginIds.HANDS_FREE_TRANSLATOR -> if (listening?.pluginId == pluginId) stopListening()
        }
    }

    override fun clearHistory(pluginId: String) {
        when (pluginId) {
            NativePluginIds.LIVE_CAPTION_RELAY -> captionHistory.clear()
            NativePluginIds.HANDS_FREE_TRANSLATOR -> translationHistory.clear()
            NativePluginIds.ERRAND_BRAIN -> remindMe.clear()
        }
    }

    override fun pluginSwitched(pluginId: String, enabled: Boolean) {
        if (pluginId == NativePluginIds.VISUAL_DIARY && enabled) diary.settingsChanged()
        // The open conversation still has the old plugin list.
        if (pluginId in PluginVoiceRoutes.TAGGED_PLUGIN_IDS) SpokenConversation.reset()
        _enabled.value = readEnabled()
        refreshShortcut()
    }

    override fun setKeepRunning(pluginId: String, keep: Boolean) {
        PluginPrefs.Community.keepRunning[pluginId].set(keep)
        sessions[pluginId]?.let { beginSession(pluginId, it.startedAtMs) }
    }

    override fun shortcutChanged() = refreshShortcut()

    override suspend fun voices(pluginId: String): PluginVoicesUi {
        val enrolled = IosVoiceProfile.available && IosVoiceProfile.isEnrolled()
        val blocker = if (pluginId == NativePluginIds.HANDS_FREE_TRANSLATOR) twoWayBlocker(enrolled) else null
        return PluginVoicesUi(enrolled = enrolled, labels = enrolled, twoWayBlocker = blocker)
    }

    /** Two-way needs a voice profile, a fixed "their language" and Apple's on-device recognizer for both languages. */
    private fun twoWayBlocker(enrolled: Boolean): TranslatorPhrasePolicy.TwoWayBlocker? {
        val autoDetect = PluginPrefs.HandsFreeTranslator.autoDetect.get()
        val checks = enrolled && !autoDetect
        return TranslatorPhrasePolicy.twoWayBlocker(
            enrolled = enrolled,
            sdkInt = Int.MAX_VALUE,
            autoDetect = autoDetect,
            theirLanguageRecognizer = checks && IosSpeechEngine.supportsOnDevice(PluginTranslation.localeTag(PluginPrefs.HandsFreeTranslator.sourceLanguage.get())),
            yourLanguageRecognizer = checks && IosSpeechEngine.supportsOnDevice(PluginTranslation.localeTag(PluginLanguages.yours(PluginPrefs.HandsFreeTranslator.targetLanguage.get()))),
        )
    }

    private var transcriberLabel = ""

    override fun meetingTranscriberLabel(): String = transcriberLabel

    override fun offersProSpeechChoice(): Boolean = IosProRouting.isActive

    override fun meetingParakeetOnDevice(): Boolean = IosParakeet.canRun(platformLanguageTag())

    /** The failure is kept on the recording: Media shows it with Retry. Here it is logged and toasted too. */
    override fun summarizeLatestMeeting() {
        scope.launch {
            runCatching { meetingRecorder.processLatest() }
                .onFailure { error ->
                    PlatformLogger.w(TAG, "Meeting notes failed: ${error.message}")
                    if (error !is kotlinx.coroutines.CancellationException) {
                        AppDialogs.toast(getString(Res.string.meeting_rec_transcription_failed, error.message.orEmpty()), long = true)
                    }
                }
            refreshTranscriberLabel()
        }
    }

    private suspend fun refreshTranscriberLabel() {
        transcriberLabel = getString(Res.string.compose_meeting_transcriber, IosMeetingTranscriber.engineName())
    }

    // ── Remind Me ──

    private val reminderTimers = mutableMapOf<String, Job>()

    private val alarms = object : RemindMeAlarms {
        override fun schedule(reminder: RemindMeReminder) {
            reminderTimers.remove(reminder.id)?.cancel()
            reminderTimers[reminder.id] = scope.launch {
                delay((reminder.reminderTime - platformCurrentTimeMillis()).coerceAtLeast(0L))
                reminderTimers.remove(reminder.id)
                speakDueReminders()
            }
            scheduleNotification(reminder)
        }

        override fun cancel(reminder: RemindMeReminder) {
            reminderTimers.remove(reminder.id)?.cancel()
            UNUserNotificationCenter.currentNotificationCenter().removePendingNotificationRequestsWithIdentifiers(listOf(notificationId(reminder)))
        }
    }

    override val remindMe: RemindMeList = RemindMeList(
        storage = PreferencesRemindMeStorage(PluginPrefs.ErrandBrainStore.store(), PluginPrefs.ErrandBrain.store()),
        clock = IosRemindMeClock,
        alarms = alarms,
        newId = { NSUUID().UUIDString },
    )

    /** The fallback when the app is not running at the due time: a local notification (Android shows one too). */
    private fun scheduleNotification(reminder: RemindMeReminder) {
        scope.launch {
            val title = getString(Res.string.plugin_remind_me_name)
            val center = UNUserNotificationCenter.currentNotificationCenter()
            center.requestAuthorizationWithOptions(UNAuthorizationOptionAlert or UNAuthorizationOptionSound) { granted, _ ->
                if (!granted) {
                    PlatformLogger.w(TAG, "Notifications are off: a reminder is only spoken while CyanBridge runs")
                    return@requestAuthorizationWithOptions
                }
                scope.launch {
                    // Deleted, or already spoken, while iOS asked the user.
                    if (reminder.id !in reminderTimers) return@launch
                    val content = UNMutableNotificationContent()
                    content.setTitle(title)
                    content.setBody(reminder.title)
                    content.setSound(UNNotificationSound.defaultSound)
                    val seconds = ((reminder.reminderTime - platformCurrentTimeMillis()) / 1000.0).coerceAtLeast(1.0)
                    val trigger = UNTimeIntervalNotificationTrigger.triggerWithTimeInterval(seconds, repeats = false)
                    center.addNotificationRequest(UNNotificationRequest.requestWithIdentifier(notificationId(reminder), content, trigger), null)
                }
            }
        }
    }

    private fun notificationId(reminder: RemindMeReminder) = "remind-me-${reminder.id}"

    /**
     * Says every due reminder through the glasses (Android RemindMe.onReminderDue: "Reminder: …"), also those that came
     * due while the app was not running. Called by the in-app timers and when the app becomes active.
     */
    fun speakDueReminders() {
        val due = remindMe.takeDue()
        if (due.isEmpty()) return
        val center = UNUserNotificationCenter.currentNotificationCenter()
        center.removeDeliveredNotificationsWithIdentifiers(due.map(::notificationId))
        center.removePendingNotificationRequestsWithIdentifiers(due.map(::notificationId))
        scope.launch {
            due.forEach { reminder ->
                PlatformLogger.i(TAG, "Reminder due: ${reminder.title}")
                showOnGlasses("reminder", DisplayContent.Card(getString(Res.string.plugin_remind_me_name), reminder.title))
                speak(getString(Res.string.plugin_remind_me_spoken_reminder, reminder.title))
            }
        }
    }

    /** The app came to the foreground: reminders that came due meanwhile are spoken now. */
    fun onAppActive() {
        if (NativePluginIds.ERRAND_BRAIN in availablePluginIds) speakDueReminders()
    }

    override fun formatTime(ms: Long): String = format(ms, NSDateFormatterNoStyle, NSDateFormatterShortStyle)

    /** Android RemindMeSpoken.timeText: the time today, otherwise the date and time. */
    private fun spokenTime(ms: Long): String {
        val calendar = NSCalendar.currentCalendar
        val sameDay = calendar.isDate(dateOf(ms), inSameDayAsDate = NSDate())
        return if (sameDay) formatTime(ms) else format(ms, NSDateFormatterMediumStyle, NSDateFormatterShortStyle)
    }

    private fun format(ms: Long, date: platform.Foundation.NSDateFormatterStyle, time: platform.Foundation.NSDateFormatterStyle): String {
        val formatter = NSDateFormatter()
        formatter.dateStyle = date
        formatter.timeStyle = time
        return formatter.stringFromDate(dateOf(ms))
    }

    // ── Live sessions (Android PluginSessions) ──

    private class Session(val startedAtMs: Long, val stop: Job?)

    private val sessions = mutableMapOf<String, Session>()

    /** A session began; it stops by itself after the limit unless "Keep running until I stop it" is on. */
    private fun beginSession(pluginId: String, startedAtMs: Long = platformCurrentTimeMillis()) {
        sessions.remove(pluginId)?.stop?.cancel()
        val keep = PluginPrefs.Community.keepRunning[pluginId].get()
        val timeout = if (keep) null else scope.launch {
            delay((startedAtMs + PluginSessionLimits.LIMIT_MS - platformCurrentTimeMillis()).coerceAtLeast(0L))
            PlatformLogger.i(TAG, "$pluginId reached its ${PluginSessionLimits.DEFAULT_LIMIT_MINUTES}-minute limit: stopping")
            sessions.remove(pluginId)
            stopPlugin(pluginId)
            val route = PluginVoiceRoutes.ofPlugin(pluginId) ?: return@launch
            speak(getString(Res.string.plugin_session_auto_stopped, getString(spokenName(route)), PluginSessionLimits.DEFAULT_LIMIT_MINUTES))
        }
        sessions[pluginId] = Session(startedAtMs, timeout)
    }

    private fun endSession(pluginId: String) {
        sessions.remove(pluginId)?.stop?.cancel()
    }

    /** A short message on glasses with a display; nothing on others. */
    private fun showOnGlasses(name: String, card: DisplayContent.Card) {
        scope.launch { GlassesBridge.display.show(name, card, DisplayPriority.ALERT, GlassesDisplay.ALERT_MS) }
    }

    // ── Live Caption Relay and Hands-Free Translator ──

    private val captionHistory = PluginHistory(PluginPrefs.LiveCaptionRelayStore.store(), PluginPrefs.LiveCaptionRelayStore.captionsJson, CaptionEntry.serializer())
    private val translationHistory =
        PluginHistory(PluginPrefs.HandsFreeTranslatorStore.store(), PluginPrefs.HandsFreeTranslatorStore.translationsJson, TranslationEntry.serializer())

    /** The listening plugin that holds the microphone (captions or the translator; one at a time on iOS). */
    private inner class Listening(val pluginId: String) {
        var engine: IosSpeechEngine? = null
        var labels = false
        /** Pro: phrases are transcribed again by the cloud speech-to-text model (their audio is kept). */
        var cloud = false
        var twoWay = false
        var paused = false
        var status = ""
        val busy = Mutex()
        val glasses = GlassesCaptions(pluginId, GlassesBridge.display)

        /** "Listening: …" in the app language, with [PARTIAL_MARK] where the words go (set when the session starts). */
        var partialTemplate = PARTIAL_MARK

        fun newEngine(): IosSpeechEngine {
            val language = when (pluginId) {
                NativePluginIds.LIVE_CAPTION_RELAY -> PluginTranslation.localeTag(PluginPrefs.LiveCaptionRelay.sourceLanguage.get())
                else -> PluginTranslation.localeTag(PluginPrefs.HandsFreeTranslator.sourceLanguage.get())
                    .takeIf { !PluginPrefs.HandsFreeTranslator.autoDetect.get() }
            }
            return IosSpeechEngine(
                onPartial = { partial ->
                    show(partialTemplate.replace(PARTIAL_MARK, partial.take(STATUS_CHARS)))
                    val translates = pluginId != NativePluginIds.LIVE_CAPTION_RELAY || PluginPrefs.LiveCaptionRelay.translationEnabled.get()
                    if (!translates) glasses.partial(partial)
                },
                onPhrase = { text, audio -> scope.launch { onPhrase(this@Listening, text, audio) } },
                languageTag = language,
                keepAudio = labels || cloud,
                onListening = { on -> scope.launch { if (listening === this@Listening && !paused) showMicrophone(on) } },
            )
        }

        /** "Listening" only while the microphone is really open; a deaf user reads the glasses, so they show a loss too. */
        suspend fun showMicrophone(on: Boolean) {
            show(getString(if (on) Res.string.i18n_ios_plugins_listening else Res.string.ios_voice_microphone_paused))
            if (on == microphoneOn) return
            microphoneOn = on
            PlatformLogger.i(TAG, "$pluginId microphone ${if (on) "on" else "not available"} (${IosBackgroundExecution.describe()})")
            showOnGlasses("microphone", DisplayContent.Card(getString(SharedNativePlugins.name(pluginId)), status))
        }

        private var microphoneOn = true

        fun show(text: String) {
            status = text
            if (listening === this) refreshShortcut()
        }
    }

    private var listening: Listening? = null
    private var questionWatch: Job? = null
    /** One per session: the hold of a question that outlived the last session must not pause the next one for good. */
    private var questionPause = QuestionPluginPause()

    /** A glasses question or Gemini Live uses the microphone and the speaker. */
    private fun otherAudioRuns(): Boolean = questionBusy() || IosGeminiLive.isRunning

    private suspend fun startListening(pluginId: String): Boolean {
        listening?.let { if (it.pluginId == pluginId) return true else stopListening() }
        val session = Listening(pluginId)
        session.partialTemplate = getString(Res.string.i18n_ios_plugins_listening_partial, PARTIAL_MARK)
        session.labels = IosVoiceProfile.available && IosVoiceProfile.isEnrolled()
        session.cloud = IosProRouting.isActive
        if (pluginId == NativePluginIds.HANDS_FREE_TRANSLATOR) {
            session.twoWay = session.labels && PluginPrefs.HandsFreeTranslator.twoWay.get() && twoWayBlocker(true) == null
        }
        val engine = session.newEngine()
        val error = engine.start()
        if (error != null) {
            PlatformLogger.w(TAG, "$pluginId could not start: $error")
            return false
        }
        session.engine = engine
        session.glasses.open()
        listening = session
        questionPause = QuestionPluginPause()
        questionPause.started(pluginId)
        PlatformLogger.i(TAG, "$pluginId listening (labels=${session.labels} twoWay=${session.twoWay} cloud=${session.cloud})")
        session.show(getString(Res.string.i18n_ios_plugins_listening))
        beginSession(pluginId)
        watchQuestions()
        return true
    }

    private fun stopListening() {
        val session = listening ?: return
        listening = null
        session.engine?.stop()
        session.engine = null
        session.glasses.close()
        questionPause.stopped(session.pluginId)
        questionWatch?.cancel()
        questionWatch = null
        endSession(session.pluginId)
        IosPluginSpeech.stop()
        releaseAudioWhenIdle()
        refreshShortcut()
    }

    /** The microphone's call link keeps the glasses in "call" mode (no buttons, no wake word) until it is ended. */
    private fun releaseAudioWhenIdle() {
        if (!otherAudioRuns() && listening == null && !isWalkingAidActive) IosRecordingGuard.releaseAudio()
    }

    /** Android PluginQuestionPause: the capture stops while a glasses question runs and resumes after it. */
    private fun watchQuestions() {
        questionWatch?.cancel()
        questionWatch = scope.launch {
            var held = false
            while (isActive && listening != null) {
                val busy = otherAudioRuns()
                val now = platformElapsedRealtimeMillis()
                // A long Gemini Live session is not a lost end signal.
                if (busy && held) questionPause.refresh(QuestionPluginPause.QUESTION, now)
                val actions = when {
                    busy && !held -> questionPause.acquire(QuestionPluginPause.QUESTION, now).also { held = true }
                    !busy && held -> questionPause.release(QuestionPluginPause.QUESTION, now).also { held = false }
                    else -> questionPause.tick(now)
                }
                actions.forEach { action ->
                    val session = listening?.takeIf { it.pluginId == action.pluginId } ?: return@forEach
                    when (action) {
                        is QuestionPluginPause.Action.Pause -> {
                            session.paused = true
                            session.engine?.stop()
                            session.engine = null
                            session.show(getString(Res.string.plugin_paused_for_question))
                        }
                        is QuestionPluginPause.Action.Resume -> {
                            session.paused = false
                            // Refused now (the phone is locked), the engine tries again by itself and reports it.
                            val engine = session.newEngine().also { session.engine = it }
                            val open = engine.resumeListening()
                            if (listening === session) session.showMicrophone(open) else engine.stop()
                        }
                    }
                }
                delay(QUESTION_POLL_MS)
            }
        }
    }

    /** A finished phrase: labelled "You" or "Other" with a voice profile, then captioned or translated. */
    private suspend fun onPhrase(session: Listening, text: String, audio: ShortArray?) {
        if (listening !== session || session.paused) return
        val label = if (session.labels && audio != null) {
            SpeakerLabelPolicy.label(IosVoiceProfile.check(audio, flow = session.pluginId).reason)
        } else {
            null
        }
        when (session.pluginId) {
            NativePluginIds.LIVE_CAPTION_RELAY -> if (SpeakerLabelPolicy.caption(label)) {
                val heard = heard(session, text, audio, PluginPrefs.LiveCaptionRelay.sourceLanguage.get())
                caption(session, heard, label)
            } else {
                PlatformLogger.i(TAG, "Phrase not captioned speaker=you chars=${text.length}")
            }
            NativePluginIds.HANDS_FREE_TRANSLATOR -> when (TranslatorPhrasePolicy.action(label, session.twoWay)) {
                TranslatorPhrasePolicy.Action.SKIP -> PlatformLogger.i(TAG, "Phrase skipped speaker=you chars=${text.length}")
                TranslatorPhrasePolicy.Action.TO_WEARER -> {
                    val source = PluginPrefs.HandsFreeTranslator.sourceLanguage.get().takeIf { !PluginPrefs.HandsFreeTranslator.autoDetect.get() }
                    translateForWearer(session, heard(session, text, audio, source), label)
                }
                TranslatorPhrasePolicy.Action.TO_OTHER_PERSON -> audio?.let { translateForOtherPerson(session, it) }
            }
        }
    }

    private val relay by lazy { RelayClient(IosRelaySettings, IosHttpTransport) }

    /** What was said: Apple's [text], or on Pro the cloud model's transcript of the phrase's [audio] when it gives one. */
    private suspend fun heard(session: Listening, text: String, audio: ShortArray?, language: String?): String =
        if (session.cloud && audio != null) cloudText(audio, language) ?: text else text

    /**
     * Pro (Android PluginSpeechInterpreter CLOUD): the phrase as 16 kHz WAV to /api/pro/transcribe with the chosen
     * model and [language] as hint (none for auto-detect); null when it fails (no network, quota used up).
     */
    private suspend fun cloudText(audio: ShortArray, language: String?): String? {
        val hint = language?.trim()?.takeIf { it.isNotEmpty() && it != "auto" }
        val store = ProPrefs.Ai.store()
        val models = ProTranscriptionModels.offered(store)
        val model = ProTranscriptionModels.forLanguage(ProTranscriptionModels.selected(store), hint, models)
        return try {
            val wav = QuestionAudio.wav(audio)
            val started = platformElapsedRealtimeMillis()
            val result = relay.transcribe(RelayMedia("phrase.wav") { wav }, "audio/wav", hint, timestamps = false, model = model)
            PlatformLogger.i(TAG, "Cloud speech-to-text: ${audio.size / 16} ms of audio in ${platformElapsedRealtimeMillis() - started} ms (served ${result.model})")
            result.text.trim().takeIf { it.isNotBlank() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            PlatformLogger.w(TAG, "Cloud speech-to-text failed: ${t.message}")
            null
        }
    }

    /** Android LiveCaptionRelayService.saveCaption: translated when chosen, saved, shown on the glasses. */
    private suspend fun caption(session: Listening, text: String, label: SpeakerLabel?) {
        val source = PluginPrefs.LiveCaptionRelay.sourceLanguage.get()
        var entry = CaptionEntry(platformCurrentTimeMillis(), text, null, source, null, 0f, SpeakerLabelPolicy.stored(label))
        if (PluginPrefs.LiveCaptionRelay.translationEnabled.get()) {
            val target = PluginLanguages.yours(PluginPrefs.LiveCaptionRelay.targetLanguage.get())
            val translated = session.busy.withLock {
                ask(PluginTranslation.captionPrompt(text, source, target, PluginPrefs.LiveCaptionRelay.customPrompt.get()))?.let(PluginTranslation::cleanReply)
            }
            if (translated != null) entry = entry.copy(translatedText = translated, targetLanguage = target)
        }
        if (listening !== session) return
        captionHistory.add(entry, PluginPrefs.LiveCaptionRelay.maxHistory.get())
        val display = entry.translatedText ?: entry.originalText
        session.show(getString(Res.string.i18n_ios_plugins_caption_status, display.take(STATUS_CHARS)))
        session.glasses.final(display, entry.originalText, source, entry.targetLanguage)
    }

    /** Android HandsFreeTranslatorService.translatePhrase + deliver: stored, spoken (when chosen, always in two-way), shown. */
    private suspend fun translateForWearer(session: Listening, phrase: String, label: SpeakerLabel?) {
        val source = PluginPrefs.HandsFreeTranslator.sourceLanguage.get()
        val target = PluginLanguages.yours(PluginPrefs.HandsFreeTranslator.targetLanguage.get())
        val autoDetect = PluginPrefs.HandsFreeTranslator.autoDetect.get()
        val translated = session.busy.withLock {
            ask(PluginTranslation.translationPrompt(phrase, source, target, autoDetect, PluginPrefs.HandsFreeTranslator.customPrompt.get()))?.let(PluginTranslation::cleanReply)
        }
        if (translated == null) {
            session.show(getString(Res.string.i18n_ios_plugins_translation_failed))
            return
        }
        if (listening !== session) return
        val entry = TranslationEntry(
            timestampMs = platformCurrentTimeMillis(),
            originalText = phrase,
            translatedText = translated,
            sourceLanguage = if (autoDetect) PluginTranslation.detectLanguage(phrase) else source,
            targetLanguage = target,
            speaker = SpeakerLabelPolicy.stored(label),
        )
        translationHistory.add(entry, PluginPrefs.HandsFreeTranslator.maxHistory.get())
        session.show(getString(Res.string.i18n_ios_plugins_translation_status, translated.take(STATUS_CHARS)))
        session.glasses.final(translated, phrase, source, target)
        if (session.twoWay || PluginPrefs.HandsFreeTranslator.speakTranslation.get()) {
            speakWithoutEcho(session, translated, PluginTranslation.localeTag(target), loudspeaker = false)
        }
    }

    /**
     * Two-way (Android TranslatorTwoWay): the wearer's phrase is recognized again in the wearer's language, translated
     * into the other person's and spoken on the phone's loudspeaker, with the microphone muted meanwhile.
     */
    private suspend fun translateForOtherPerson(session: Listening, audio: ShortArray) {
        val theirLanguage = PluginPrefs.HandsFreeTranslator.sourceLanguage.get()
        val yourLanguage = PluginLanguages.yours(PluginPrefs.HandsFreeTranslator.targetLanguage.get())
        // Pro: the cloud model hears it in the wearer's language; Apple's on-device recognizer otherwise (or on failure).
        val cloudText = if (session.cloud) cloudText(audio, yourLanguage) else null
        val text = cloudText ?: IosSpeechEngine.recognize(audio, PluginTranslation.localeTag(yourLanguage)) ?: run {
            PlatformLogger.i(TAG, "Own phrase not recognized in the wearer's language; not translated")
            return
        }
        val translated = session.busy.withLock {
            ask(PluginTranslation.translationPrompt(text, yourLanguage, theirLanguage, false, PluginPrefs.HandsFreeTranslator.customPrompt.get()))?.let(PluginTranslation::cleanReply)
        } ?: return
        if (listening !== session) return
        translationHistory.add(
            TranslationEntry(platformCurrentTimeMillis(), text, translated, yourLanguage, theirLanguage, speaker = SpeakerLabelPolicy.stored(SpeakerLabel.YOU)),
            PluginPrefs.HandsFreeTranslator.maxHistory.get(),
        )
        session.show(getString(Res.string.i18n_ios_plugins_for_them, translated.take(STATUS_CHARS)))
        speakWithoutEcho(session, translated, PluginTranslation.localeTag(theirLanguage), loudspeaker = true)
    }

    /** Speaks with the microphone muted, plus Android's echo tail (TranslatorTwoWay.ECHO_TAIL_MS). */
    private suspend fun speakWithoutEcho(session: Listening, text: String, languageTag: String, loudspeaker: Boolean) = speechQueue.withLock {
        session.engine?.setPaused(true)
        try {
            IosPluginSpeech.speak(text, languageTag, loudspeaker = loudspeaker)
            delay(ECHO_TAIL_MS)
        } finally {
            session.engine?.setPaused(false)
        }
    }

    private suspend fun ask(prompt: String): String? = runCatching {
        chatAiService.chat(listOf(ChatMessage("user", prompt))).message.content.trim().takeIf { it.isNotBlank() }
    }.onFailure { PlatformLogger.w(TAG, "Plugin model request failed: ${it.message}") }.getOrNull()

    private var noticeSpeaking = false

    /**
     * A plugin notice through the glasses (Android PluginSpeech): after a running question, without the listening
     * plugin hearing it, and without ending a recording.
     */
    private suspend fun speak(text: String) = speechQueue.withLock {
        val background = IosBackgroundExecution.begin("plugin notice")
        withTimeoutOrNull(NOTICE_QUESTION_WAIT_MS) { while (otherAudioRuns()) delay(QUESTION_POLL_MS) }
        listening?.engine?.setPaused(true)
        noticeSpeaking = true
        try {
            IosRecordingGuard.usePlaybackRoute()
            IosChatPlatform.speak(text)
            if (listening != null) delay(ECHO_TAIL_MS)
        } finally {
            noticeSpeaking = false
            listening?.engine?.setPaused(false)
            releaseAudioWhenIdle()
            IosBackgroundExecution.end(background, "plugin notice spoken")
        }
    }

    // ── Walking Aid ──

    private val walkingAid = IosWalkingAidController(
        scope = scope,
        selectedClass = selectedClass,
        liveVideo = { selectedGlassesDevice().liveVideo },
        isLinked = { selectedGlassesDevice().isLinked },
        requestPhoto = requestGlassesPhoto,
        assistantBusy = { otherAudioRuns() || noticeSpeaking },
        isMeetingRecording = { meetingRecorder.meetingState.value.isRecording },
        say = { text -> scope.launch { speak(getString(text)) } },
        onStopped = ::stopWalkingAid,
    )

    val isWalkingAidActive: Boolean get() = walkingAid.isRunning

    /** Says aloud why it does not start (Android WalkingAidService); [isWalkingAidActive] tells whether it did. */
    override fun startWalkingAid() {
        if (NativePluginIds.WALKING_AID !in availablePluginIds || isWalkingAidActive) return
        if (!walkingAid.start()) return
        PluginPrefs.WalkingAid.enabled.set(true)
        beginSession(NativePluginIds.WALKING_AID)
        refreshShortcut()
    }

    override fun stopWalkingAid() {
        PluginPrefs.WalkingAid.enabled.set(false)
        walkingAid.stop()
        endSession(NativePluginIds.WALKING_AID)
        releaseAudioWhenIdle()
        refreshShortcut()
    }

    /** Walking Aid takes the glasses photos while it runs. */
    fun onGlassesImage(image: ByteArray) = walkingAid.onPhoto(image)

    private val walkingAidPhotos = IosQuestionPhotoHooks({ IosGlassesLiveVideo.newestJpeg(QUESTION_FRAME_MAX_AGE_MS) })

    /**
     * While Walking Aid has the camera for its video, "what is in front of me?" is answered from its newest picture
     * (Android WalkingAidService.freshFrameForQuestion); otherwise the selected glasses' [own] hooks.
     */
    fun questionHooks(own: AssistantGlassesHooks): AssistantGlassesHooks =
        if (walkingAid.hasVideo && !IosGlassesVoiceStream.vendorAttached) walkingAidPhotos else own

    override val rideInput: RideInput get() = IosWalkingAidRide

    override fun walkingAidSettings(): WalkingAidSettingsPlatform = object : WalkingAidSettingsPlatform {
        override val hasCamera: Boolean get() = NativePluginSupport.hasPluginCamera(selectedClass())
        override val cameraUnavailableReason: String? get() = selectedClass().displayName().takeIf { !hasCamera }
        override fun videoMode(store: PlatformPreferences) = walkingAid.videoMode()
        override val liveVideoMode: WalkingAidVideoMode?
            get() = if (selectedGlassesDevice().liveVideo == null) null else WalkingAidVideoMode.defaultFor(selectedClass(), Int.MAX_VALUE)
        override fun isServiceRunning(): Boolean = isWalkingAidActive

        /** Only the detector is needed; depth does not exist on iPhone. */
        override fun checkReadiness() = WalkingAidReadinessResult(
            isReady = IosWalkingAidModels.isDetectorInstalled,
            yoloReady = IosWalkingAidModels.isDetectorInstalled,
            depthReady = false,
            llmReady = true,
            requiresProForCloud = false,
            missingDetails = emptyList(),
        )
        override fun isDetectorInstalled(): Boolean = IosWalkingAidModels.isDetectorInstalled
        override fun isInstallingModel(): Boolean = IosWalkingAidModels.isDownloading
        override suspend fun installModel(entryId: String, onProgress: (percent: Int) -> Unit) = IosWalkingAidModels.install()
        override suspend fun runLatencyBenchmark(depthEnabled: Boolean, depthSource: String, focusDescription: String) = ""
        override suspend fun runAcquisitionBenchmark() = ""
        override suspend fun translateFocusToEnglish(original: String, source: String) = original
        override suspend fun fetchCloudModels(): List<WalkingAidModelOption> = emptyList()
        override fun clearImageHistory() = PluginPrefs.WalkingAidImageStore.historyJson.set("[]")
        override fun showMessage(message: WalkingAidSettingsMessage, detail: String?) = PlatformLogger.i(TAG, "Walking Aid: $message $detail")
    }

    // ── Visual Diary ──

    private val diary = IosVisualDiary(
        scope = scope,
        selectedClass = selectedClass,
        glasses = selectedGlassesDevice,
        batteryPercent = glassesBattery,
        otherWork = {
            otherAudioRuns() || noticeSpeaking || listening != null || isWalkingAidActive || meetingRecorder.meetingState.value.isRecording
        },
    )
    override val visualDiary: VisualDiaryHost get() = diary

    // ── Voice commands (Android PluginVoiceCommands) ──

    /**
     * The plugin routes the decision turn offers now: those on in Plugins, plus any plugin running now, so "stop" always
     * reaches a running plugin (on 09/12 a running Walking Aid was missing from the decision and "desligar o walking
     * aid" came back as [ignore]).
     */
    fun offeredRoutes(): Set<PluginVoiceRoute> {
        val catalogOffered = PluginVoiceRoutes.offered(::isCatalogEnabled, selectedClass())
        val running = runningRoutes()
        val missing = running - catalogOffered
        if (missing.isNotEmpty()) {
            PlatformLogger.w(
                TAG,
                "Voice tags: ${missing.joinToString { it.name }} running but not offered by Plugins " +
                    "(catalog=${missing.joinToString { "${it.name}:${isCatalogEnabled(it.pluginId)}" }} class=${selectedClass()}); offering it to stop",
            )
        }
        return PluginVoiceRoute.entries.filterTo(LinkedHashSet()) { it in catalogOffered || it in running }
    }

    /** The plugins running now (named in the decision's user turn), whether or not Plugins still offers them. */
    fun runningRoutes(): Set<PluginVoiceRoute> = PluginVoiceRoute.entries.filterTo(LinkedHashSet(), ::isRunning)

    /** Runs a plugin tag's command and returns the sentence to say; null for a route that is not a plugin's. */
    suspend fun runVoiceCommand(route: SpokenRoute, command: PluginCommand?): String? {
        PlatformLogger.i(TAG, "Voice command ${route.tag} $command")
        val reply = PluginVoiceCommands.run(route, command, this) ?: return null
        val name = getString(spokenName(reply.route))
        return when (reply) {
            is PluginVoiceReply.Started -> listOfNotNull(
                reply.replaced?.let { getString(Res.string.plugin_voice_stopped, getString(spokenName(it))) },
                getString(Res.string.plugin_voice_started, name),
            ).joinToString(" ")
            is PluginVoiceReply.Stopped -> getString(Res.string.plugin_voice_stopped, name)
            is PluginVoiceReply.AlreadyOn -> getString(Res.string.plugin_voice_already_on, name)
            is PluginVoiceReply.TurnOnFirst -> getString(Res.string.plugin_voice_turn_on_first, name)
            is PluginVoiceReply.Unsupported -> getString(Res.string.plugin_voice_unsupported, name)
            is PluginVoiceReply.NeedsMicrophone -> getString(Res.string.plugin_voice_needs_mic, name)
            is PluginVoiceReply.FinishSetup -> getString(Res.string.plugin_voice_finish_setup, name)
            is PluginVoiceReply.Failed -> getString(Res.string.plugin_voice_failed, name)
            is PluginVoiceReply.NoTask -> getString(Res.string.plugin_voice_no_task)
            is PluginVoiceReply.NotesSummary -> listOfNotNull(
                if (reply.stopped) getString(Res.string.plugin_voice_stopped, name) else null,
                getString(Res.string.plugin_voice_notes_summary),
            ).joinToString(" ")
            is PluginVoiceReply.Remind -> when (val outcome = reply.outcome) {
                is RemindMeOutcome.ReminderSet -> getString(Res.string.plugin_voice_reminder_at, outcome.title, spokenTime(outcome.atMs))
                is RemindMeOutcome.TaskAdded -> getString(Res.string.plugin_voice_task_added, outcome.title)
                RemindMeOutcome.NothingToDo -> getString(Res.string.plugin_voice_no_task)
            }
        }.also { refreshShortcut() }
    }

    private fun spokenName(route: PluginVoiceRoute): StringResource = when (route) {
        PluginVoiceRoute.WALK -> Res.string.plugin_voice_name_walk
        PluginVoiceRoute.CAPTIONS -> Res.string.plugin_voice_name_captions
        PluginVoiceRoute.TRANSLATE -> Res.string.plugin_voice_name_translate
        PluginVoiceRoute.NOTES -> Res.string.plugin_voice_name_notes
        PluginVoiceRoute.REMIND -> Res.string.plugin_voice_name_errand
    }

    override fun isEnabled(pluginId: String): Boolean = isCatalogEnabled(pluginId)

    override fun isSupported(pluginId: String): Boolean = NativePluginSupport.supported(selectedClass(), pluginId)

    override fun isRunning(route: PluginVoiceRoute): Boolean = when (route) {
        PluginVoiceRoute.WALK -> isWalkingAidActive
        PluginVoiceRoute.CAPTIONS, PluginVoiceRoute.TRANSLATE -> listening?.pluginId == route.pluginId
        PluginVoiceRoute.NOTES -> meetingRecorder.meetingState.value.isRecording
        PluginVoiceRoute.REMIND -> false
    }

    override fun hasMicrophone(): Boolean = AVAudioSession.sharedInstance().recordPermission == AVAudioSessionRecordPermissionGranted

    override fun walkingAidReady(): Boolean = NativePluginSupport.hasPluginCamera(selectedClass())

    override suspend fun start(route: PluginVoiceRoute): Boolean = if (route.pluginId !in availablePluginIds) false else when (route) {
        PluginVoiceRoute.WALK -> {
            startWalkingAid()
            isWalkingAidActive
        }
        PluginVoiceRoute.CAPTIONS, PluginVoiceRoute.TRANSLATE -> startListening(route.pluginId)
        PluginVoiceRoute.NOTES -> startMeeting()
        PluginVoiceRoute.REMIND -> false
    }

    override suspend fun stop(route: PluginVoiceRoute) {
        when (route) {
            PluginVoiceRoute.WALK -> stopWalkingAid()
            PluginVoiceRoute.CAPTIONS, PluginVoiceRoute.TRANSLATE -> if (listening?.pluginId == route.pluginId) stopListening()
            PluginVoiceRoute.NOTES -> meetingRecorder.stopMeetingCapture()
            PluginVoiceRoute.REMIND -> Unit
        }
    }

    override fun summarizeNotes() = summarizeLatestMeeting()

    override fun remind(task: String): RemindMeOutcome = remindMe.addSpoken(task)

    /** Why the last recording did not start, in the app language. */
    private var meetingError: String? = null

    private suspend fun startMeeting(): Boolean {
        val error = meetingRecorder.start(MediaPrefs.MeetingCapture.lastTimerSec.get())
        meetingError = error
        if (error != null) PlatformLogger.w(TAG, "Meeting capture did not start: $error")
        return error == null
    }

    // ── Glasses-tab shortcut (Android NativePluginShortcutController) ──

    private var shortcutJob: Job? = null

    /** The card's texts come from the app's string resources, so the latest refresh replaces one still loading. */
    private fun refreshShortcut() {
        shortcutJob?.cancel()
        shortcutJob = scope.launch {
            val id = PluginShortcutSlot.pluginId()?.takeIf { it in availablePluginIds }
            onShortcutChanged(id?.let { shortcutState(it) })
        }
    }

    private suspend fun shortcutState(id: String): NativePluginShortcutUiState? {
        val status = listening?.takeIf { it.pluginId == id }?.status?.takeIf { it.isNotBlank() }
        return when (id) {
            NativePluginIds.MEETING_SPARK_NOTES -> NativePluginShortcutUiState(
                id = id,
                title = getString(Res.string.compose_plugin_name_meeting_spark_notes),
                description = getString(Res.string.i18n_ios_plugins_shortcut_meeting_desc),
                isEnabled = meetingRecorder.meetingState.value.isRecording,
                buttons = listOf(
                    NativePluginShortcutButton(NativePluginShortcutAction.START, getString(Res.string.i18n_ios_plugins_shortcut_start_capture)),
                    NativePluginShortcutButton(NativePluginShortcutAction.STOP, getString(Res.string.i18n_ios_plugins_shortcut_stop_capture)),
                    NativePluginShortcutButton(NativePluginShortcutAction.SUMMARIZE, getString(Res.string.i18n_ios_plugins_shortcut_summarize)),
                ),
            )
            NativePluginIds.LIVE_CAPTION_RELAY -> NativePluginShortcutUiState(
                id = id,
                title = getString(Res.string.compose_plugin_name_live_caption_relay),
                description = status ?: getString(Res.string.i18n_ios_plugins_shortcut_captions_desc),
                isEnabled = listening?.pluginId == id,
                buttons = listOf(
                    NativePluginShortcutButton(NativePluginShortcutAction.START, getString(Res.string.i18n_ios_plugins_shortcut_start_captions)),
                    NativePluginShortcutButton(NativePluginShortcutAction.STOP, getString(Res.string.i18n_ios_plugins_shortcut_stop_captions)),
                ),
            )
            NativePluginIds.HANDS_FREE_TRANSLATOR -> NativePluginShortcutUiState(
                id = id,
                title = getString(Res.string.compose_plugin_name_handsfree_translator),
                description = status ?: getString(Res.string.i18n_ios_plugins_shortcut_translator_desc),
                isEnabled = listening?.pluginId == id,
                buttons = listOf(
                    NativePluginShortcutButton(NativePluginShortcutAction.START, getString(Res.string.i18n_ios_plugins_shortcut_start_translator)),
                    NativePluginShortcutButton(NativePluginShortcutAction.STOP, getString(Res.string.i18n_ios_plugins_shortcut_stop_translator)),
                ),
            )
            NativePluginIds.WALKING_AID -> NativePluginShortcutUiState(
                id = id,
                title = getString(Res.string.walking_aid_title),
                description = getString(Res.string.i18n_ios_plugins_shortcut_walking_desc),
                isEnabled = isWalkingAidActive,
                buttons = listOf(
                    NativePluginShortcutButton(NativePluginShortcutAction.START, getString(Res.string.i18n_ios_plugins_shortcut_start_walking)),
                    NativePluginShortcutButton(NativePluginShortcutAction.STOP, getString(Res.string.i18n_ios_plugins_shortcut_stop_walking)),
                ),
            )
            // Remind Me has nothing to start or stop: it is filled from glasses questions.
            else -> null
        }
    }

    /** The glasses-tab card's buttons (Android NativePluginShortcutController.runNativePluginShortcut). */
    fun runShortcut(action: NativePluginShortcutAction) {
        val pluginId = PluginShortcutSlot.pluginId()?.takeIf { it in availablePluginIds } ?: return
        scope.launch {
            if (pluginId == NativePluginIds.MEETING_SPARK_NOTES) {
                when (action) {
                    NativePluginShortcutAction.START -> if (!startMeeting()) sayDidNotStart(PluginVoiceRoute.NOTES)
                    NativePluginShortcutAction.STOP -> meetingRecorder.stopMeetingCapture()
                    NativePluginShortcutAction.SUMMARIZE -> summarizeLatestMeeting()
                    else -> Unit
                }
            } else {
                val route = PluginVoiceRoutes.ofPlugin(pluginId)
                when (action) {
                    NativePluginShortcutAction.START -> if (route != null && NativePluginSupport.supported(selectedClass(), pluginId)) {
                        catalog[PluginPrefs.Community.nativePluginEnabled[pluginId]] = true
                        nativePluginEnabledPrefs[pluginId]?.takeIf { pluginId != NativePluginIds.WALKING_AID }?.set(true)
                        _enabled.value = readEnabled()
                        // Walking Aid says itself why it does not start.
                        if (!start(route) && route != PluginVoiceRoute.WALK) sayDidNotStart(route)
                    }
                    // Voice plugins stay on (their SMART tag stays offered): Stop only ends the session.
                    NativePluginShortcutAction.STOP -> if (route != null) stop(route)
                    else -> Unit
                }
            }
            refreshShortcut()
        }
    }

    /** Started from the screen and refused (no permission, microphone in use): a notice says so. */
    private suspend fun sayDidNotStart(route: PluginVoiceRoute) {
        val reason = meetingError?.takeIf { route == PluginVoiceRoute.NOTES }?.let { " $it." }.orEmpty()
        AppDialogs.toast(getString(Res.string.plugin_voice_failed, getString(spokenName(route))) + reason, long = true)
    }

    init {
        meetingRecorder.keepsAudio = { otherAudioRuns() || listening != null }
        IosRecordingGuard.pluginListening = { listening?.engine?.isListening == true }
        scope.launch { refreshTranscriberLabel() }
        // Android MeetingNotesWorker: a recording that ends is transcribed and summarized when the plugin says so.
        scope.launch {
            var wasRecording = false
            meetingRecorder.meetingState.collect { state ->
                if (wasRecording && !state.isRecording && isCatalogEnabled(NativePluginIds.MEETING_SPARK_NOTES) &&
                    PluginPrefs.MeetingSparkNotes.autoProcess.get()
                ) {
                    summarizeLatestMeeting()
                }
                wasRecording = state.isRecording
                if (PluginShortcutSlot.pluginId() == NativePluginIds.MEETING_SPARK_NOTES) refreshShortcut()
            }
        }
        // A previous run's Walking Aid flag means "running": it did not survive the app.
        PluginPrefs.WalkingAid.enabled.set(false)
        // Reminders that came due while the app was closed or suspended are spoken when it is opened again.
        platform.Foundation.NSNotificationCenter.defaultCenter.addObserverForName(
            platform.UIKit.UIApplicationDidBecomeActiveNotification,
            `object` = null,
            queue = platform.Foundation.NSOperationQueue.mainQueue,
        ) { _ -> onAppActive() }
        // After the host finished building (its dashboard state receives the shortcut card).
        scope.launch {
            diary.settingsChanged()
            if (NativePluginIds.ERRAND_BRAIN in availablePluginIds) {
                remindMe.rescheduleAll()
                speakDueReminders()
            }
            refreshShortcut()
        }
    }

    // ── Community catalog ──

    override suspend fun fetchCommunityPlugins(): List<CommunityPluginCardData> {
        val response = httpClient.get("$relayBaseUrl/plugins")
        check(response.isSuccessful) { "HTTP ${response.statusCode}" }
        return CommunityPluginCatalogParser.parse(response.body)
    }

    override fun openLink(url: String) {
        val target = NSURL.URLWithString(url) ?: return
        UIApplication.sharedApplication.openURL(target, options = emptyMap<Any?, Any?>(), completionHandler = null)
    }

    override suspend fun publishPlugin(title: String, author: String, description: String, category: String, link: String): Boolean {
        val body = buildJsonObject {
            put("title", title)
            put("author", author)
            put("description", description)
            put("category", category)
            put("taskernet_link", link)
        }.toString()
        return runCatching {
            httpClient.post("$relayBaseUrl/plugins/submit", body, mapOf("Content-Type" to "application/json")).isSuccessful
        }.getOrDefault(false)
    }

    private companion object {
        const val TAG = "IosPlugins"
        const val STATUS_CHARS = 280
        /** Where a partial transcript goes in the "Listening: …" template. */
        const val PARTIAL_MARK = "\u0000"
        const val ECHO_TAIL_MS = 600L
        const val QUESTION_POLL_MS = 100L
        /** A notice (a due reminder) waits this long for a running question or Gemini Live to end. */
        const val NOTICE_QUESTION_WAIT_MS = 60_000L
        const val QUESTION_FRAME_MAX_AGE_MS = 3_000L
    }
}

private fun dateOf(ms: Long): NSDate = NSDate.dateWithTimeIntervalSince1970(ms / 1000.0)

/** Remind Me's local clock on the iPhone calendar and time zone. */
private object IosRemindMeClock : RemindMeClock {
    override val nowMs: Long get() = platformCurrentTimeMillis()

    override fun dayOfWeek(ms: Long): Int {
        // NSCalendar: 1 = Sunday … 7 = Saturday; ISO: 1 = Monday … 7 = Sunday.
        val weekday = NSCalendar.currentCalendar.component(NSCalendarUnitWeekday, fromDate = dateOf(ms)).toInt()
        return (weekday + 5) % 7 + 1
    }

    override fun atLocal(ms: Long, plusDays: Int, hour: Int, minute: Int): Long {
        val calendar = NSCalendar.currentCalendar
        val day = calendar.dateByAddingUnit(NSCalendarUnitDay, value = plusDays.toLong(), toDate = dateOf(ms), options = 0u) ?: dateOf(ms)
        val at = calendar.dateBySettingHour(hour.toLong(), minute = minute.toLong(), second = 0, ofDate = day, options = 0u) ?: day
        return (at.timeIntervalSince1970 * 1000.0).toLong()
    }
}
