package com.fersaiyan.cyanbridge.shared.ui.accessible

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import com.fersaiyan.cyanbridge.shared.assistant.AssistantAnswer
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutBook
import com.fersaiyan.cyanbridge.shared.assistant.spokenText
import com.fersaiyan.cyanbridge.shared.platform.SharedSettingsHooks
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAudioPairing
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardAction
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesMediaCounts
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.ui.SystemBackHandler
import com.fersaiyan.cyanbridge.shared.ui.glasses.audioPairingText
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** How the glasses are, read from the dashboard's English connection label. */
enum class GlassesLink { CONNECTED, CONNECTING, DISCONNECTED }

fun glassesLink(connectionLabel: String): GlassesLink {
    val label = connectionLabel.trim().trimEnd('.', '…').lowercase()
    return when {
        label == "connected" -> GlassesLink.CONNECTED
        label.startsWith("connecting") -> GlassesLink.CONNECTING
        else -> GlassesLink.DISCONNECTED
    }
}

/** Glasses paired before: the dashboard keeps their family after a disconnect. */
fun hasKnownGlasses(state: GlassesDashboardUiState): Boolean =
    state.deviceClassLabel.isNotBlank() && !state.deviceClassLabel.equals("Unknown", ignoreCase = true)

private enum class HomeRoute { HOME, ANSWERS, HELP, COMMANDS }

private const val AUDIO_CHECK_INTERVAL_MS = 3_000L

/**
 * Accessible mode's Glasses tab: the home screen with the few things people do every day, and two
 * sub-screens (all answers, how to use the glasses). [onSpeak] reads a text aloud through the
 * glasses; hosts without it leave it null and the screen reader reads the text instead.
 */
@Composable
fun AccessibleGlassesTab(
    state: GlassesDashboardUiState,
    answers: List<AssistantAnswer>,
    onAction: (GlassesDashboardAction) -> Unit,
    onSpeak: ((String) -> Unit)?,
    /** Whether the glasses' Bluetooth audio reaches the phone (null: unknown); tests pass a fake. */
    audioConnected: () -> Boolean? = ::glassesAudioConnected,
    /** Starts Live mode (a running conversation with the AI); null hides the button. */
    onStartLive: (() -> Unit)? = null,
    /** The voice commands (iOS); null hides Voice commands. */
    voiceCommands: VoiceShortcutBook? = SharedSettingsHooks.platform?.voiceShortcuts,
) {
    var route by rememberSaveable { mutableStateOf(HomeRoute.HOME) }
    val back = { route = HomeRoute.HOME }
    when (route) {
        HomeRoute.HOME -> AccessibleHomeScreen(
            state, answers, onAction, onSpeak, audioConnected, onStartLive, hasCommands = voiceCommands != null,
            onOpen = { route = it },
        )
        HomeRoute.ANSWERS -> {
            SystemBackHandler(onBack = back)
            AccessibleAnswersScreen(answers, onSpeak, onBack = back)
        }
        HomeRoute.HELP -> {
            SystemBackHandler(onBack = back)
            AccessibleHelpScreen(onBack = back)
        }
        HomeRoute.COMMANDS -> {
            SystemBackHandler(onBack = back)
            voiceCommands?.let { AccessibleVoiceCommandsScreen(it, onBack = back, onHelp = { route = HomeRoute.HELP }) }
        }
    }
}

