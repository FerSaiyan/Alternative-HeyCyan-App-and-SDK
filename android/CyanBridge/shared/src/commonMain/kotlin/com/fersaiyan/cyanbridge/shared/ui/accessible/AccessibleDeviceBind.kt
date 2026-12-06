package com.fersaiyan.cyanbridge.shared.ui.accessible

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesFinder
import com.fersaiyan.cyanbridge.shared.devices.ScannedDevice
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.ui.SystemBackHandler
import com.fersaiyan.cyanbridge.shared.ui.localizedDeviceClass
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Accessible mode's "Connect my glasses": the same scan and callbacks as DeviceBindScreen, but only
 * recognised glasses are listed (in a fixed order, so the list does not move under the screen
 * reader), one tap connects them, and the rest of the Bluetooth devices sit behind a switch. A device
 * the app cannot identify gets a full-screen "What is this device?" list instead of a dialog.
 */
@Composable
fun AccessibleDeviceBindScreen(
    devices: List<ScannedDevice>,
    isScanning: Boolean,
    onScan: () -> Unit,
    onPairMetaGlasses: (() -> Unit)?,
    onSelectDevice: (ScannedDevice) -> Unit,
    onSelectedClassChange: (DeviceClass) -> Unit,
    onConfirmConnection: () -> Unit,
    onConfirmManualProtocol: (DeviceClass) -> Unit,
    onBack: () -> Unit,
) {
    var askingTypeFor by remember { mutableStateOf<ScannedDevice?>(null) }
    var showOthers by rememberSaveable { mutableStateOf(false) }

    fun connectAs(device: ScannedDevice, type: DeviceClass) {
        onSelectDevice(device)
        if (type in GlassesFinder.TYPE_CHOICES && type != DeviceClass.GENERIC_AUDIO) {
            onConfirmManualProtocol(type)
        } else {
            onSelectedClassChange(type)
            onConfirmConnection()
        }
    }

    fun connect(device: ScannedDevice) {
        when (val step = GlassesFinder.connectStep(device)) {
            is GlassesFinder.ConnectStep.Protocol -> connectAs(device, step.deviceClass)
            is GlassesFinder.ConnectStep.AsDetected -> connectAs(device, step.deviceClass)
            GlassesFinder.ConnectStep.MetaPairing -> onPairMetaGlasses?.invoke() ?: run { askingTypeFor = device }
            GlassesFinder.ConnectStep.AskType -> askingTypeFor = device
        }
    }

    askingTypeFor?.let { device ->
        SystemBackHandler { askingTypeFor = null }
        AccessibleScreen(title = stringResource(Res.string.a11y_type_title), onBack = { askingTypeFor = null }) {
            BodyText(deviceName(device))
            GlassesFinder.TYPE_CHOICES.forEach { type ->
                BigButton(
                    label = if (type == DeviceClass.GENERIC_AUDIO) stringResource(Res.string.a11y_type_audio) else localizedDeviceClass(type),
                    onClick = {
                        askingTypeFor = null
                        connectAs(device, type)
                    },
                    primary = false,
                    testTag = "a11y_type_${type.name.lowercase()}",
                )
            }
        }
        return
    }

    val (glasses, others) = GlassesFinder.split(devices)
    val status = when {
        isScanning && glasses.isEmpty() -> stringResource(Res.string.a11y_search_running)
        glasses.isEmpty() -> stringResource(Res.string.a11y_search_none)
        isScanning -> pluralStringResource(Res.plurals.a11y_search_found_running, glasses.size, glasses.size)
        else -> pluralStringResource(Res.plurals.a11y_search_found, glasses.size, glasses.size)
    }
    AccessibleScreen(title = stringResource(Res.string.a11y_search_title), onBack = onBack) {
        InfoCard(status, modifier = Modifier.announceChanges(status), testTag = "a11y_search_status")
        glasses.forEach { device ->
            BigButton(
                label = stringResource(Res.string.a11y_search_connect_device, deviceName(device)),
                hint = deviceHint(device),
                onClick = { connect(device) },
                testTag = "a11y_device_${device.macAddress}",
            )
        }
        if (!isScanning) {
            BigButton(stringResource(Res.string.a11y_search_again), onClick = onScan, primary = false, testTag = "a11y_search_again")
        }
        if (onPairMetaGlasses != null) {
            BigButton(
                stringResource(Res.string.a11y_pair_meta),
                onClick = onPairMetaGlasses,
                primary = false,
            )
        }
        SwitchCard(
            title = pluralStringResource(Res.plurals.a11y_search_show_others, others.size, others.size),
            body = null,
            checked = showOthers,
            onCheckedChange = { showOthers = it },
            testTag = "a11y_show_others",
        )
        if (showOthers) {
            others.forEach { device ->
                BigButton(
                    label = deviceName(device),
                    hint = deviceHint(device),
                    onClick = { connect(device) },
                    primary = false,
                    testTag = "a11y_device_${device.macAddress}",
                )
            }
        }
    }
}

@Composable
private fun deviceName(device: ScannedDevice): String =
    device.advertisedName?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.device_bind_unnamed_device)

/** "HeyCyan glasses. Strong signal, close to the phone." */
@Composable
private fun deviceHint(device: ScannedDevice): String {
    val signal = stringResource(
        when (GlassesFinder.signal(device.rssi)) {
            GlassesFinder.Signal.STRONG -> Res.string.a11y_signal_strong
            GlassesFinder.Signal.MEDIUM -> Res.string.a11y_signal_medium
            GlassesFinder.Signal.WEAK -> Res.string.a11y_signal_weak
        },
    )
    val type = device.effectiveSelectedClass().takeIf { it != DeviceClass.UNKNOWN }?.let { localizedDeviceClass(it) }
    return if (type == null) signal else "$type. $signal"
}
