package com.fersaiyan.cyanbridge.shared.ui.plugins.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.platform.RideInput
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/**
 * The car the wearer waits for, entered by hand, with how to let Shortcuts fill it in. The status is a live region, so
 * VoiceOver reads back the plate that was understood.
 */
@Composable
internal fun RideCarSection(ride: RideInput, readerOn: Boolean) {
    var text by remember { mutableStateOf("") }
    var car by remember { mutableStateOf<String?>(null) }
    var noPlate by remember { mutableStateOf(false) }
    var changes by remember { mutableIntStateOf(0) }
    LaunchedEffect(changes) {
        // It ends by itself after a while, and Shortcuts can set it.
        while (true) {
            car = ride.current()
            delay(2_000)
        }
    }
    fun took(taken: Boolean) {
        noPlate = !taken
        if (taken) text = ""
        changes++
    }
    PluginSettingsSectionTitle(stringResource(Res.string.ios_more_ride_title))
    PluginSettingsCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Note(stringResource(Res.string.ios_more_ride_help))
            if (!readerOn) Note(stringResource(Res.string.ios_more_ride_reader_off))
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(Res.string.ios_more_ride_field)) },
            )
            Button(
                onClick = { took(ride.enter(text)) },
                enabled = text.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(Res.string.ios_more_ride_set)) }
            OutlinedButton(onClick = { took(ride.paste()) }, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
                Text(stringResource(Res.string.ios_more_ride_paste))
            }
            Text(
                if (noPlate) stringResource(Res.string.ios_more_ride_no_plate) else car ?: stringResource(Res.string.ios_more_ride_none),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyLarge,
            )
            Note(stringResource(Res.string.ios_more_ride_kept))
            if (car != null) {
                TextButton(
                    onClick = {
                        ride.forget()
                        noPlate = false
                        changes++
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(Res.string.ios_more_ride_forget)) }
            }
        }
    }
    PluginSettingsCard {
        Text(
            stringResource(Res.string.ios_more_ride_auto_title),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall,
        )
        Note(stringResource(Res.string.ios_more_ride_auto_help))
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