@Composable
private fun AccessibleHomeScreen(
    state: GlassesDashboardUiState,
    answers: List<AssistantAnswer>,
    onAction: (GlassesDashboardAction) -> Unit,
    onSpeak: ((String) -> Unit)?,
    audioConnected: () -> Boolean?,
    onStartLive: (() -> Unit)?,
    hasCommands: Boolean,
    onOpen: (HomeRoute) -> Unit,
) {
    val link = glassesLink(state.connectionLabel)
    val known = hasKnownGlasses(state)
    val status = statusText(state, link, known)
    // The glasses' audio is paired apart from the app's BLE link; check it while they are connected.
    var audioMissing by remember { mutableStateOf(false) }
    LaunchedEffect(link) {
        audioMissing = false
        while (link == GlassesLink.CONNECTED) {
            audioMissing = audioConnected() == false
            delay(AUDIO_CHECK_INTERVAL_MS)
        }
    }
    val notice = assistantNotice(state.agentLastError)
    AccessibleScreen(title = stringResource(Res.string.a11y_home_title), onBack = null) {
        InfoCard(body = status, modifier = Modifier.announceChanges(status), testTag = "a11y_home_status")
        if (audioMissing) {
            val text = stringResource(Res.string.a11y_audio_missing)
            InfoCard(text, modifier = Modifier.announceChanges(text), testTag = "a11y_audio_missing")
        }
        // Android pairs the audio itself and reports here when it could not; iOS uses the check above.
        state.audioPairing?.takeIf { it != GlassesAudioPairing.PAIR_IN_SETTINGS }?.let { pairing ->
            val text = audioPairingText(pairing)
            InfoCard(text, modifier = Modifier.announceChanges(text), testTag = "a11y_audio_pairing")
            if (pairing == GlassesAudioPairing.PAIR_IN_APP) {
                BigButton(
                    stringResource(Res.string.audio_pairing_button),
                    onClick = { onAction(GlassesDashboardAction.PairGlassesAudio) },
                    testTag = "a11y_audio_pair_button",
                )
            }
        }
        // Why the last question got no answer, in a few words (the host also says it aloud).
        if (notice != null) {
            InfoCard(stringResource(notice.message), testTag = "a11y_notice")
        } else {
            // The host announces it: this card is new when it appears, so announceChanges would stay silent.
            state.hostNotice?.let { InfoCard(it, testTag = "a11y_host_notice") }
        }

        when (link) {
            GlassesLink.CONNECTED -> {
                if (state.imageQueryEnabled) {
                    BigButton(
                        stringResource(Res.string.a11y_action_describe),
                        onClick = { onAction(GlassesDashboardAction.TestImageQuestion) },
                        testTag = "a11y_describe",
                    )
                }
                BigButton(
                    stringResource(Res.string.a11y_action_ask),
                    onClick = { onAction(GlassesDashboardAction.TestVoiceQuestion) },
                    testTag = "a11y_ask",
                )
                if (onStartLive != null) {
                    BigButton(
                        stringResource(Res.string.a11y_action_live),
                        onClick = onStartLive,
                        primary = false,
                        testTag = "a11y_live",
                    )
                }
                if (state.showMediaSync && !state.transfer.isVisible) {
                    BigButton(
                        stringResource(Res.string.a11y_action_import_media),
                        onClick = { onAction(GlassesDashboardAction.StartSync) },
                        primary = false,
                        testTag = "a11y_import_media",
                    )
                }
            }
            GlassesLink.CONNECTING -> Unit
            GlassesLink.DISCONNECTED -> {
                if (known) {
                    BigButton(
                        stringResource(Res.string.a11y_action_reconnect, state.deviceClassLabel),
                        onClick = { onAction(GlassesDashboardAction.Reconnect) },
                        testTag = "a11y_reconnect",
                    )
                }
                BigButton(
                    stringResource(Res.string.a11y_action_connect),
                    onClick = { onAction(GlassesDashboardAction.Scan) },
                    primary = !known,
                    testTag = "a11y_connect",
                )
            }
        }

        if (state.transfer.isVisible) {
            // Announced in steps of ten percent, so the screen reader is not talking all the time.
            val step = state.transfer.progress?.let { (it * 100).toInt().coerceIn(0, 100) / 10 * 10 }
            val text = if (step != null) stringResource(Res.string.a11y_import_progress, step)
            else stringResource(Res.string.a11y_import_running)
            InfoCard(text, modifier = Modifier.announceChanges(text), testTag = "a11y_import_status")
            BigButton(
                stringResource(if (state.transfer.isFinished) Res.string.action_close else Res.string.a11y_action_stop_import),
                onClick = { onAction(GlassesDashboardAction.StopSync) },
                primary = false,
                testTag = "a11y_stop_import",
            )
        }

        SectionHeading(stringResource(Res.string.a11y_last_answer))
        val last = answers.firstOrNull()
        if (last == null) {
            InfoCard(stringResource(Res.string.a11y_no_answer_yet), testTag = "a11y_last_answer")
        } else {
            InfoCard(answerText(last), testTag = "a11y_last_answer")
            if (onSpeak != null) {
                BigButton(
                    stringResource(Res.string.a11y_action_repeat),
                    onClick = { onSpeak(spokenText(last.answer)) },
                    primary = false,
                    testTag = "a11y_repeat",
                )
            }
            BigButton(
                pluralStringResource(Res.plurals.a11y_action_all_answers, answers.size, answers.size),
                onClick = { onOpen(HomeRoute.ANSWERS) },
                primary = false,
                testTag = "a11y_all_answers",
            )
        }

        SectionHeading(stringResource(Res.string.a11y_more))
        BigButton(
            stringResource(Res.string.a11y_action_ai_settings),
            onClick = { onAction(GlassesDashboardAction.Navigate(AppDestination.SETTINGS)) },
            primary = false,
            testTag = "a11y_ai_settings",
        )
        if (hasCommands) {
            BigButton(
                stringResource(Res.string.a11y_action_commands),
                onClick = { onOpen(HomeRoute.COMMANDS) },
                primary = false,
                testTag = "a11y_commands",
            )
        }
        BigButton(
            stringResource(Res.string.a11y_action_help),
            onClick = { onOpen(HomeRoute.HELP) },
            primary = false,
            testTag = "a11y_help",
        )
        if (link == GlassesLink.CONNECTED) {
            BigButton(
                stringResource(Res.string.a11y_action_disconnect),
                onClick = { onAction(GlassesDashboardAction.Disconnect) },
                primary = false,
                testTag = "a11y_disconnect",
            )
            BigButton(
                stringResource(Res.string.a11y_action_other_glasses),
                onClick = { onAction(GlassesDashboardAction.Scan) },
                primary = false,
                testTag = "a11y_other_glasses",
            )
        }
    }
}

