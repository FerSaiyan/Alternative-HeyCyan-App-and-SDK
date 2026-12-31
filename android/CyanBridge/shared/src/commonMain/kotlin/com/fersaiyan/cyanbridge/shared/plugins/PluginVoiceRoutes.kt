package com.fersaiyan.cyanbridge.shared.plugins

import com.fersaiyan.cyanbridge.shared.assistant.PluginCommand
import com.fersaiyan.cyanbridge.shared.assistant.SpokenDecisionInstructions
import com.fersaiyan.cyanbridge.shared.assistant.SpokenDecisionParser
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

/** Captions and the translator both listen all the time: only one of them can have the microphone. */
val PluginVoiceRoute.sharesMicrophoneWith: PluginVoiceRoute?
    get() = when (this) {
        PluginVoiceRoute.CAPTIONS -> PluginVoiceRoute.TRANSLATE
        PluginVoiceRoute.TRANSLATE -> PluginVoiceRoute.CAPTIONS
        else -> null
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
    private const val PHONE_TASKS_WITH_ALARMS = "call, send a message, set a timer, alarm or reminder, turn something on or off, navigate)"
    private const val PHONE_TASKS_WITHOUT_ALARMS = "call, send a message, turn something on or off, navigate)"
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
            .replace(" ${SpokenDecisionInstructions.REMIND_ME_OFF_NOTE}", "")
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
     * rules, replied as a tag line and nothing else, and while Remind Me is off
     * [SpokenDecisionInstructions.REMIND_ME_OFF_NOTE] (so the model never claims an alarm or reminder it cannot set).
     */
    fun transcriptNote(plugins: Set<PluginVoiceRoute>, running: Collection<PluginVoiceRoute> = emptyList()): String {
        val on = PluginVoiceRoute.entries.filter { it in plugins }
        return buildString {
            if (on.isNotEmpty()) {
                append("\nIf they ask for one of these, reply with its tag line and nothing else:\n")
                on.forEach { append(it.rule) }
                on.forEach { append(it.example) }
                runningInstruction(running.filter { it in plugins })?.let { append(it).append('\n') }
            }
            if (PluginVoiceRoute.REMIND !in plugins) append('\n').append(SpokenDecisionInstructions.REMIND_ME_OFF_NOTE)
        }.trimEnd()
    }

    /**
     * The system note of a typed chat (Chats tab): the offered plugins' tags, which the app runs like a spoken
     * question's (the reply shown is the plugin's real outcome), and [SpokenDecisionInstructions.REMIND_ME_OFF_NOTE]
     * while Remind Me is off. No running line, so the text changes only when Plugins does (a local model keeps the
     * chat's prefill). About 25 tokens with no plugin on.
     */
    fun chatNote(plugins: Set<PluginVoiceRoute>): String = transcriptNote(plugins).trimStart()

    /**
     * The plugin route and command of a typed chat's [reply] when it starts with a plugin's tag ([chatNote]), else null
     * (an ordinary answer, shown as written). A tag of a plugin that is off is returned too: running it says to turn
     * the plugin on, which is better than showing the tag.
     */
    fun chatCommand(reply: String): Pair<SpokenRoute, PluginCommand?>? {
        val route = SpokenDecisionParser.routeOf(reply.trimStart())?.takeIf { it.isPlugin } ?: return null
        val decision = SpokenDecisionParser.parse(reply.trimStart())
        if (decision.route != route) return null
        return route to PluginCommand.of(route, decision.payload)
    }

    /**
     * While a chat reply streams: true while the text so far may still turn out to be a plugin tag line ([chatCommand]),
     * so the chat holds it back instead of showing "[remind] …".
     */
    fun mayBeChatCommand(prefix: String): Boolean {
        val start = prefix.trimStart()
        if (start.isEmpty()) return true
        if (!start.startsWith("[")) return false
        if (!SpokenDecisionParser.tagClosed(start)) return start.length <= MAX_TAG_PREFIX
        return SpokenDecisionParser.routeOf(start)?.isPlugin == true
    }

    private const val MAX_TAG_PREFIX = 16
}

