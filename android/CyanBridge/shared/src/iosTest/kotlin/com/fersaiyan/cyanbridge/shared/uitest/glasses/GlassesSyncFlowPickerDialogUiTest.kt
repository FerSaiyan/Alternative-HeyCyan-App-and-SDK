package com.fersaiyan.cyanbridge.shared.uitest.glasses

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSyncFlow
import com.fersaiyan.cyanbridge.shared.ui.glasses.GlassesSyncFlowPickerDialog
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of app/src/androidTest/.../ui/glasses/GlassesSyncFlowPickerDialogTest.kt. */
@OptIn(ExperimentalTestApi::class)
class GlassesSyncFlowPickerDialogUiTest {
    @Test
    fun routesTheSelectedFlowWithoutOwningTransferWork() = runComposeUiTest {
        var selected: GlassesSyncFlow? = null

        setContent {
            IosUiTestTheme {
                GlassesSyncFlowPickerDialog(
                    onDismissRequest = {},
                    onFlowSelected = { selected = it },
                )
            }
        }

        onNodeWithTag("sync_flow_CUSTOM").performClick()

        runOnIdle {
            assertEquals(GlassesSyncFlow.CUSTOM, selected)
        }
    }
}
