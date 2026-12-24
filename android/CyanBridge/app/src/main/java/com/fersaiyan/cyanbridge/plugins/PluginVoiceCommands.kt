package com.fersaiyan.cyanbridge.plugins

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionDefaults.PluginRoute
import com.fersaiyan.cyanbridge.audio.MeetingCapturePrefs
import com.fersaiyan.cyanbridge.audio.MeetingCaptureService
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.metarayban.MetaDatPermissions
import com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager
import com.fersaiyan.cyanbridge.plugins.errandbrain.RemindMeSpoken
import com.fersaiyan.cyanbridge.plugins.handsfreetranslator.HandsFreeTranslatorService
import com.fersaiyan.cyanbridge.plugins.livecaptionrelay.LiveCaptionRelayService
import com.fersaiyan.cyanbridge.plugins.meetingsparknotes.MeetingNotesWorker
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidService
import com.fersaiyan.cyanbridge.shared.assistant.PluginCommand
import com.fersaiyan.cyanbridge.shared.assistant.SpokenRoute
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.prefs.MediaPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.ui.CommunityPluginPrefs
import com.fersaiyan.cyanbridge.ui.hasBluetooth
import com.fersaiyan.cyanbridge.ui.hasNotificationPermission
import com.fersaiyan.cyanbridge.ui.nativePluginSupported

/**
 * Native plugins summoned by voice. A plugin's tag is in the SMART decision turn while the plugin is on in Plugins
 * (its catalog flag) and the selected glasses support it ([offered]); turning it on there starts nothing, the voice
 * command (or the glasses-tab shortcut) starts and stops it ([run]). Turning it off stops it.
 */
object PluginVoiceCommands {
    private const val TAG = "PluginVoice"

    /** The native plugin behind each route. */
    fun pluginId(route: PluginRoute): String = when (route) {
        PluginRoute.WALK -> NativePluginIds.WALKING_AID
        PluginRoute.CAPTIONS -> NativePluginIds.LIVE_CAPTION_RELAY
        PluginRoute.TRANSLATE -> NativePluginIds.HANDS_FREE_TRANSLATOR
        PluginRoute.NOTES -> NativePluginIds.MEETING_SPARK_NOTES
        PluginRoute.REMIND -> NativePluginIds.ERRAND_BRAIN
    }

    /** The plugin ids that have a voice tag (a change to one of them changes the decision turn). */
    val TAGGED_PLUGIN_IDS: Set<String> = PluginRoute.entries.map(::pluginId).toSet()

    /** The plugin routes the decision turn offers now. */
    fun offered(context: Context): Set<PluginRoute> {
        val selectedClass = runCatching { DeviceProfileStore.selectedClass(context) }.getOrNull()
        return PluginRoute.entries.filterTo(LinkedHashSet()) { route ->
            val id = pluginId(route)
            CommunityPluginPrefs.isNativePluginEnabled(context, id) && nativePluginSupported(selectedClass, id)
        }
    }

    /** The offered plugins that are running now (named in the decision's user turn). */
    fun running(context: Context): Set<PluginRoute> = offered(context).filterTo(LinkedHashSet()) { route ->
        when (route) {
            PluginRoute.WALK -> WalkingAidService.isRunning()
            PluginRoute.CAPTIONS -> LiveCaptionRelayService.isRunning()
            PluginRoute.TRANSLATE -> HandsFreeTranslatorService.isRunning()
            PluginRoute.NOTES -> MeetingCapturePrefs.getState(context).isRecording
            PluginRoute.REMIND -> false
        }
    }

    /** Runs [command] for [route]'s plugin and returns the sentence to say (never null: the user asked for something). */
    fun run(context: Context, route: SpokenRoute, command: PluginCommand?): String {
        val plugin = PluginRoute.entries.firstOrNull { it.route == route } ?: return ""
        val id = pluginId(plugin)
        val name = context.getString(spokenName(plugin))
        val selectedClass = runCatching { DeviceProfileStore.selectedClass(context) }.getOrNull()
        Log.i(TAG, "Voice command ${route.tag} $command")
        return when {
            !CommunityPluginPrefs.isNativePluginEnabled(context, id) -> context.getString(R.string.plugin_voice_turn_on_first, name)
            !nativePluginSupported(selectedClass, id) -> context.getString(R.string.plugin_voice_unsupported, name)
            command == null -> context.getString(R.string.plugin_voice_no_task)
            else -> runCatching { act(context, plugin, command, name) }
                .onFailure { Log.w(TAG, "Voice command ${route.tag} failed", it) }
                .getOrElse { context.getString(R.string.plugin_voice_failed, name) }
        }
    }