@Composable
private fun statusText(state: GlassesDashboardUiState, link: GlassesLink, known: Boolean): String = when (link) {
    GlassesLink.CONNECTED -> listOfNotNull(
        stringResource(Res.string.a11y_status_connected, state.deviceClassLabel),
        state.batteryPercent?.takeIf { state.showBattery }?.let { stringResource(Res.string.a11y_status_battery, it) },
        state.mediaCounts?.let { mediaCountsText(it) },
    ).joinToString(" ")
    GlassesLink.CONNECTING -> stringResource(Res.string.a11y_status_connecting)
    GlassesLink.DISCONNECTED ->
        if (known) stringResource(Res.string.a11y_status_disconnected_known, state.deviceClassLabel)
        else stringResource(Res.string.a11y_status_no_glasses)
}

/** "On the glasses: 12 photos, 3 videos and 2 audio recordings." Read from the glasses, in words. */
@Composable
private fun mediaCountsText(counts: GlassesMediaCounts): String = stringResource(
    Res.string.a11y_status_media,
    pluralStringResource(Res.plurals.a11y_count_photos, counts.photos, counts.photos),
    pluralStringResource(Res.plurals.a11y_count_videos, counts.videos, counts.videos),
    pluralStringResource(Res.plurals.a11y_count_audio, counts.audio, counts.audio),
)

/** "Question: … Answer: … 5 minutes ago", one string so a screen reader reads it in one go. */
@Composable
private fun answerText(answer: AssistantAnswer): String {
    val parts = mutableListOf<String>()
    answer.question?.let {
        parts += stringResource(
            if (answer.aboutPhoto) Res.string.a11y_answer_question_photo else Res.string.a11y_answer_question,
            spokenText(it),
        )
    }
    parts += stringResource(Res.string.a11y_answer_answer, spokenText(answer.answer))
    parts += answerAge(answer.timestamp)
    return parts.joinToString("\n")
}

/** The age in words: screen readers read "5 m" as meters. */
@Composable
private fun answerAge(timestamp: Long): String {
    val minutes = ((platformCurrentTimeMillis() - timestamp) / 60_000L).coerceAtLeast(0L).toInt()
    return when {
        minutes < 1 -> stringResource(Res.string.a11y_age_now)
        minutes < 60 -> pluralStringResource(Res.plurals.a11y_age_minutes, minutes, minutes)
        minutes < 60 * 24 -> (minutes / 60).let { pluralStringResource(Res.plurals.a11y_age_hours, it, it) }
        else -> (minutes / (60 * 24)).let { pluralStringResource(Res.plurals.a11y_age_days, it, it) }
    }
}

