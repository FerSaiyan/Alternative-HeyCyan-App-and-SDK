package com.fersaiyan.cyanbridge.ai.vision

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpokenQuestionInstructionTest {
    @Test fun `describes the recording, follows the spoken language and forbids echoing it`() {
        val text = ImageQuestionDefaults.spokenQuestionInstruction("pt-BR")
        assertTrue(text.startsWith("You are the voice assistant in the user's smart glasses."))
        assertTrue("in the language they spoke (if unsure, in Portuguese)" in text)
        assertTrue("Never repeat their words." in text)
        assertFalse("attached audio" in text)
    }

    @Test fun `the decide-once turn may write the question down`() {
        assertFalse("Never repeat" in ImageQuestionDefaults.spokenQuestionInstruction("en", allowQuestionEcho = true))
    }

    @Test fun `without the Local Agent the route list has no phone route and answers phone requests`() {
        val phone = ImageQuestionDefaults.spokenDecisionRoutes(phoneTasks = true)
        val none = ImageQuestionDefaults.spokenDecisionRoutes(phoneTasks = false)
        assertTrue("[phone] then the task" in phone)
        assertFalse("[phone]" in none)
        for (tag in listOf("[camera]", "[search]", "[live]", "[ignore]", "[answer]")) assertTrue(tag, tag in none)
        assertTrue("say in one short sentence that you can't control their phone" in none)
        assertTrue("-> [answer] Sorry, I can't control your phone." in none)
        // Nothing can set an alarm or reminder there: the model points to Remind Me instead of claiming it did.
        assertTrue(ImageQuestionDefaults.REMIND_ME_OFF_NOTE in none)
        assertFalse(ImageQuestionDefaults.REMIND_ME_OFF_NOTE in phone)
        assertTrue("set a timer, alarm or reminder" in phone)
    }

    @Test fun `plugin tags join the route list only while their plugin is on, in a fixed order`() {
        val base = ImageQuestionDefaults.spokenDecisionRoutes(phoneTasks = true)
        assertTrue(ImageQuestionDefaults.spokenDecisionRoutes(phoneTasks = true, plugins = emptySet()) == base)
        for (tag in listOf("[walk]", "[captions]", "[translate]", "[notes]", "[remind]")) assertFalse(tag, tag in base)

        val all = ImageQuestionDefaults.PluginRoute.entries.toSet()
        val withAll = ImageQuestionDefaults.spokenDecisionRoutes(phoneTasks = true, plugins = all)
        // Rules before [ignore], examples before the Live examples, one stop example (the first plugin's).
        assertTrue(withAll.indexOf("[remind] then the task") < withAll.indexOf("[ignore] alone:"))
        assertTrue(withAll.indexOf("-> [walk] start") < withAll.indexOf("\"Can you start Gemini Live?\""))
        assertTrue("\"Stop the walking aid.\" -> [walk] stop" in withAll)
        assertFalse("-> [captions] stop" in withAll)
        // Same set, same text: one prefill-cache key per setup.
        val reversed = ImageQuestionDefaults.spokenDecisionRoutes(phoneTasks = true, plugins = all.reversed().toCollection(LinkedHashSet()))
        assertTrue(reversed == withAll)

        val captionsOnly = ImageQuestionDefaults.spokenDecisionRoutes(phoneTasks = false, plugins = setOf(ImageQuestionDefaults.PluginRoute.CAPTIONS))
        assertTrue("[captions] start or stop" in captionsOnly && "\"Stop the captions.\" -> [captions] stop" in captionsOnly)
        assertFalse("[walk]" in captionsOnly || "[phone]" in captionsOnly)
    }

    @Test fun `with Remind Me on it owns alarms and timers, and talk-to-others gets one more ignore example`() {
        val remind = setOf(ImageQuestionDefaults.PluginRoute.REMIND)
        val withPhone = ImageQuestionDefaults.spokenDecisionRoutes(true, remind)
        assertTrue("\"Wake me up at six tomorrow.\" -> [remind] Alarm tomorrow 6 AM." in withPhone)
        assertFalse("set a timer" in withPhone)
        assertTrue("\"Mom, can you hand me my jacket?\" -> [ignore]" in withPhone)
        val noPhone = ImageQuestionDefaults.spokenDecisionRoutes(false, ImageQuestionDefaults.PluginRoute.entries.toSet())
        assertFalse("[phone]" in noPhone)
        assertFalse("set a timer" in noPhone || "Remind Me in Plugins" in noPhone)
        // Without Remind Me, [phone] keeps alarms and reminders.
        assertTrue("set a timer, alarm or reminder" in ImageQuestionDefaults.spokenDecisionRoutes(true, setOf(ImageQuestionDefaults.PluginRoute.WALK)))
    }

    @Test fun `the running line names running plugins in a fixed order and never errands`() {
        assertTrue(ImageQuestionDefaults.runningPluginsInstruction(emptySet()) == null)
        assertTrue(ImageQuestionDefaults.runningPluginsInstruction(setOf(ImageQuestionDefaults.PluginRoute.REMIND)) == null)
        val line = ImageQuestionDefaults.runningPluginsInstruction(
            listOf(ImageQuestionDefaults.PluginRoute.TRANSLATE, ImageQuestionDefaults.PluginRoute.WALK),
        )
        assertTrue(line, line == "Running now: Walking Aid, translation.")
    }
}
