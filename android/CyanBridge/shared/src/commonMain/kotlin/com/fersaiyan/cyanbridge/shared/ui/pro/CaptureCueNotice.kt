package com.fersaiyan.cyanbridge.shared.ui.pro

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.customization.CountryNames
import com.fersaiyan.cyanbridge.shared.generated.resources.capture_cue_attest
import com.fersaiyan.cyanbridge.shared.generated.resources.capture_cue_country
import com.fersaiyan.cyanbridge.shared.generated.resources.capture_cue_note
import org.jetbrains.compose.resources.stringResource

/**
 * The accessibility notice for the capture-cue options (recording light off, camera sound off): who they are for,
 * the manual check and the proof e-mail, on the tertiary container colour so it stands apart from the other options.
 * The country field and the declaration checkbox appear only when [showAttestation] (an option is on, or a request is
 * about to be sent). The user types or picks the country; nothing is read from the phone.
 */
@Composable
fun CaptureCueNotice(
    showAttestation: Boolean,
    attested: Boolean,
    onAttestedChange: (Boolean) -> Unit,
    country: String,
    onCountryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    testTagPrefix: String = "capture_cue",
) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Selectable, so the support address can be copied.
            SelectionContainer {
                Text(
                    stringResource(Res.string.capture_cue_note),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("${testTagPrefix}_note"),
                )
            }
            if (showAttestation) {
                OutlinedTextField(
                    value = country,
                    onValueChange = { onCountryChange(it.take(56)) },
                    label = { Text(stringResource(Res.string.capture_cue_country)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("${testTagPrefix}_country"),
                )
                CountryNames.matching(country).forEach { name ->
                    Text(
                        name,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable(role = Role.Button) { onCountryChange(name) }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("${testTagPrefix}_attest")
                        .toggleable(value = attested, role = Role.Checkbox, onValueChange = onAttestedChange),
                ) {
                    Checkbox(checked = attested, onCheckedChange = null)
                    Text(stringResource(Res.string.capture_cue_attest), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
