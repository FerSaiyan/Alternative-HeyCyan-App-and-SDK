package com.fersaiyan.cyanbridge.shared.ui.plugins.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_languages_closed
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_languages_open
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_languages_other
import com.fersaiyan.cyanbridge.shared.plugins.PluginLanguages
import org.jetbrains.compose.resources.stringResource

/**
 * The translator's and the captions' language picker (Android and iOS): the app's own languages as short chips, then
 * a collapsible "Other languages" group with the rest of Parakeet's languages. The chosen language's name is written
 * under the chips, and screen readers hear names, not codes. The group opens by itself when the choice is in it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PluginLanguagePicker(selected: String, onSelected: (String) -> Unit) {
    val selectedIsOther = selected in PluginLanguages.OTHERS
    var othersOpen by rememberSaveable { mutableStateOf(selectedIsOther) }
    val arrow by animateFloatAsState(if (othersOpen) 180f else 0f)
    Column(modifier = Modifier.fillMaxWidth()) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PluginLanguages.mainChoices(selected).forEach { LanguageChip(it, selected == it, onSelected) }
        }

        if (selected.isNotBlank()) {
            Text(
                PluginLanguages.name(selected),
                modifier = Modifier.padding(start = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        val othersLabel = stringResource(Res.string.plugin_languages_other)
        val othersState = stringResource(if (othersOpen) Res.string.plugin_languages_open else Res.string.plugin_languages_closed)
        Row(
            modifier = Modifier
                .padding(top = 4.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button) { othersOpen = !othersOpen }
                .padding(vertical = 8.dp, horizontal = 4.dp)
                .semantics { stateDescription = othersState },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                othersLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(6.dp))
            // While closed, the chosen language still shows when it is one of the others.
            if (selectedIsOther && !othersOpen) {
                Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.primary) {
                    Text(
                        PluginLanguages.short(selected),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                }
                Spacer(Modifier.width(4.dp))
            } else {
                Text(
                    "${PluginLanguages.OTHERS.size}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                Icons.Outlined.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp).rotate(arrow),
            )
        }

        AnimatedVisibility(
            visible = othersOpen,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                FlowRow(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PluginLanguages.OTHERS.forEach { LanguageChip(it, selected == it, onSelected) }
                }
            }
        }

    }
}

@Composable
private fun LanguageChip(language: String, selected: Boolean, onSelected: (String) -> Unit) {
    val name = PluginLanguages.name(language)
    FilterChip(
        selected = selected,
        onClick = { onSelected(language) },
        label = {
            Box(Modifier.widthIn(min = 24.dp), contentAlignment = Alignment.Center) {
                Text(
                    PluginLanguages.short(language),
                    textAlign = TextAlign.Center,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                )
            }
        },
        modifier = Modifier.semantics { contentDescription = name },
        shape = RoundedCornerShape(50),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primary,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
        ),
    )
}
