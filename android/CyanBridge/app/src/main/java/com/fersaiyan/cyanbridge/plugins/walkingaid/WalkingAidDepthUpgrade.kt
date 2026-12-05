package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.WalkingAidDepthEstimator
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettingsViewModel
import java.io.File

/**
 * Installs from before 2.5.2 may only have the old depth file (Depth Anything 3 at 896x504, CPU only, which live video
 * no longer runs). Owner, 2026-12-03: offer the new file in a popup instead of switching anyone over silently. Shown
 * once: "Not now" (or back) is remembered for this model version (WalkingAidModelOffers); the settings card keeps its
 * download button.
 */
internal object WalkingAidDepthUpgrade {
    /** Not offered twice in one run while the first answer is still pending. */
    @Volatile var offeredThisRun = false

    fun needed(context: Context): Boolean {
        if (WalkingAidPreferences.getMode(context) != WalkingAidMode.WALKING || !WalkingAidPreferences.isDepthEnabled(context)) return false
        if (WalkingAidModelInstaller.isInstalled(context, WalkingAidModelCatalog.depth)) return false
        if (WalkingAidModelOffers.declined(context, WalkingAidModelCatalog.depth.id)) return false
        return listOf(WalkingAidDepthEstimator.LEGACY_DA3, WalkingAidDepthEstimator.LEGACY_DA2).any { name ->
            File(context.filesDir, name).isFile || context.getExternalFilesDir(null)?.let { File(it, name).isFile } == true
        }
    }
}

@Composable
internal fun WalkingAidDepthUpgradeDialog(vm: WalkingAidSettingsViewModel) {
    val context = LocalContext.current
    var show by remember { mutableStateOf(!WalkingAidDepthUpgrade.offeredThisRun && WalkingAidDepthUpgrade.needed(context)) }
    if (!show) return
    WalkingAidDepthUpgrade.offeredThisRun = true
    val entry = WalkingAidModelCatalog.depth
    val megabytes = ((entry.sizeBytes + 999_999) / 1_000_000).toInt()
    AlertDialog(
        onDismissRequest = { show = false; WalkingAidModelOffers.decline(context, entry.id) },
        title = { Text(stringResource(R.string.walking_aid_depth_upgrade_title)) },
        text = { Text(stringResource(R.string.walking_aid_depth_upgrade_message, megabytes)) },
        confirmButton = {
            TextButton(onClick = { show = false; vm.onDownloadModel(entry.id, entry.displayName) }) {
                Text(stringResource(R.string.walking_aid_depth_upgrade_download))
            }
        },
        dismissButton = {
            TextButton(onClick = { show = false; WalkingAidModelOffers.decline(context, entry.id) }) {
                Text(stringResource(R.string.walking_aid_ride_access_later))
            }
        },
    )
}