/** Which native plugins the selected glasses can run (Android: CommunityPluginsDestination.nativePluginSupported). */
object NativePluginSupport {
    /** Glasses that send a picture to the app on request. */
    private val PHOTO_CLASSES = setOf(
        DeviceClass.HEY_CYAN, DeviceClass.EYEVUE, DeviceClass.TUNEBUDS, DeviceClass.MOYOUNG_W620, DeviceClass.MENTRA_LIVE,
        DeviceClass.META_RAYBAN, DeviceClass.UNKNOWN,
    )

    /** Glasses classes with a camera the camera plugins (Walking Aid) can use; the Plugins cards and voice tags agree. */
    fun hasPluginCamera(selectedClass: DeviceClass?): Boolean =
        selectedClass in setOf(
            DeviceClass.HEY_CYAN, DeviceClass.EYEVUE, DeviceClass.MOYOUNG_W620, DeviceClass.META_RAYBAN, DeviceClass.UNKNOWN,
        )

    /** Whether [pluginId] can run with [selectedClass] (null: nothing selected yet, treated as unknown glasses). */
    fun supported(selectedClass: DeviceClass?, pluginId: String): Boolean {
        val glasses = selectedClass ?: DeviceClass.UNKNOWN
        if (pluginId == NativePluginIds.WALKING_AID && !hasPluginCamera(glasses)) return false
        if (pluginId == NativePluginIds.VISUAL_DIARY && glasses !in PHOTO_CLASSES) return false
        return pluginId !in GlassesFamilyProfiles.forClass(glasses).unsupportedNativePlugins
    }
}

/**
 * What a plugin voice command does and what is said (Android: PluginVoiceCommands.run and act). The platform runs the
 * plugin ([PluginVoiceHost]); the reply is worded by the platform in the app language.
 */
sealed interface PluginVoiceReply {
    val route: PluginVoiceRoute

    /** [replaced]: the other listening plugin, which had the microphone and was stopped for this one. */
    data class Started(override val route: PluginVoiceRoute, val replaced: PluginVoiceRoute? = null) : PluginVoiceReply
    data class Stopped(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class AlreadyOn(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class TurnOnFirst(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class Unsupported(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class NeedsMicrophone(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class FinishSetup(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class Failed(override val route: PluginVoiceRoute) : PluginVoiceReply
    data class NoTask(override val route: PluginVoiceRoute) : PluginVoiceReply
    /** [stopped]: the meeting was still being recorded; it ended and its notes are made. */
    data class NotesSummary(override val route: PluginVoiceRoute, val stopped: Boolean = false) : PluginVoiceReply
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
                    // Notes are made of a finished recording, so asking for them ends the one that runs.
                    PluginVoiceReply.NotesSummary(plugin, stopped = host.isRunning(plugin)).also {
                        if (it.stopped) host.stop(plugin)
                        host.summarizeNotes()
                    }
                host.isRunning(plugin) -> PluginVoiceReply.AlreadyOn(plugin)
                plugin == PluginVoiceRoute.WALK && !host.walkingAidReady() -> PluginVoiceReply.FinishSetup(plugin)
                plugin != PluginVoiceRoute.WALK && !host.hasMicrophone() -> PluginVoiceReply.NeedsMicrophone(plugin)
                else -> {
                    val other = plugin.sharesMicrophoneWith?.takeIf(host::isRunning)?.also { host.stop(it) }
                    if (host.start(plugin)) PluginVoiceReply.Started(plugin, other) else PluginVoiceReply.Failed(plugin)
                }
            }
        }
}

/** Live plugin sessions (Walking Aid, captions, translator) stop by themselves after this, unless kept running. */
object PluginSessionLimits {
    /** Android PluginSessions.DEFAULT_LIMIT_MINUTES. */
    const val DEFAULT_LIMIT_MINUTES = 15
    const val LIMIT_MS = DEFAULT_LIMIT_MINUTES * 60_000L
}
