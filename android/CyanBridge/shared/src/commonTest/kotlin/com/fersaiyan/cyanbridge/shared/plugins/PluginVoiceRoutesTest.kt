package com.fersaiyan.cyanbridge.shared.plugins

import com.fersaiyan.cyanbridge.shared.assistant.PluginCommand
import com.fersaiyan.cyanbridge.shared.assistant.SpokenDecisionInstructions
import com.fersaiyan.cyanbridge.shared.assistant.SpokenRoute
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginVoiceRoutesTest {
    @Test
    fun noPluginLeavesTheRoutesAsTheyAre() {
        assertEquals(
            SpokenDecisionInstructions.ROUTES_NO_PHONE,
            PluginVoiceRoutes.decisionRoutes(SpokenDecisionInstructions.ROUTES_NO_PHONE, emptySet()),
        )
    }

    @Test
    fun pluginRulesGoBeforeIgnoreAndExamplesBeforeLive() {
        val routes = PluginVoiceRoutes.decisionRoutes(
            SpokenDecisionInstructions.ROUTES_NO_PHONE,
            setOf(PluginVoiceRoute.TRANSLATE, PluginVoiceRoute.CAPTIONS),
        )
        val captions = routes.indexOf("[captions] start or stop:")
        val translate = routes.indexOf("[translate] start or stop:")
        assertTrue(captions in 0 until translate, "plugin order is the enum order")
        assertTrue(translate < routes.indexOf("[ignore] alone:"))
        assertTrue(routes.indexOf("\"Turn on captions.\" -> [captions] start\n") < routes.indexOf("\"Can you start Gemini Live?\""))
        // One stop example: the first plugin that has one.
        assertTrue("\"Stop the captions.\" -> [captions] stop\n" in routes)
        assertFalse("\"Stop translating.\"" in routes)
    }

    @Test
    fun remindMeTakesAlarmsAndTimersAwayFromTheNoPhoneAnswer() {
        val routes = PluginVoiceRoutes.decisionRoutes(SpokenDecisionInstructions.ROUTES_NO_PHONE, setOf(PluginVoiceRoute.REMIND))
        assertTrue("[remind] then the task" in routes)
        assertFalse("set a timer or alarm" in routes)
        assertTrue("\"Mom, can you hand me my jacket?\" -> [ignore]\n" in routes)
    }

    @Test
    fun runningLineNamesOnlyRunningPluginsWithAName() {
        assertNull(PluginVoiceRoutes.runningInstruction(emptyList()))
        assertNull(PluginVoiceRoutes.runningInstruction(listOf(PluginVoiceRoute.REMIND)))
        assertEquals(
            "Running now: Walking Aid, translation.",
            PluginVoiceRoutes.runningInstruction(listOf(PluginVoiceRoute.TRANSLATE, PluginVoiceRoute.WALK)),
        )
    }

    @Test
    fun transcriptNoteListsOfferedPlugins() {
        assertNull(PluginVoiceRoutes.transcriptNote(emptySet()))
        val note = PluginVoiceRoutes.transcriptNote(setOf(PluginVoiceRoute.NOTES), running = listOf(PluginVoiceRoute.NOTES))!!
        assertTrue("[notes] start, stop or summary" in note)
        assertTrue(note.endsWith("Running now: meeting notes."))
    }

    @Test
    fun walkingAidNeedsACameraThePluginsCanUse() {
        assertTrue(NativePluginSupport.supported(DeviceClass.HEY_CYAN, NativePluginIds.WALKING_AID))
        assertTrue(NativePluginSupport.supported(null, NativePluginIds.WALKING_AID))
        assertFalse(NativePluginSupport.supported(DeviceClass.MEMOMIND, NativePluginIds.WALKING_AID))
        assertTrue(NativePluginSupport.supported(DeviceClass.MEMOMIND, NativePluginIds.LIVE_CAPTION_RELAY))
        val offered = PluginVoiceRoutes.offered(enabled = { it != NativePluginIds.ERRAND_BRAIN }, selectedClass = DeviceClass.EYEVUE)
        assertFalse(PluginVoiceRoute.WALK in offered)
        assertFalse(PluginVoiceRoute.REMIND in offered)
        assertTrue(PluginVoiceRoute.CAPTIONS in offered)
    }

    private class FakeHost(
        val enabled: Set<String> = PluginVoiceRoutes.TAGGED_PLUGIN_IDS,
        val running: Set<PluginVoiceRoute> = emptySet(),
        val microphone: Boolean = true,
        val walkReady: Boolean = true,
        val starts: Boolean = true,
    ) : PluginVoiceHost {
        val actions = mutableListOf<String>()
        override fun isEnabled(pluginId: String) = pluginId in enabled
        override fun isSupported(pluginId: String) = true
        override fun isRunning(route: PluginVoiceRoute) = route in running
        override fun hasMicrophone() = microphone
        override fun walkingAidReady() = walkReady
        override suspend fun start(route: PluginVoiceRoute): Boolean = starts.also { actions += "start ${route.name}" }
        override suspend fun stop(route: PluginVoiceRoute) { actions += "stop ${route.name}" }
        override fun summarizeNotes() { actions += "summary" }
        override fun remind(task: String): RemindMeOutcome = RemindMeOutcome.TaskAdded(task).also { actions += "remind $task" }
    }

    @Test
    fun commandsStartStopAndExplainWhyNot() = runTest {
        val host = FakeHost()
        assertEquals(PluginVoiceReply.Started(PluginVoiceRoute.CAPTIONS), PluginVoiceCommands.run(SpokenRoute.CAPTIONS, PluginCommand.Start, host))
        assertEquals(PluginVoiceReply.Stopped(PluginVoiceRoute.TRANSLATE), PluginVoiceCommands.run(SpokenRoute.TRANSLATE, PluginCommand.Stop, host))
        assertEquals(PluginVoiceReply.NotesSummary(PluginVoiceRoute.NOTES), PluginVoiceCommands.run(SpokenRoute.NOTES, PluginCommand.Summary, host))
        assertEquals(
            PluginVoiceReply.Remind(PluginVoiceRoute.REMIND, RemindMeOutcome.TaskAdded("Buy milk")),
            PluginVoiceCommands.run(SpokenRoute.REMIND, PluginCommand.Task("Buy milk"), host),
        )
        assertEquals(listOf("start CAPTIONS", "stop TRANSLATE", "summary", "remind Buy milk"), host.actions)

        assertNull(PluginVoiceCommands.run(SpokenRoute.ANSWER, PluginCommand.Start, host))
        assertEquals(PluginVoiceReply.NoTask(PluginVoiceRoute.REMIND), PluginVoiceCommands.run(SpokenRoute.REMIND, null, host))
        assertEquals(
            PluginVoiceReply.TurnOnFirst(PluginVoiceRoute.WALK),
            PluginVoiceCommands.run(SpokenRoute.WALK, PluginCommand.Start, FakeHost(enabled = emptySet())),
        )
        assertEquals(
            PluginVoiceReply.AlreadyOn(PluginVoiceRoute.CAPTIONS),
            PluginVoiceCommands.run(SpokenRoute.CAPTIONS, PluginCommand.Start, FakeHost(running = setOf(PluginVoiceRoute.CAPTIONS))),
        )
        assertEquals(
            PluginVoiceReply.NeedsMicrophone(PluginVoiceRoute.TRANSLATE),
            PluginVoiceCommands.run(SpokenRoute.TRANSLATE, PluginCommand.Start, FakeHost(microphone = false)),
        )
        assertEquals(
            PluginVoiceReply.FinishSetup(PluginVoiceRoute.WALK),
            PluginVoiceCommands.run(SpokenRoute.WALK, PluginCommand.Start, FakeHost(walkReady = false)),
        )
        assertEquals(
            PluginVoiceReply.Failed(PluginVoiceRoute.CAPTIONS),
            PluginVoiceCommands.run(SpokenRoute.CAPTIONS, PluginCommand.Start, FakeHost(starts = false)),
        )
    }

    @Test
    fun aRunningPluginStopsByVoiceEvenWhenSwitchedOffInPlugins() = runTest {
        val host = FakeHost(enabled = emptySet(), running = setOf(PluginVoiceRoute.WALK))
        assertEquals(PluginVoiceReply.Stopped(PluginVoiceRoute.WALK), PluginVoiceCommands.run(SpokenRoute.WALK, PluginCommand.Stop, host))
        assertEquals(listOf("stop WALK"), host.actions)
        // Starting it again still needs the Plugins switch.
        assertEquals(PluginVoiceReply.TurnOnFirst(PluginVoiceRoute.WALK), PluginVoiceCommands.run(SpokenRoute.WALK, PluginCommand.Start, host))
    }
}