@Suppress("DEPRECATION") // LocalClipboard needs a platform ClipEntry; plain text is enough here.
@Composable
private fun AccessibleAnswersScreen(answers: List<AssistantAnswer>, onSpeak: ((String) -> Unit)?, onBack: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var copiedIndex by rememberSaveable { mutableStateOf(-1) }
    AccessibleScreen(title = stringResource(Res.string.a11y_answers_title), onBack = onBack) {
        if (answers.isEmpty()) InfoCard(stringResource(Res.string.a11y_no_answer_yet))
        answers.forEachIndexed { index, answer ->
            SectionHeading(stringResource(Res.string.a11y_answer_number, index + 1))
            InfoCard(answerText(answer), testTag = "a11y_answer_$index")
            if (onSpeak != null) {
                BigButton(stringResource(Res.string.a11y_action_repeat), onClick = { onSpeak(spokenText(answer.answer)) }, primary = false)
            }
            val copied = copiedIndex == index
            BigButton(
                stringResource(if (copied) Res.string.a11y_copied else Res.string.a11y_action_copy),
                onClick = {
                    clipboard.setText(AnnotatedString(spokenText(answer.answer)))
                    copiedIndex = index
                },
                primary = false,
            )
        }
    }
}

/**
 * Accessible mode's Help: every explanation the other screens leave out (they keep to short labels,
 * which TalkBack and VoiceOver read quickly). One heading per topic, so screen-reader users can jump
 * between them with the headings rotor or gesture.
 */
@Composable
fun AccessibleHelpScreen(
    onBack: () -> Unit,
    /** Voice commands exist on this platform (iOS for now): their topics are shown. */
    voiceCommands: Boolean = SharedSettingsHooks.platform?.voiceShortcuts != null,
) {
    AccessibleScreen(title = stringResource(Res.string.a11y_help_title), onBack = onBack) {
        HelpTopic(Res.string.a11y_help_turn_on_title, Res.string.a11y_help_turn_on)
        HelpTopic(Res.string.a11y_help_connect_title, Res.string.a11y_help_connect)
        HelpTopic(Res.string.a11y_help_audio_title, Res.string.a11y_help_audio)
        HelpTopic(Res.string.a11y_help_voice_title, Res.string.a11y_help_voice)
        HelpTopic(Res.string.a11y_help_see_title, Res.string.a11y_help_see)
        HelpTopic(Res.string.a11y_help_button_title, Res.string.a11y_help_button)
        if (voiceCommands) {
            HelpTopic(Res.string.a11y_help_commands_title, Res.string.a11y_help_commands)
            HelpTopic(Res.string.a11y_help_commands_use_title, Res.string.a11y_help_commands_use)
            HelpTopic(Res.string.a11y_help_commands_setup_title, Res.string.a11y_help_commands_setup)
            HelpTopic(Res.string.a11y_help_commands_edit_title, Res.string.a11y_help_commands_edit)
        }
        HelpTopic(Res.string.a11y_help_answers_title, Res.string.a11y_help_answers)
        HelpTopic(Res.string.a11y_help_follow_ups_title, Res.string.a11y_help_follow_ups)
        HelpTopic(Res.string.a11y_help_live_title, Res.string.a11y_help_live)
        HelpTopic(Res.string.a11y_help_ai_title, Res.string.a11y_help_ai)
        HelpTopic(Res.string.a11y_help_models_title, Res.string.a11y_help_models)
        HelpTopic(Res.string.a11y_help_processor_title, Res.string.a11y_help_processor)
        HelpTopic(Res.string.a11y_help_pro_title, Res.string.a11y_help_pro)
        HelpTopic(Res.string.a11y_help_phone_title, Res.string.a11y_help_phone)
        HelpTopic(Res.string.a11y_help_privacy_title, Res.string.a11y_help_privacy)
    }
}

@Composable
private fun HelpTopic(title: org.jetbrains.compose.resources.StringResource, body: org.jetbrains.compose.resources.StringResource) {
    SectionHeading(stringResource(title))
    BodyText(stringResource(body))
}
