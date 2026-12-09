package com.fersaiyan.cyanbridge.shared.ui.onboarding

import com.fersaiyan.cyanbridge.shared.ui.ascii.PadlockScene
import com.fersaiyan.cyanbridge.shared.ui.ascii.AsciiScene
import com.fersaiyan.cyanbridge.shared.ui.ascii.AsciiHeroPanel
import com.fersaiyan.cyanbridge.shared.ui.ascii.AsciiGround
import com.fersaiyan.cyanbridge.shared.ui.ascii.AsciiAnimation
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.format.formatFixed
import com.fersaiyan.cyanbridge.shared.icons.AppIcon
import com.fersaiyan.cyanbridge.shared.icons.imageVector
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.stringResource

data class OnboardingChoice(val id: String, val title: String, val description: String, val enabled: Boolean = true)

/** A permission asked in context on a setup step; the button hides once [granted]. */
data class OnboardingPermissionCard(
    val granted: Boolean,
    val grantedText: String,
    val pendingText: String,
    val buttonText: String,
    val onRequest: () -> Unit,
)

@OptIn(ExperimentalResourceApi::class)
@Composable
fun FeatureOnboardingScreen(
    title: String, description: String, details: String,
    showGlassesConnectionPermission: Boolean, glassesConnectionPermissionGranted: Boolean,
    showStoragePermission: Boolean, storagePermissionGranted: Boolean,
    showOpenSourceContribution: Boolean, choices: List<OnboardingChoice> = emptyList(),
    selectedChoiceId: String? = null, backLabel: String, nextLabel: String,
    stepIndex: Int = 0, stepCount: Int = 1,
    deviceCapabilitySummary: String? = null, lowMemoryWarningTitle: String? = null,
    lowMemoryWarning: String? = null,
    showBluetoothSkipWarning: Boolean = false,
    bluetoothSkipWarningTitle: String = "", bluetoothSkipWarningBody: String = "",
    bluetoothSkipConfirmLabel: String = "", bluetoothSkipCancelLabel: String = "",
    findGlassesLabel: String = "",
    permissionCards: List<OnboardingPermissionCard> = emptyList(),
    showFindGlassesButton: Boolean = false,
    icon: AppIcon? = null,
    /** An ASCII scene for this step's hero slot; null keeps the icon circle. */
    hero: AsciiScene? = null,
    onRequestGlassesConnectionPermission: () -> Unit, onRequestStoragePermission: () -> Unit,
    onFindGlasses: () -> Unit = {},
    onOpenSourceRepository: () -> Unit, onChoiceSelected: (String) -> Unit = {},
    onConfirmBluetoothSkip: () -> Unit = {}, onDismissBluetoothSkip: () -> Unit = {},
    onBack: () -> Unit, onNext: () -> Unit,
) {
    if (showBluetoothSkipWarning) {
        AlertDialog(
            onDismissRequest = onDismissBluetoothSkip,
            icon = { AsciiAnimation(PadlockScene, Modifier.width(132.dp), ground = AsciiGround.SurfaceContainerHigh) },
            title = { Text(bluetoothSkipWarningTitle, fontWeight = FontWeight.Bold) },
            text = { Text(bluetoothSkipWarningBody) },
            confirmButton = { TextButton(onConfirmBluetoothSkip, shapes = ButtonDefaults.shapes()) { Text(bluetoothSkipConfirmLabel) } },
            dismissButton = { TextButton(onDismissBluetoothSkip, shapes = ButtonDefaults.shapes()) { Text(bluetoothSkipCancelLabel) } },
            shape = MaterialTheme.shapes.large,
        )
    }
    Scaffold(contentWindowInsets = WindowInsets.safeDrawing) { insets ->
        Column(Modifier.fillMaxSize().padding(insets)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("CYANBRIDGE", style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    Text("${stepIndex + 1} / $stepCount", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { (stepIndex + 1f) / stepCount.coerceAtLeast(1) },
                    modifier = Modifier.fillMaxWidth().height(6.dp),
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
            }
            // The steps should fit without scrolling on phones like the iPhone 15 (owner 2026-12-08): the hero takes
            // what the text leaves, and goes away on short screens and on the model step, whose choices are the content.
            BoxWithConstraints(Modifier.weight(1f)) {
            val heroWidth = (maxHeight - HERO_RESERVED_HEIGHT).coerceIn(0.dp, HERO_MAX_WIDTH)
            // iPhone SE-sized screens: each choice keeps its title and its size line only.
            val compactChoices = maxHeight < COMPACT_CHOICES_HEIGHT
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (choices.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                } else if (hero != null && heroWidth >= HERO_MIN_WIDTH) {
                    AsciiHeroPanel(hero, Modifier.width(heroWidth))
                    Spacer(Modifier.height(18.dp))
                } else if (hero == null) {
                    Box(Modifier.size(72.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                        contentAlignment = Alignment.Center) {
                        Icon((icon ?: AppIcon.Glasses).imageVector(), null, Modifier.size(38.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                    Spacer(Modifier.height(18.dp))
                }
                Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(description, style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (details.isNotBlank()) {
                    Spacer(Modifier.height(18.dp))
                    Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                        Text(details, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (deviceCapabilitySummary != null) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        deviceCapabilitySummary,
                        Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (lowMemoryWarning != null) {
                    Spacer(Modifier.height(12.dp))
                    Card(
                        Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    AppIcon.Warning.imageVector(),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                                Text(
                                    lowMemoryWarningTitle.orEmpty(),
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                            }
                            Text(lowMemoryWarning, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer)
                        }
                    }
                }
                choices.forEach { choice ->
                    val selected = choice.id == selectedChoiceId
                    Spacer(Modifier.height(10.dp))
                    Card(
                        onClick = { onChoiceSelected(choice.id) }, enabled = choice.enabled,
                        modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(
                            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                        ),
                        border = if (selected) CardDefaults.outlinedCardBorder() else null,
                    ) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected, { onChoiceSelected(choice.id) }, enabled = choice.enabled)
                            Column(Modifier.padding(start = 8.dp)) {
                                Text(choice.title, fontWeight = FontWeight.SemiBold)
                                Text(if (compactChoices) choice.description.substringAfterLast('\n') else choice.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                if (showGlassesConnectionPermission) {
                    Spacer(Modifier.height(16.dp))
                    PermissionCard(
                        granted = glassesConnectionPermissionGranted,
                        grantedText = stringResource(Res.string.onboarding_bluetooth_allowed),
                        pendingText = stringResource(Res.string.onboarding_bluetooth_denied),
                        buttonText = stringResource(Res.string.onboarding_allow_glasses_connection),
                        onClick = onRequestGlassesConnectionPermission,
                    )
                    if (glassesConnectionPermissionGranted) {
                        Spacer(Modifier.height(12.dp))
                        FindGlassesButton(findGlassesLabel, onFindGlasses)
                    }
                }
                permissionCards.forEach { card ->
                    Spacer(Modifier.height(16.dp))
                    PermissionCard(card.granted, card.grantedText, card.pendingText, card.buttonText, card.onRequest)
                }
                if (showFindGlassesButton) {
                    Spacer(Modifier.height(12.dp))
                    FindGlassesButton(findGlassesLabel, onFindGlasses)
                }
                if (showStoragePermission) {
                    Spacer(Modifier.height(16.dp))
                    PermissionCard(storagePermissionGranted,
                        stringResource(Res.string.onboarding_file_access_allowed),
                        stringResource(Res.string.onboarding_file_access_denied),
                        stringResource(Res.string.onboarding_allow_media_access), onRequestStoragePermission)
                }
                if (showOpenSourceContribution) {
                    Spacer(Modifier.height(16.dp))
                    OutlinedButton(onOpenSourceRepository, ButtonDefaults.shapes(shape = MaterialTheme.shapes.medium), Modifier.fillMaxWidth().height(52.dp)) {
                        Text(stringResource(Res.string.onboarding_open_github))
                    }
                    Text(
                        "github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK",
                        Modifier.padding(top = 8.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Spacer(Modifier.height(16.dp))
            }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onBack, ButtonDefaults.shapes(shape = MaterialTheme.shapes.medium), Modifier.weight(1f).height(54.dp)) { Text(backLabel) }
                Button(onNext, ButtonDefaults.shapes(shape = MaterialTheme.shapes.medium), Modifier.weight(1.35f).height(54.dp)) {
                    Text(nextLabel, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun FindGlassesButton(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        shapes = ButtonDefaults.shapes(shape = MaterialTheme.shapes.medium),
    ) {
        Icon(AppIcon.Sync.imageVector(), null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun PermissionCard(granted: Boolean, grantedText: String, pendingText: String, buttonText: String, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = if (granted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (granted) grantedText else pendingText, fontWeight = FontWeight.SemiBold)
            if (!granted) FilledTonalButton(onClick, ButtonDefaults.shapes(), Modifier.fillMaxWidth()) { Text(buttonText) }
        }
    }
}

/** Room the title, text, cards and permission button of a step need below the hero, roughly. */
private val HERO_RESERVED_HEIGHT = 340.dp
private val HERO_MAX_WIDTH = 420.dp
/** Below this the hero is too small to read: leave it out. */
private val HERO_MIN_WIDTH = 150.dp
private val COMPACT_CHOICES_HEIGHT = 560.dp

/** A setup step's texts, the same on Android and iOS. [details] blank: no details card. */
data class OnboardingStepTexts(val title: String, val description: String, val details: String)

/**
 * The texts of [step] (VOICE_ENROLLMENT has its own screen). The model step has no details card: its choices are the
 * content (owner 2026-12-08, the steps should fit without scrolling).
 */
@Composable
fun onboardingStepTexts(step: OnboardingStep): OnboardingStepTexts = when (step) {
    OnboardingStep.GLASSES_CONNECTION -> OnboardingStepTexts(
        stringResource(Res.string.onboarding_glasses_connection_title),
        stringResource(Res.string.onboarding_glasses_connection_desc),
        stringResource(Res.string.onboarding_glasses_connection_details),
    )
    OnboardingStep.LOCAL_MODEL -> OnboardingStepTexts(
        stringResource(Res.string.onboarding_local_model_title),
        stringResource(Res.string.onboarding_local_model_desc),
        "",
    )
    OnboardingStep.VOICE_QUESTIONS -> OnboardingStepTexts(
        stringResource(Res.string.onboarding_voice_title),
        stringResource(Res.string.onboarding_voice_desc),
        stringResource(Res.string.onboarding_voice_details),
    )
    OnboardingStep.OPTIONAL_FEATURES -> OnboardingStepTexts(
        stringResource(Res.string.onboarding_optional_features_title),
        stringResource(Res.string.onboarding_optional_features_desc),
        stringResource(Res.string.onboarding_optional_features_details),
    )
    OnboardingStep.VOICE_ENROLLMENT, OnboardingStep.FINISH -> OnboardingStepTexts(
        stringResource(Res.string.onboarding_open_source_title),
        stringResource(Res.string.onboarding_open_source_desc),
        stringResource(Res.string.onboarding_open_source_details),
    )
}

/** Below this the phone can't run any on-device model (Gemma 4 E2B runs from 4 GB); slow phones get the weak-phone screen later. */
const val ONBOARDING_MIN_LOCAL_AI_RAM_GB = 4.0

/** The model step's RAM line and, below [ONBOARDING_MIN_LOCAL_AI_RAM_GB], its warning (title, text). */
data class OnboardingRamTexts(val summary: String, val warningTitle: String?, val warning: String?)

@Composable
fun onboardingRamTexts(ramGb: Double): OnboardingRamTexts {
    val label = formatFixed(ramGb, 1)
    val tooLow = ramGb > 0.0 && ramGb < ONBOARDING_MIN_LOCAL_AI_RAM_GB
    return OnboardingRamTexts(
        summary = stringResource(Res.string.onboarding_device_ram, label),
        warningTitle = if (tooLow) stringResource(Res.string.onboarding_ram_warning_title) else null,
        warning = if (tooLow) stringResource(Res.string.onboarding_ram_too_low, label) else null,
    )
}

/** Buttons and the Bluetooth skip dialog of the setup steps. */
data class OnboardingLabels(
    val skipAll: String, val back: String, val next: String, val getStarted: String, val findGlasses: String,
    val bluetoothSkipTitle: String, val bluetoothSkipBody: String, val bluetoothSkipConfirm: String, val bluetoothSkipCancel: String,
)

@Composable
fun onboardingLabels(): OnboardingLabels = OnboardingLabels(
    skipAll = stringResource(Res.string.onboarding_skip_all),
    back = stringResource(Res.string.onboarding_back),
    next = stringResource(Res.string.onboarding_next),
    getStarted = stringResource(Res.string.onboarding_get_started),
    findGlasses = stringResource(Res.string.onboarding_find_glasses),
    bluetoothSkipTitle = stringResource(Res.string.onboarding_bluetooth_skip_title),
    bluetoothSkipBody = stringResource(Res.string.onboarding_bluetooth_skip_body),
    bluetoothSkipConfirm = stringResource(Res.string.onboarding_bluetooth_skip_confirm),
    bluetoothSkipCancel = stringResource(Res.string.onboarding_bluetooth_skip_cancel),
)
