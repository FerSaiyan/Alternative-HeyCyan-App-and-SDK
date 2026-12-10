package com.fersaiyan.cyanbridge.shared.plugins

import com.fersaiyan.cyanbridge.shared.assistant.PluginCommand
import com.fersaiyan.cyanbridge.shared.assistant.SpokenRoute
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles

/**
 * A native plugin the spoken-question decision can start and stop by voice (Android: ImageQuestionDefaults.PluginRoute
 * and PluginVoiceCommands, kept in sync by hand; the texts are scored on the host with
 * tools/benchmarks/eval_spoken_route_tags.py). Its rule goes before the `[ignore]` rule and its example before the Live
 * examples, only while the plugin is on in Plugins ([PluginVoiceRoutes.offered]).
 */
enum class PluginVoiceRoute(
    val route: SpokenRoute,
    val pluginId: String,
    val rule: String,
    val example: String,
    val stopExample: String?,
    /** Named in the user turn while the plugin runs ([PluginVoiceRoutes.runningInstruction]); null: never named. */
    val runningName: String?,
) {
    WALK(
        SpokenRoute.WALK,
        NativePluginIds.WALKING_AID,
        "[walk] start or stop: Walking Aid, which describes the way ahead and warns of obstacles while they walk.\n",
        "\"Help me walk to the bus stop.\" -> [walk] start\n",
        "\"Stop the walking aid.\" -> [walk] stop\n",
        "Walking Aid",
    ),
    CAPTIONS(
        SpokenRoute.CAPTIONS,
        NativePluginIds.LIVE_CAPTION_RELAY,
        "[captions] start or stop: live captions of what people around them say.\n",
        "\"Turn on captions.\" -> [captions] start\n",
        "\"Stop the captions.\" -> [captions] stop\n",
        "live captions",
    ),
    TRANSLATE(
        SpokenRoute.TRANSLATE,
        NativePluginIds.HANDS_FREE_TRANSLATOR,
        "[translate] start or stop: keep translating what people around them say (one phrase to translate is [answer]).\n",
        "\"Translate what she's saying.\" -> [translate] start\n",
        "\"Stop translating.\" -> [translate] stop\n",
        "translation",
    ),
    NOTES(
        SpokenRoute.NOTES,
        NativePluginIds.MEETING_SPARK_NOTES,
        "[notes] start, stop or summary: record a meeting or class and make notes of it.\n",
        "\"Take notes of this meeting.\" -> [notes] start\n",
        "\"Stop the meeting notes.\" -> [notes] stop\n",
        "meeting notes",
    ),
    REMIND(
        SpokenRoute.REMIND,
        NativePluginIds.ERRAND_BRAIN,
        "[remind] then the task in a few English words with its time as today, tomorrow or a weekday plus the time " +
            "with AM or PM, or in N minutes/hours: alarms, timers, reminders and to-dos (wake me up, set an alarm or " +
            "timer, remind me to, add to my list).\n",
        "\"Wake me up at six tomorrow.\" -> [remind] Alarm tomorrow 6 AM.\n" +
            "\"Remind me in an hour to call Ana.\" -> [remind] Call Ana in 1 hour.\n",
        null,
        null,
    ),
}

object PluginVoiceRoutes {
    /** The plugin ids that have a voice tag (a change to one of them changes the decision turn). */
    val TAGGED_PLUGIN_IDS: Set<String> = PluginVoiceRoute.entries.map { it.pluginId }.toSet()

    fun of(route: SpokenRoute): PluginVoiceRoute? = PluginVoiceRoute.entries.firstOrNull { it.route == route }

    fun ofPlugin(pluginId: String): PluginVoiceRoute? = PluginVoiceRoute.entries.firstOrNull { it.pluginId == pluginId }

    /** The routes offered now: the plugin is on in Plugins ([enabled]) and the selected glasses support it. */
    fun offered(enabled: (String) -> Boolean, selectedClass: DeviceClass?): Set<PluginVoiceRoute> =
        PluginVoiceRoute.entries.filterTo(LinkedHashSet()) { enabled(it.pluginId) && NativePluginSupport.supported(selectedClass, it.pluginId) }

