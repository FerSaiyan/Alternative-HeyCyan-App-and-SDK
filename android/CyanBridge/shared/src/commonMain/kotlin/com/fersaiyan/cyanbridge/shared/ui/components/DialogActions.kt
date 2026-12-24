package com.fersaiyan.cyanbridge.shared.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** How a dialog button reads: the main action, another way out, or the button that only closes the dialog. */
enum class DialogActionRole { PRIMARY, SECONDARY, DISMISS }

data class DialogActionSpec(val label: String, val role: DialogActionRole, val onClick: () -> Unit)

/**
 * Up to two actions whose labels fit side by side share one row; anything more is stacked. At a large [fontScale] fewer
 * letters fit: a row that was too narrow broke the last button into single letters, or left it out.
 */
internal fun dialogActionsFitInRow(actions: List<DialogActionSpec>, fontScale: Float = 1f): Boolean =
    actions.size <= 2 && actions.sumOf { it.label.length } * fontScale <= MAX_ROW_LABEL_CHARS

private const val MAX_ROW_LABEL_CHARS = 28

/**
 * Dialog buttons in one consistent layout. Two short actions: one end-aligned row of text buttons, the main action on
 * the right. More actions or longer labels: a full-width stack, main action (filled) on top, other ways out
 * (outlined), and the closing action (text) last. This replaces Material's flow of a confirm button plus a
 * neutral/dismiss row, which split three actions into a row of one and a row of two.
 */
@Composable
fun DialogActions(actions: List<DialogActionSpec>, modifier: Modifier = Modifier) {
    if (dialogActionsFitInRow(actions, LocalDensity.current.fontScale)) {
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End)) {
            actions.sortedBy { if (it.role == DialogActionRole.PRIMARY) 1 else 0 }.forEach { action ->
                TextButton(onClick = action.onClick, modifier = Modifier.heightIn(min = 48.dp), shapes = ButtonDefaults.shapes()) {
                    Text(action.label)
                }
            }
        }
        return
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        actions.sortedBy { it.role.ordinal }.forEach { action ->
            val buttonModifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            val label: @Composable () -> Unit = { Text(action.label, textAlign = TextAlign.Center) }
            when (action.role) {
                DialogActionRole.PRIMARY ->
                    Button(onClick = action.onClick, modifier = buttonModifier, shapes = ButtonDefaults.shapes()) { label() }
                DialogActionRole.SECONDARY ->
                    OutlinedButton(onClick = action.onClick, modifier = buttonModifier, shapes = ButtonDefaults.shapes()) { label() }
                DialogActionRole.DISMISS ->
                    TextButton(onClick = action.onClick, modifier = buttonModifier, shapes = ButtonDefaults.shapes()) { label() }
            }
        }
    }
}
