package com.fersaiyan.cyanbridge.plugins.settings

import android.content.Context
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.plugins.PluginSessions

/**
 * "Keep running until I stop it": off (the default), the plugin stops by itself after
 * [PluginSessions.DEFAULT_LIMIT_MINUTES] and says so. [nameRes] is its spoken name, [stop] stops it.
 */
@Composable
internal fun KeepRunningRow(pluginId: String, nameRes: Int, stop: (Context) -> Unit) {
    val context = LocalContext.current
    var keep by remember { mutableStateOf(PluginSessions.keepRunning(context, pluginId)) }
    PluginSwitchRow(
        label = stringResource(R.string.plugin_keep_running_label),
        checked = keep,
        onCheckedChange = {
            keep = it
            PluginSessions.setKeepRunning(context, pluginId, it, nameRes, stop)
        },
    )
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        if (keep) stringResource(R.string.plugin_keep_running_on_hint)
        else stringResource(R.string.plugin_keep_running_off_hint, PluginSessions.DEFAULT_LIMIT_MINUTES),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
