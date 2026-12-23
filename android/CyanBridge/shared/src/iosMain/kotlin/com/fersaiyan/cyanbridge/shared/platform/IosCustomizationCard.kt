package com.fersaiyan.cyanbridge.shared.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import com.fersaiyan.cyanbridge.shared.billing.ChangeProPlan
import com.fersaiyan.cyanbridge.shared.customization.GlassesCustomizationViewModel
import com.fersaiyan.cyanbridge.shared.customization.OpenCustomizationUpgrade
import com.fersaiyan.cyanbridge.shared.customization.PickCustomFirmware
import com.fersaiyan.cyanbridge.shared.customization.PickCustomWifiFirmware
import com.fersaiyan.cyanbridge.shared.customization.PickCustomizationTone
import com.fersaiyan.cyanbridge.shared.ui.rememberScreenViewModel
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch

/**
 * The customization card's model for the Pro settings page (Android: ProSubscriptionSettingsDestination). It answers the
 * file requests itself and passes everything else to [onEffect]; "upgrade" opens the plans with Standard chosen.
 */
@Composable
internal fun rememberIosCustomization(onEffect: (ScreenEffect) -> Unit): GlassesCustomizationViewModel {
    val viewModel = rememberScreenViewModel(Unit) { GlassesCustomizationViewModel(IosCustomizationPlatform(), Dispatchers.IO) }
    val latestOnEffect by rememberUpdatedState(onEffect)
    DisposableEffect(viewModel) {
        viewModel.visible = true
        onDispose { viewModel.visible = false }
    }
    LaunchedEffect(viewModel) {
        viewModel.effectFlow.collect { effect ->
            when (effect) {
                is PickCustomizationTone -> launch { viewModel.onTonePicked(effect.slotId, IosCustomizationFiles.pick(audioOnly = true)) }
                PickCustomFirmware -> launch { viewModel.onFirmwarePicked(IosCustomizationFiles.pick()) }
                PickCustomWifiFirmware -> launch { viewModel.onWifiFirmwarePicked(IosCustomizationFiles.pick()) }
                OpenCustomizationUpgrade -> latestOnEffect(ChangeProPlan("standard"))
                else -> latestOnEffect(effect)
            }
        }
    }
    return viewModel
}
