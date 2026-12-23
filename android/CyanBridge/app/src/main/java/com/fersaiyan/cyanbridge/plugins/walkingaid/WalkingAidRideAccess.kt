package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.bridge.notifications.NotificationForwarderService
import kotlinx.coroutines.delay

/**
 * Notification access for ride help: Walking Aid reads the plate, car and colour from the Uber/99 notification
 * (RideNotificationPlate) only when CyanBridge's notification listener is allowed, so settings show the state and ask
 * for it. Everything else in Walking Aid works without it.
 */
internal object WalkingAidRideAccess {
    fun granted(context: Context): Boolean = NotificationForwarderService.isListenerBound(context)

    /** Whether there is something to offer: the reader is on and the ride apps' notifications are not allowed yet. */
    fun canOffer(context: Context): Boolean = WalkingAidPreferences.isSignReaderEnabled(context) && !granted(context)

    /** Opens the system page for CyanBridge's notification listener (its own toggle on Android 11+); false when none opened. */
    fun open(context: Context): Boolean {
        val component = ComponentName(context, NotificationForwarderService::class.java)
        val detail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString())
        } else null
        val intents = listOfNotNull(detail, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        return intents.any { runCatching { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess }
    }
}

/**
 * Under "read bus signs and find my ride": whether ride notifications can be read, with a button to allow them.
 * Turning ride help on without access opens the same explanation as a dialog.
 */
@Composable
internal fun WalkingAidRideAccessRow(signReaderEnabled: Boolean) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(WalkingAidRideAccess.granted(context)) }
    var dialog by remember { mutableStateOf(false) }
    var wasEnabled by remember { mutableStateOf(signReaderEnabled) }
    LaunchedEffect(signReaderEnabled) {
        // Only when the wearer turns ride and bus help on, not every time the screen opens.
        if (signReaderEnabled && !wasEnabled && !WalkingAidRideAccess.granted(context)) dialog = true
        wasEnabled = signReaderEnabled
    }
    if (!signReaderEnabled) return
    // Settings is a separate screen: refresh when the wearer comes back.
    LaunchedEffect(Unit) {
        while (true) {
            granted = WalkingAidRideAccess.granted(context)
            delay(1_000)
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.walking_aid_ride_access_row))
            Text(
                stringResource(if (granted) R.string.walking_aid_ride_access_on else R.string.walking_aid_ride_access_off),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!granted) {
            TextButton(onClick = { WalkingAidRideAccess.open(context) }) {
                Text(stringResource(R.string.walking_aid_ride_access_allow))
            }
        }
    }
    if (dialog && !granted) {
        AlertDialog(
            onDismissRequest = { dialog = false },
            title = { Text(stringResource(R.string.walking_aid_ride_access_title)) },
            text = { Text(stringResource(R.string.walking_aid_ride_access_message)) },
            confirmButton = {
                TextButton(onClick = { dialog = false; WalkingAidRideAccess.open(context) }) {
                    Text(stringResource(R.string.walking_aid_ride_access_allow))
                }
            },
            dismissButton = {
                TextButton(onClick = { dialog = false }) { Text(stringResource(R.string.walking_aid_ride_access_later)) }
            },
        )
    }
}
