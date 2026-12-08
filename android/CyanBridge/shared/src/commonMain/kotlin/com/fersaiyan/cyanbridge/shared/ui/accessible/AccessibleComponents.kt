package com.fersaiyan.cyanbridge.shared.ui.accessible

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.action_back
import org.jetbrains.compose.resources.stringResource

/*
 * The building blocks of accessible mode (blind and low-vision users, TalkBack and VoiceOver):
 * - one column, full-width controls at least 64 dp tall, text in sp so it follows the system size;
 * - every control reads as one element, label first and then its hint; icons are decoration only;
 * - text and borders use onBackground/onSurface on background/surface (the highest-contrast pair of
 *   the theme), never colour alone to tell a state;
 * - no motion, no auto-dismissing messages.
 */

/** A screen: Back (on sub-screens), the title as a heading, then [content] top to bottom. */
@Composable
fun AccessibleScreen(
    title: String,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            onBack?.let { BackButton(it) }
            Text(
                title,
                Modifier.fillMaxWidth().semantics { heading() },
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            content()
        }
    }
}

/** The main control: a filled button with a large label and an optional hint under it. */
@Composable
fun BigButton(
    label: String,
    onClick: () -> Unit,
    hint: String? = null,
    primary: Boolean = true,
    enabled: Boolean = true,
    testTag: String? = null,
) {
    val modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp).let { if (testTag != null) it.testTag(testTag) else it }
    val content: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth()) {
            Text(label, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            hint?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
        }
    }
    val padding = PaddingValues(horizontal = 20.dp, vertical = 14.dp)
    if (primary) {
        Button(onClick, modifier, enabled = enabled, shape = MaterialTheme.shapes.medium, contentPadding = padding) { content() }
    } else {
        OutlinedButton(
            onClick,
            modifier,
            enabled = enabled,
            shape = MaterialTheme.shapes.medium,
            contentPadding = padding,
            border = BorderStroke(2.dp, MaterialTheme.colorScheme.onBackground),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onBackground),
        ) { content() }
    }
}

/**
 * A block of text read as one element ([title] then [body]), on a bordered surface so it stands out
 * without colour. [modifier] can carry status announcements ([announceChanges]).
 */
@Composable
fun InfoCard(body: String, modifier: Modifier = Modifier, title: String? = null, testTag: String? = null) {
    Surface(
        modifier = modifier.fillMaxWidth().let { if (testTag != null) it.testTag(testTag) else it }
            .semantics(mergeDescendants = true) {},
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(2.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            title?.let { Text(it, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
            Text(body, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Normal)
        }
    }
}

/** A section title inside a screen. */
@Composable
fun SectionHeading(text: String) {
    Text(
        text,
        Modifier.fillMaxWidth().padding(top = 10.dp).semantics { heading() },
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onBackground,
    )
}

/** Plain text at reading size. */
@Composable
fun BodyText(text: String) {
    Text(text, Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Normal,
        color = MaterialTheme.colorScheme.onBackground)
}

/** One choice of a list: the whole card is the radio button, so screen readers say "selected". */
@Composable
fun OptionCard(title: String, body: String?, selected: Boolean, onClick: () -> Unit, testTag: String? = null) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .let { if (testTag != null) it.testTag(testTag) else it }
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) colors.primaryContainer else colors.surface,
        contentColor = if (selected) colors.onPrimaryContainer else colors.onSurface,
        // Selected is also told by the thicker border and the filled radio icon, not by colour alone.
        border = BorderStroke(if (selected) 4.dp else 2.dp, if (selected) colors.primary else colors.outline),
    ) {
        Row(Modifier.padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (selected) Icons.Filled.RadioButtonChecked else Icons.Outlined.RadioButtonUnchecked,
                contentDescription = null,
                modifier = Modifier.padding(end = 14.dp).size(28.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                body?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
}

/** An on/off setting: the whole row is the switch. */
@Composable
fun SwitchCard(title: String, body: String?, checked: Boolean, onCheckedChange: (Boolean) -> Unit, testTag: String? = null) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .let { if (testTag != null) it.testTag(testTag) else it }
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(2.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(Modifier.padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                body?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
            }
            Switch(checked = checked, onCheckedChange = null)
        }
    }
}

@Composable
private fun BackButton(onBack: () -> Unit) {
    OutlinedButton(
        onClick = onBack,
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).testTag("a11y_back"),
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(2.dp, MaterialTheme.colorScheme.onBackground),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onBackground),
    ) {
        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = null, modifier = Modifier.padding(end = 10.dp))
        Text(stringResource(Res.string.action_back), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
    }
}
