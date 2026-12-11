package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettingsViewModel

/**
 * Installs from 2.5.1 and older have only YOLO11n. Owner, 2026-12-04: YOLOX is the default for new installs; existing
 * installs keep YOLO11n (no silent switch, no files deleted) and are offered YOLOX once in a popup. "Not now" (or back)
 * is remembered for this model id (WalkingAidModelOffers); the settings card keeps its download button.
 */
internal object WalkingAidDetectorUpgrade {
    /** Not offered twice in one run while the first answer is still pending. */
    @Volatile var offeredThisRun = false

    /** True while the popup is on screen: the depth popup waits for it (one popup at a time). */
    var showing by mutableStateOf(false)

    fun needed(context: Context): Boolean {
        val yolox = WalkingAidModelCatalog.defaultDetector
        if (WalkingAidModelInstaller.isInstalled(context, yolox)) return false
        if (WalkingAidModelOffers.declined(context, yolox.id)) return false
        val legacy = WalkingAidModelCatalog.legacyDetector.expectedFilename
        return WalkingAidModelInstaller.isInstalled(context, WalkingAidModelCatalog.legacyDetector) ||
            context.getExternalFilesDir(null)?.let { java.io.File(it, legacy).isFile } == true
    }
}

@Composable
internal fun WalkingAidDetectorUpgradeDialog(vm: WalkingAidSettingsViewModel) {
    val context = LocalContext.current
    var show by remember { mutableStateOf(!WalkingAidDetectorUpgrade.offeredThisRun && WalkingAidDetectorUpgrade.needed(context)) }
    if (!show) return
    WalkingAidDetectorUpgrade.offeredThisRun = true
    // Composed before the depth popup's call site, which reads this (no backwards write).
    if (!WalkingAidDetectorUpgrade.showing) WalkingAidDetectorUpgrade.showing = true
    DisposableEffect(Unit) { onDispose { WalkingAidDetectorUpgrade.showing = false } }
    val entry = WalkingAidModelCatalog.defaultDetector
    val megabytes = ((entry.sizeBytes + 999_999) / 1_000_000).toInt()
    fun close(decline: Boolean) {
        show = false
        WalkingAidDetectorUpgrade.showing = false
        if (decline) WalkingAidModelOffers.decline(context, entry.id)
    }
    AlertDialog(
        onDismissRequest = { close(decline = true) },
        title = { Text(stringResource(R.string.walking_aid_detector_upgrade_title)) },
        text = { Text(stringResource(R.string.walking_aid_detector_upgrade_message, megabytes)) },
        confirmButton = {
            // The shared detector download: its progress shows at the top of the screen and in a notification.
            TextButton(onClick = { close(decline = false); WalkingAidDetectorDownload.start(context) }) {
                Text(stringResource(R.string.walking_aid_depth_upgrade_download))
            }
        },
        dismissButton = {
            TextButton(onClick = { close(decline = true) }) {
                Text(stringResource(R.string.walking_aid_ride_access_later))
            }
        },
    )
}
