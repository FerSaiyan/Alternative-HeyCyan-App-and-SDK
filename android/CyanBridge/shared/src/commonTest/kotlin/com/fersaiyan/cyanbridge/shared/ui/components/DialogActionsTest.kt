package com.fersaiyan.cyanbridge.shared.ui.components

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DialogActionsTest {
    private fun actions(vararg labels: String) = labels.map { DialogActionSpec(it, DialogActionRole.PRIMARY) {} }

    @Test
    fun aLargeFontStacksWhatFitsSideBySideOtherwise() {
        val offer = actions("Yes", "Remind me later")
        assertTrue(dialogActionsFitInRow(offer))
        assertTrue(dialogActionsFitInRow(offer, fontScale = 1.3f))
        assertFalse(dialogActionsFitInRow(offer, fontScale = 2f))
        assertTrue(dialogActionsFitInRow(actions("OK", "Cancel"), fontScale = 2f))
        assertFalse(dialogActionsFitInRow(actions("A", "B", "C")))
    }
}
