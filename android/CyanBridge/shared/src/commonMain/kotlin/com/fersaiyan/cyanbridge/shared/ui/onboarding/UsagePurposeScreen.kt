package com.fersaiyan.cyanbridge.shared.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.accessibility.UsagePurpose
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.ui.accessible.AccessibleScreen
import com.fersaiyan.cyanbridge.shared.ui.accessible.BigButton
import com.fersaiyan.cyanbridge.shared.ui.accessible.OptionCard
import org.jetbrains.compose.resources.stringResource

/**
 * First setup screen, for everyone: "How will you use CyanBridge?". It is built like accessible
 * mode itself (large text, one column, the whole card is the radio button) because the person
 * answering may be blind. Blind and low vision turn accessible mode on; the answer stays on the
 * device and can be changed in Settings. Nothing is chosen for the user: under a screen reader
 * [initialSelection] starts on "blind", and they still confirm it. Titles only: long texts are slow
 * with TalkBack and VoiceOver; the explanations live in accessible mode's Help.
 */
@Composable
fun UsagePurposeScreen(
    initialSelection: UsagePurpose?,
    screenReaderDetected: Boolean,
    onConfirm: (UsagePurpose) -> Unit,
) {
    var selection by rememberSaveable { mutableStateOf(initialSelection) }
    AccessibleScreen(title = stringResource(Res.string.a11y_purpose_title), onBack = null) {
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PurposeOption(UsagePurpose.BLIND, selection, Res.string.a11y_purpose_blind) { selection = it }
            PurposeOption(UsagePurpose.LOW_VISION, selection, Res.string.a11y_purpose_low_vision) { selection = it }
            PurposeOption(UsagePurpose.STANDARD, selection, Res.string.a11y_purpose_standard) { selection = it }
            PurposeOption(UsagePurpose.NOT_SAID, selection, Res.string.a11y_purpose_not_said) { selection = it }
        }
        BigButton(
            label = stringResource(Res.string.onboarding_continue),
            onClick = { selection?.let(onConfirm) },
            enabled = selection != null,
            testTag = "usage_purpose_continue",
        )
    }
}

@Composable
private fun PurposeOption(
    purpose: UsagePurpose,
    selection: UsagePurpose?,
    title: org.jetbrains.compose.resources.StringResource,
    onSelect: (UsagePurpose) -> Unit,
) = OptionCard(
    title = stringResource(title),
    body = null,
    selected = selection == purpose,
    onClick = { onSelect(purpose) },
    testTag = "usage_purpose_${purpose.name.lowercase()}",
)
