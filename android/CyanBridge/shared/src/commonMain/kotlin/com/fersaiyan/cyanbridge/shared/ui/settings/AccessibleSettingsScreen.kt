package com.fersaiyan.cyanbridge.shared.ui.settings

import com.fersaiyan.cyanbridge.shared.ai.AgentProviderAvailability
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.assistant.SpokenFollowUps
import com.fersaiyan.cyanbridge.shared.assistant.WakePhoto
import com.fersaiyan.cyanbridge.shared.live.LiveVisionChoice
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.ui.SystemBackHandler
import com.fersaiyan.cyanbridge.shared.ui.accessible.AccessibleHelpScreen
import com.fersaiyan.cyanbridge.shared.ui.accessible.AccessibleScreen
import com.fersaiyan.cyanbridge.shared.ui.accessible.AccessibleVoiceCommandsScreen
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutBook
import com.fersaiyan.cyanbridge.shared.ui.accessible.BigButton
import com.fersaiyan.cyanbridge.shared.ui.accessible.InfoCard
import com.fersaiyan.cyanbridge.shared.ui.accessible.OptionCard
import com.fersaiyan.cyanbridge.shared.ui.accessible.SectionHeading
import com.fersaiyan.cyanbridge.shared.ui.accessible.SwitchCard
import com.fersaiyan.cyanbridge.shared.ui.components.CyanBridgeBottomBar
import com.fersaiyan.cyanbridge.shared.ui.localizedLanguageLabel
import org.jetbrains.compose.resources.stringResource

/**
 * Settings in accessible mode: the choices people need, in the order they need them (which AI
 * answers, the Pro subscription, accessibility, language), with short labels on one scrolling page
 * and no collapsed sections; what each choice means is in Help. "All settings" opens the standard screen. Every
 * action goes through the host's [SettingsScreenActions], so Android and iOS behave the same.
 */
