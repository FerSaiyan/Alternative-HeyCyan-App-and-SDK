package com.fersaiyan.cyanbridge.shared.plugins

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginLanguagesTest {
    @Test fun unsetTargetIsTheAppLanguage() {
        assertEquals("pt", PluginLanguages.yours("", appLanguageTag = "pt-BR"))
        assertEquals("en", PluginLanguages.yours("", appLanguageTag = ""))
    }

    @Test fun aSavedChoiceWins() {
        assertEquals("es", PluginLanguages.yours("es", appLanguageTag = "pt-BR"))
    }

    @Test fun anOlderChoiceOutsideParakeetStaysVisible() {
        assertEquals("ja", PluginLanguages.mainChoices("ja").last())
        assertEquals(PluginLanguages.MAIN, PluginLanguages.mainChoices("nl"))
    }

    @Test fun mainAndOthersCoverParakeetOnce() {
        assertEquals(PluginLanguages.OPTIONS.toSet(), (PluginLanguages.MAIN + PluginLanguages.OTHERS).toSet())
        assertTrue(PluginLanguages.MAIN.none { it in PluginLanguages.OTHERS })
    }

    @Test fun translationRepliesLoseTheModelsQuotes() {
        assertEquals("I'll test the exposure on Friday.", PluginTranslation.cleanReply("\"I'll test the exposure on Friday.\"\n"))
        assertEquals("Bom dia", PluginTranslation.cleanReply("Translation: \u201CBom dia\u201D"))
        assertEquals("He said \"hi\" and \"bye\"", PluginTranslation.cleanReply("He said \"hi\" and \"bye\""))
        assertNull(PluginTranslation.cleanReply("  \"\"  "))
    }
}
