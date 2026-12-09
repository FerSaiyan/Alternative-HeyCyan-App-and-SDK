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
 * answering may be blind. Two answers, because there are two outcomes (owner 2026-12-08): "I'm blind
 * or have low vision" turns accessible mode on, "I see well" keeps the standard app. The first is
 * stored as [UsagePurpose.BLIND] when a screen reader is running, else [UsagePurpose.LOW_VISION]
 * (which also starts with high contrast). Nothing is chosen for the user: under a screen reader
 * [initialSelection] starts on the first answer, and they still confirm it. Titles only: long texts
 * are slow with TalkBack and VoiceOver; the explanations live in accessible mode's Help.
 */
@Composable
fun UsagePurposeScreen(
    initialSelection: UsagePurpose?,
    screenReaderDetected: Boolean,
    onConfirm: (UsagePurpose) -> Unit,
) {
    // true: blind or low vision; false: sees well (also a stored NOT_SAID from before 2.6.1); null: not answered.
    var needsAssistance by rememberSaveable { mutableStateOf(initialSelection?.needsVisionAssistance) }
    AccessibleScreen(title = stringResource(Res.string.a11y_purpose_title), onBack = null) {
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PurposeOption(true, needsAssistance, Res.string.a11y_purpose_vision, "usage_purpose_vision") { needsAssistance = it }
            PurposeOption(false, needsAssistance, Res.string.a11y_purpose_standard, "usage_purpose_standard") { needsAssistance = it }
        }
        BigButton(
            label = stringResource(Res.string.onboarding_continue),
            onClick = { needsAssistance?.let { onConfirm(purposeFor(it, screenReaderDetected)) } },
            enabled = needsAssistance != null,
            testTag = "usage_purpose_continue",
        )
    }
}

/** The stored answer: a screen reader means blind; without one, low vision (high contrast). */
fun purposeFor(needsAssistance: Boolean, screenReaderDetected: Boolean): UsagePurpose = when {
    !needsAssistance -> UsagePurpose.STANDARD
    screenReaderDetected -> UsagePurpose.BLIND
    else -> UsagePurpose.LOW_VISION
}

@Composable
private fun PurposeOption(
    value: Boolean,
    selection: Boolean?,
    title: org.jetbrains.compose.resources.StringResource,
    testTag: String,
    onSelect: (Boolean) -> Unit,
) = OptionCard(
    title = stringResource(title),
    body = null,
    selected = selection == value,
    onClick = { onSelect(value) },
    testTag = testTag,
)