    private fun act(context: Context, plugin: PluginRoute, command: PluginCommand, name: String): String {
        val started = context.getString(R.string.plugin_voice_started, name)
        val stopped = context.getString(R.string.plugin_voice_stopped, name)
        val needsMic = context.getString(R.string.plugin_voice_needs_mic, name)
        return when (plugin) {
            PluginRoute.WALK -> when (command) {
                PluginCommand.Stop -> stopped.also { WalkingAidService.stop(context) }
                else -> when {
                    WalkingAidService.isRunning() -> context.getString(R.string.plugin_voice_already_on, name)
                    // Permission prompts and the Meta setup need the screen.
                    !walkingAidReady(context) -> context.getString(R.string.plugin_voice_finish_setup, name)
                    else -> started.also { WalkingAidService.start(context) }
                }
            }
            PluginRoute.CAPTIONS -> when (command) {
                PluginCommand.Stop -> stopped.also { LiveCaptionRelayService.stop(context) }
                else -> when {
                    LiveCaptionRelayService.isRunning() -> context.getString(R.string.plugin_voice_already_on, name)
                    !PluginVoicePermissions.hasRequiredPermissions(context) -> needsMic
                    else -> afterStoppingOther(context, PluginRoute.TRANSLATE, started).also { LiveCaptionRelayService.start(context) }
                }
            }
            PluginRoute.TRANSLATE -> when (command) {
                PluginCommand.Stop -> stopped.also { HandsFreeTranslatorService.stop(context) }
                else -> when {
                    HandsFreeTranslatorService.isRunning() -> context.getString(R.string.plugin_voice_already_on, name)
                    !PluginVoicePermissions.hasRequiredPermissions(context) -> needsMic
                    else -> afterStoppingOther(context, PluginRoute.CAPTIONS, started).also { HandsFreeTranslatorService.start(context) }
                }
            }
            PluginRoute.NOTES -> when (command) {
                PluginCommand.Stop -> stopped.also { MeetingCaptureService.stop(context) }
                PluginCommand.Summary -> {
                    val making = context.getString(R.string.plugin_voice_notes_summary)
                    // Notes are made of a finished recording, so asking for them ends the one that runs.
                    if (MeetingCapturePrefs.getState(context).isRecording) {
                        "$stopped $making".also { MeetingCaptureService.stop(context, makeNotes = true) }
                    } else {
                        making.also { MeetingNotesWorker.enqueue(context) }
                    }
                }
                else -> when {
                    MeetingCapturePrefs.getState(context).isRecording -> context.getString(R.string.plugin_voice_already_on, name)
                    !hasMicrophone(context) -> needsMic
                    else -> started.also {
                        val deviceClass = DeviceProfileStore.loadLastSelected(context)?.selectedClass?.name ?: "UNKNOWN"
                        MeetingCaptureService.start(context, timerDurationSec = MediaPrefs.MeetingCapture.lastTimerSec[context], deviceClass = deviceClass)
                    }
                }
            }
            PluginRoute.REMIND -> when (command) {
                is PluginCommand.Task -> addToRemindMe(context, command.task)
                else -> context.getString(R.string.plugin_voice_no_task)
            }
        }
    }

    /** Captions and the translator both listen all the time: [other] gives up the microphone, and [started] says so. */
    private fun afterStoppingOther(context: Context, other: PluginRoute, started: String): String {
        when {
            other == PluginRoute.CAPTIONS && LiveCaptionRelayService.isRunning() -> LiveCaptionRelayService.stop(context)
            other == PluginRoute.TRANSLATE && HandsFreeTranslatorService.isRunning() -> HandsFreeTranslatorService.stop(context)
            else -> return started
        }
        return context.getString(R.string.plugin_voice_stopped, context.getString(spokenName(other))) + " " + started
    }

    /** Remind Me's `[remind]` payload: a Clock alarm or timer, a reminder (calendar or its own), or a to-do. */
    private fun addToRemindMe(context: Context, task: String): String =
        when (val outcome = RemindMeSpoken.run(context, task)) {
            is RemindMeSpoken.Outcome.AlarmSet -> context.getString(
                if (outcome.needsTap) R.string.plugin_voice_alarm_tap else R.string.plugin_voice_alarm_set,
                outcome.time,
            )
            is RemindMeSpoken.Outcome.TimerSet -> context.getString(
                if (outcome.needsTap) R.string.plugin_voice_timer_tap else R.string.plugin_voice_timer_set,
                outcome.minutes.coerceAtLeast(1),
            )
            is RemindMeSpoken.Outcome.ReminderSet -> context.getString(
                if (outcome.inCalendar) R.string.plugin_voice_reminder_calendar else R.string.plugin_voice_reminder_at,
                outcome.title,
                RemindMeSpoken.timeText(context, outcome.atMs),
            )
            is RemindMeSpoken.Outcome.TaskAdded -> context.getString(R.string.plugin_voice_task_added, outcome.title)
            RemindMeSpoken.Outcome.NothingToDo -> context.getString(R.string.plugin_voice_no_task)
        }

    /**
     *  What Walking Aid needs before it starts, checked without prompts. Ride notification access and live
     *  video's Wi-Fi permission are optional (photos work without it): not checked. */
    private fun walkingAidReady(context: Context): Boolean {
        if (!hasBluetooth(context) || !hasNotificationPermission(context)) return false
        if (DeviceProfileStore.isMetaSelected(context)) {
            val manager = MetaRaybanManager.getInstance(context)
            if (MetaDatPermissions.missing(context).isNotEmpty() || !manager.isCameraReady() || !manager.cameraPermissionGranted.value) {
                return false
            }
        }
        return true
    }

    private fun hasMicrophone(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @StringRes
    private fun spokenName(route: PluginRoute): Int = when (route) {
        PluginRoute.WALK -> R.string.plugin_voice_name_walk
        PluginRoute.CAPTIONS -> R.string.plugin_voice_name_captions
        PluginRoute.TRANSLATE -> R.string.plugin_voice_name_translate
        PluginRoute.NOTES -> R.string.plugin_voice_name_notes
        PluginRoute.REMIND -> R.string.plugin_voice_name_errand
    }
}