@Composable
fun AccessibleSettingsScreen(
    state: SettingsUiState,
    actions: SettingsScreenActions,
    showNavigationBar: Boolean,
    onShowAllSettings: () -> Unit,
    /** The voice commands (iOS); null hides the section. */
    voiceCommands: VoiceShortcutBook? = null,
) {
    var showHelp by rememberSaveable { mutableStateOf(false) }
    var showCommands by rememberSaveable { mutableStateOf(false) }
    if (showHelp) {
        SystemBackHandler { showHelp = false }
        AccessibleHelpScreen(onBack = { showHelp = false }, voiceCommands = voiceCommands != null)
        return
    }
    if (showCommands && voiceCommands != null) {
        SystemBackHandler { showCommands = false }
        AccessibleVoiceCommandsScreen(voiceCommands, onBack = { showCommands = false }, onHelp = { showHelp = true })
        return
    }
    Scaffold(
        bottomBar = {
            if (showNavigationBar) CyanBridgeBottomBar(
                selected = AppDestination.SETTINGS,
                onSelect = { actions.onDestinationSelected(it) },
            )
        },
    ) { innerPadding ->
        AccessibleScreen(
            title = stringResource(Res.string.settings_title),
            onBack = null,
            modifier = Modifier.padding(innerPadding).consumeWindowInsets(innerPadding),
        ) {
            SectionHeading(stringResource(Res.string.a11y_settings_ai))
            // Same rules as the standard picker (2.6.0): Pro without an active plan opens the subscription instead.
            val selectedProvider = AgentProviderAvailability.effective(state.providerType, state.availableProviders)
            Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                state.availableProviders.forEach { provider ->
                    OptionCard(
                        title = providerName(provider),
                        body = null,
                        selected = selectedProvider == provider,
                        onClick = {
                            if (provider == AgentProviderType.PRO_SUBSCRIPTION && !state.isProSubscribed) actions.openSubscription()
                            else actions.setProviderType(provider)
                        },
                        testTag = "a11y_provider_${provider.name.lowercase()}",
                    )
                }
            }
            if (AgentProviderType.LOCAL_AGENT in state.availableProviders) {
                BigButton(
                    stringResource(Res.string.a11y_settings_local_models),
                    onClick = actions::openLocalModels,
                    primary = false,
                    testTag = "a11y_settings_local_models",
                )
            }

            SectionHeading(stringResource(Res.string.a11y_settings_subscription))
            InfoCard(
                if (state.isProSubscribed) {
                    stringResource(Res.string.a11y_settings_pro_active, state.proPlan)
                } else {
                    stringResource(Res.string.a11y_settings_pro_free)
                },
                testTag = "a11y_settings_pro_status",
            )
            BigButton(
                stringResource(if (state.isProSubscribed) Res.string.a11y_settings_pro_manage else Res.string.a11y_settings_pro_subscribe),
                onClick = actions::openSubscription,
                primary = !state.isProSubscribed,
                testTag = "a11y_settings_subscription",
            )

            var followUps by rememberSaveable { mutableStateOf(SpokenFollowUps.enabled()) }
            SwitchCard(
                title = stringResource(Res.string.a11y_settings_follow_ups),
                body = null,
                checked = followUps,
                onCheckedChange = { on ->
                    followUps = on
                    SpokenFollowUps.setEnabled(on)
                },
                testTag = "a11y_settings_follow_ups",
            )

            var wakePhoto by rememberSaveable { mutableStateOf(WakePhoto.enabled()) }
            SwitchCard(
                title = stringResource(Res.string.a11y_settings_wake_photo),
                body = null,
                checked = wakePhoto,
                onCheckedChange = { on ->
                    wakePhoto = on
                    WakePhoto.setEnabled(on)
                },
                testTag = "a11y_settings_wake_photo",
            )

            if (voiceCommands != null) {
                SectionHeading(stringResource(Res.string.a11y_commands_title))
                BigButton(
                    stringResource(Res.string.a11y_action_commands),
                    onClick = { showCommands = true },
                    primary = false,
                    testTag = "a11y_settings_commands",
                )
            }

            SectionHeading(stringResource(Res.string.a11y_settings_live))
            var liveImages by rememberSaveable { mutableStateOf(LiveVisionChoice.stored()) }
            Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // Android 2.6.0 Live images: a still each turn (HeyCyan default) or video (a photo every 30 s on iOS).
                listOf(
                    LiveVisionChoice.EVERY_TURN to Res.string.a11y_live_every_turn,
                    LiveVisionChoice.VIDEO to
                        if (state.geminiLivePeriodicPhotos) Res.string.dashboard_live_image_periodic else Res.string.dashboard_live_image_video,
                ).forEach { (choice, label) ->
                    OptionCard(
                        title = stringResource(label),
                        body = null,
                        selected = liveImages == choice,
                        onClick = { liveImages = LiveVisionChoice.save(choice) },
                        testTag = "a11y_live_images_$choice",
                    )
                }
            }

            SectionHeading(stringResource(Res.string.a11y_settings_accessibility))
            SwitchCard(
                title = stringResource(Res.string.a11y_settings_mode),
                body = null,
                // The hosts' setVisionAssistanceEnabled also updates AccessibleMode, so the app follows at once.
                checked = state.visionAssistanceEnabled,
                onCheckedChange = actions::setVisionAssistanceEnabled,
                testTag = "a11y_settings_mode",
            )
            BigButton(
                stringResource(Res.string.a11y_settings_appearance),
                onClick = actions::openAppearance,
                primary = false,
            )

            SectionHeading(stringResource(Res.string.a11y_settings_language))
            BigButton(
                stringResource(Res.string.a11y_settings_language_current, localizedLanguageLabel(state.appLanguageLabel)),
                onClick = actions::openAppLanguageSelection,
                primary = false,
            )

            SectionHeading(stringResource(Res.string.a11y_settings_more))
            BigButton(
                stringResource(Res.string.a11y_action_help),
                onClick = { showHelp = true },
                primary = false,
                testTag = "a11y_settings_help",
            )
            BigButton(
                stringResource(Res.string.a11y_settings_all),
                onClick = onShowAllSettings,
                primary = false,
                testTag = "a11y_settings_all",
            )
            BigButton(
                stringResource(Res.string.a11y_settings_send_logs),
                onClick = actions::sendDebugLogs,
                primary = false,
            )
        }
    }
}

@Composable
private fun providerName(provider: AgentProviderType): String = stringResource(
    when (provider) {
        AgentProviderType.PRO_SUBSCRIPTION -> Res.string.a11y_provider_cloud
        AgentProviderType.LOCAL_AGENT -> Res.string.a11y_provider_local
        AgentProviderType.TASKER -> Res.string.a11y_provider_tasker
    },
)
