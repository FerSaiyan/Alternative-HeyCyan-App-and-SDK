package com.fersaiyan.cyanbridge.shared.plugins

import kotlin.test.Test
import kotlin.test.assertEquals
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
        assertEquals("ja", PluginLanguages.choices("ja").first())
        assertTrue("pt" in PluginLanguages.choices("pt") && PluginLanguages.choices("pt").size == 25)
    }
}