    private const val IGNORE_RULE_START = "[ignore] alone:"
    // While Remind Me is on it owns alarms and timers: [phone] (and the no-phone answer) no longer list them, and one
    // more talk-to-others example keeps such speech on [ignore] (it drifted to the reminder tag on the host).
    private const val PHONE_TASKS_WITH_ALARMS = "call, send a message, set a timer or alarm, turn something on or off, navigate)"
    private const val PHONE_TASKS_WITHOUT_ALARMS = "call, send a message, turn something on or off, navigate)"
    private const val NO_PHONE_TASKS_WITH_ALARMS = "call, send a message, set a timer or alarm)"
    private const val NO_PHONE_TASKS_WITHOUT_ALARMS = "call, send a message)"
    private const val LAST_TALK_TO_OTHERS_EXAMPLE = "\"Pedro, pass me the salt.\" -> [ignore]\n"
    private const val EXTRA_IGNORE_EXAMPLE = "\"Mom, can you hand me my jacket?\" -> [ignore]\n"
    private const val LIVE_EXAMPLE_START = "\"Can you start Gemini Live?\" -> [live]\n"

    /**
     * [base] (SpokenDecisionInstructions.ROUTES or ROUTES_NO_PHONE) with the rule and example of each plugin in
     * [plugins] (in [PluginVoiceRoute] order, so one setup always gives the same text and the same prefill-cache key),
     * and one "stop" example for the first plugin that has one (Android: ImageQuestionDefaults.spokenDecisionRoutes).
     */
    fun decisionRoutes(base: String, plugins: Set<PluginVoiceRoute>): String {
        val on = PluginVoiceRoute.entries.filter { it in plugins }
        if (on.isEmpty()) return base
        check(IGNORE_RULE_START in base && LIVE_EXAMPLE_START in base)
        val examples = on.joinToString("") { it.example } + on.firstNotNullOfOrNull { it.stopExample }.orEmpty()
        val routes = base
            .replace(IGNORE_RULE_START, on.joinToString("") { it.rule } + IGNORE_RULE_START)
            .replace(LIVE_EXAMPLE_START, examples + LIVE_EXAMPLE_START)
        if (PluginVoiceRoute.REMIND !in plugins) return routes
        check(LAST_TALK_TO_OTHERS_EXAMPLE in routes)
        return routes
            .replace(PHONE_TASKS_WITH_ALARMS, PHONE_TASKS_WITHOUT_ALARMS)
            .replace(NO_PHONE_TASKS_WITH_ALARMS, NO_PHONE_TASKS_WITHOUT_ALARMS)
            .replace(LAST_TALK_TO_OTHERS_EXAMPLE, LAST_TALK_TO_OTHERS_EXAMPLE + EXTRA_IGNORE_EXAMPLE)
    }

    /**
     * The user-turn line naming the plugins running now (after the clock), or null when none is (Android:
     * ImageQuestionDefaults.runningPluginsInstruction). Without it Gemma 4 E2B almost never routed a "stop" to its plugin.
     */
    fun runningInstruction(running: Collection<PluginVoiceRoute>): String? =
        PluginVoiceRoute.entries.filter { it in running }.mapNotNull { it.runningName }.takeIf { it.isNotEmpty() }
            ?.joinToString(", ", prefix = "Running now: ", postfix = ".")

    /**
     * The plugin part of a TRANSCRIPT question's routing note (SpokenDecisionInstructions.transcriptRoutes): the same
     * rules, replied as a tag line and nothing else; null when no plugin is offered.
     */
    fun transcriptNote(plugins: Set<PluginVoiceRoute>, running: Collection<PluginVoiceRoute> = emptyList()): String? {
        val on = PluginVoiceRoute.entries.filter { it in plugins }
        if (on.isEmpty()) return null
        return buildString {
            append("\nIf they ask for one of these, reply with its tag line and nothing else:\n")
            on.forEach { append(it.rule) }
            on.forEach { append(it.example) }
            runningInstruction(running.filter { it in plugins })?.let { append(it) }
        }.trimEnd()
    }
}

/** Which native plugins the selected glasses can run (Android: CommunityPluginsDestination.nativePluginSupported). */
object NativePluginSupport {
    /** Glasses classes with a camera the camera plugins (Walking Aid) can use; the Plugins cards and voice tags agree. */
    fun hasPluginCamera(selectedClass: DeviceClass?): Boolean =
        selectedClass in setOf(DeviceClass.HEY_CYAN, DeviceClass.META_RAYBAN, DeviceClass.UNKNOWN)

    /** Whether [pluginId] can run with [selectedClass] (null: nothing selected yet, treated as unknown glasses). */
    fun supported(selectedClass: DeviceClass?, pluginId: String): Boolean {
        val glasses = selectedClass ?: DeviceClass.UNKNOWN
        if (pluginId == NativePluginIds.WALKING_AID && !hasPluginCamera(glasses)) return false
        return pluginId !in GlassesFamilyProfiles.forClass(glasses).unsupportedNativePlugins
    }
}

/**
 * What a plugin voice command does and what is said (Android: PluginVoiceCommands.run and act). The platform runs the
 * plugin ([PluginVoiceHost]); the reply is worded by the platform in the app language.
 */
sealed interface PluginVoiceReply {
    val route: PluginVoiceRoute

    data class Started(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class Stopped(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class AlreadyOn(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class TurnOnFirst(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class Unsupported(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class NeedsMicrophone(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class FinishSetup(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class Failed(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class NoTask(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class NotesSummary(override val route: PluginVoiceRoute) : PluginVoiceReply
    /** Remind Me's `[remind]` task was handled; [outcome] says what was stored. */
    data class Remind(override val route: PluginVoiceRoute, val outcome: RemindMeOutcome) : PluginVoiceReply
}

/** The platform side of [PluginVoiceCommands]. */
interface PluginVoiceHost {
    /** The plugin's switch in Plugins (its catalog flag). */
    fun isEnabled(pluginId: String): Boolean
    fun isSupported(pluginId: String): Boolean
    fun isRunning(route: PluginVoiceRoute): Boolean
    fun hasMicrophone(): Boolean

    /** Walking Aid: what its settings Start asks for is already granted (no prompt is possible by voice). */
    fun walkingAidReady(): Boolean

    /** Starts the plugin; false when it could not start. */
    suspend fun start(route: PluginVoiceRoute): Boolean
    suspend fun stop(route: PluginVoiceRoute)
    fun summarizeNotes()
    fun remind(task: String): RemindMeOutcome
}

object PluginVoiceCommands {
    /** Runs [command] for [route]'s plugin; null when [route] is not a plugin's. */
    suspend fun run(route: SpokenRoute, command: PluginCommand?, host: PluginVoiceHost): PluginVoiceReply? {
        val plugin = PluginVoiceRoutes.of(route) ?: return null
        // A running plugin always stops by voice, even one switched off in Plugins or not supported any more.
        val stopsRunning = command == PluginCommand.Stop && host.isRunning(plugin)
        return when {
            !stopsRunning && !host.isEnabled(plugin.pluginId) -> PluginVoiceReply.TurnOnFirst(plugin)
            !stopsRunning && !host.isSupported(plugin.pluginId) -> PluginVoiceReply.Unsupported(plugin)
            command == null -> PluginVoiceReply.NoTask(plugin)
            else -> try {
                act(plugin, command, host)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                PluginVoiceReply.Failed(plugin)
            }
        }
    }

    private suspend fun act(plugin: PluginVoiceRoute, command: PluginCommand, host: PluginVoiceHost): PluginVoiceReply =
        when (plugin) {
            PluginVoiceRoute.REMIND -> when (command) {
                is PluginCommand.Task -> PluginVoiceReply.Remind(plugin, host.remind(command.task))
                else -> PluginVoiceReply.NoTask(plugin)
            }
            else -> when {
                command == PluginCommand.Stop -> PluginVoiceReply.Stopped(plugin).also { host.stop(plugin) }
                command == PluginCommand.Summary && plugin == PluginVoiceRoute.NOTES ->
                    PluginVoiceReply.NotesSummary(plugin).also { host.summarizeNotes() }
                host.isRunning(plugin) -> PluginVoiceReply.AlreadyOn(plugin)
                plugin == PluginVoiceRoute.WALK && !host.walkingAidReady() -> PluginVoiceReply.FinishSetup(plugin)
                plugin != PluginVoiceRoute.WALK && !host.hasMicrophone() -> PluginVoiceReply.NeedsMicrophone(plugin)
                host.start(plugin) -> PluginVoiceReply.Started(plugin)
                else -> PluginVoiceReply.Failed(plugin)
            }
        }
}

/** Live plugin sessions (Walking Aid, captions, translator) stop by themselves after this, unless kept running. */
object PluginSessionLimits {
    /** Android PluginSessions.DEFAULT_LIMIT_MINUTES. */
    const val DEFAULT_LIMIT_MINUTES = 15
    const val LIMIT_MS = DEFAULT_LIMIT_MINUTES * 60_000L
}
