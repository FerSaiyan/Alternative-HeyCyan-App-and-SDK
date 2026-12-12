package com.fersaiyan.cyanbridge.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.ComponentDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.ai.router.AiProviderPrefs
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.ui.appearance.AppearancePreferences
import com.fersaiyan.cyanbridge.ui.appearance.rememberAppearanceSettings
import com.fersaiyan.cyanbridge.ui.theme.CyanBridgeTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object VersionUpdateChecker {

    private const val CHECK_INTERVAL_HOURS = 6
    private const val PLAY_STORE_FALLBACK_URL = "https://play.google.com/store/apps/details?id=com.fersaiyan.cyanbridge"

    fun checkForUpdates(context: Context) {
        val lastCheck = AppPrefs.VersionCheck.lastCheckTime[context]
        val currentTime = System.currentTimeMillis()
        val hoursSinceLastCheck = (currentTime - lastCheck) / (1000 * 60 * 60)

        if (hoursSinceLastCheck < CHECK_INTERVAL_HOURS && lastCheck > 0) {
            return
        }

        AppPrefs.VersionCheck.lastCheckTime[context] = currentTime

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val relayUrl = AiProviderPrefs.getRelayBaseUrl(context)
                val url = java.net.URL("$relayUrl/version/latest?lang=${updateLanguage(context)}")
                val connection = url.openConnection() as java.net.HttpURLConnection
                connection.requestMethod = "GET"
                connection.connectTimeout = 5000
                connection.readTimeout = 5000

                if (connection.responseCode == 200) {
                    val response = connection.inputStream.bufferedReader().readText()
                    val json = org.json.JSONObject(response)
                    val latestVersion = json.optString("version", "")
                    val downloadUrl = json.optString("download_url", "")
                    val playStoreUrl = json.optString("play_store_url", "").ifBlank {
                        json.optString("playStoreUrl", "")
                    }.ifBlank { downloadUrl }
                    val githubUrl = json.optString("github_url", "").ifBlank {
                        json.optString("githubUrl", "")
                    }
                    val highlights = parseHighlights(json)

                    withContext(Dispatchers.Main) {
                        if (latestVersion.isNotBlank()) {
                            checkAndShowUpdateDialog(context, latestVersion, playStoreUrl, githubUrl, highlights)
                        }
                    }
                }
                connection.disconnect()
            } catch (e: Exception) {
                // Silently fail - version check is not critical
            }
        }
    }

    private fun checkAndShowUpdateDialog(
        context: Context,
        latestVersion: String,
        playStoreUrl: String,
        githubUrl: String,
        highlights: List<String>,
    ) {
        val currentVersion = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (e: Exception) {
            ""
        }

        val remindedVersion = AppPrefs.VersionCheck.remindedVersion[context]

        if (shouldOfferUpdate(latestVersion, currentVersion, remindedVersion)) {
            showUpdateDialog(context, latestVersion, playStoreUrl, githubUrl, highlights)
        }
    }

    /** The website localizes the highlights for these; any other app language asks for English. */
    private val HIGHLIGHT_LANGUAGES = setOf("en", "pt", "es", "de", "fr", "it", "zh", "ko", "ru")

    /** The language the app shows (its own setting, else the system's), as `lang` for /version/latest. */
    internal fun updateLanguage(context: Context): String {
        val language = context.resources.configuration.locales[0]?.language.orEmpty().lowercase()
        return if (language in HIGHLIGHT_LANGUAGES) language else "en"
    }

    /** The release's short highlights (already localized by the website); at most [MAX_HIGHLIGHTS], blanks dropped. */
    internal fun parseHighlights(json: org.json.JSONObject): List<String> {
        val array = json.optJSONArray("highlights") ?: return emptyList()
        return (0 until array.length())
            .mapNotNull { index -> (array.opt(index) as? String)?.trim()?.takeIf { it.isNotEmpty() } }
            .take(MAX_HIGHLIGHTS)
    }

    private const val MAX_HIGHLIGHTS = 5

    /**
     * Only a strictly newer release is offered: a build ahead of the server's latest (2.5.0 before its release is
     * published, debug builds) must not be told to "update" to an older one. Numeric parts only ("2.5.0-debug" is
     * 2.5.0); nothing is offered when either version is unreadable, or for the release the user already postponed.
     */
    internal fun shouldOfferUpdate(latestVersion: String, currentVersion: String, remindedVersion: String?): Boolean {
        if (latestVersion.isBlank() || latestVersion == remindedVersion) return false
        val latest = numericVersion(latestVersion) ?: return false
        val current = numericVersion(currentVersion) ?: return false
        return com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyFirmwareRules.compareVersions(latest, current) > 0
    }

    private fun numericVersion(version: String): String? = Regex("""^\d+(\.\d+)*""").find(version.trim())?.value

    fun showUpdateDialog(
        context: Context,
        latestVersion: String,
        playStoreUrl: String,
        githubUrl: String = "",
        highlights: List<String> = emptyList(),
    ) {
        val activity = context as? Activity ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        val currentVersion = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "Unknown"
        } catch (e: Exception) {
            "Unknown"
        }

        // Compose requires lifecycle, saved-state, and back-press owners on the
        // dialog's decor view. A platform Dialog does not install those owners.
        val dialog = ComponentDialog(activity)
        dialog.setContentView(
            ComposeView(activity).apply {
                setContent {
                    val appearance by rememberAppearanceSettings(AppearancePreferences(activity))
                    CyanBridgeTheme(appearance) {
                        VersionUpdateDialogContent(
                            currentVersion = currentVersion,
                            latestVersion = latestVersion,
                            highlights = highlights,
                            onPlayStore = {
                                val target = playStoreUrl.ifBlank {
                                    "https://play.google.com/store/apps/details?id=com.fersaiyan.cyanbridge"
                                }
                                dialog.dismiss()
                                // The rate popup first when it is due; every way out of it opens the store.
                                RatePrompt.beforePlayStore(activity, latestVersion) { openPlayStore(context, target) }
                            },
                            onDownload = {
                                try {
                                    val url = githubUrl.ifBlank {
                                        playStoreUrl.ifBlank {
                                            "https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/releases"
                                        }
                                    }
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    })
                                } catch (_: Exception) {
                                    Toast.makeText(context, context.getString(R.string.compose_update_open_link_failed), Toast.LENGTH_SHORT).show()
                                }
                                dialog.dismiss()
                            },
                            onLater = {
                                AppPrefs.VersionCheck.remindedVersion[context] = latestVersion
                                dialog.dismiss()
                            },
                        )
                    }
                }
            },
        )
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun openPlayStore(context: Context, url: String) {
        // Prefer the Play Store app via market://, fall back to https.
        val httpsUrl = if (url.startsWith("http")) url else PLAY_STORE_FALLBACK_URL
        val marketUrl = when {
            httpsUrl.contains("play.google.com/store/apps/details") -> {
                val id = Uri.parse(httpsUrl).getQueryParameter("id") ?: "com.fersaiyan.cyanbridge"
                "market://details?id=$id"
            }
            httpsUrl.startsWith("market://") -> httpsUrl
            else -> null
        }
        // Try market:// first, then https://
        if (marketUrl != null) {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(marketUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
                return
            } catch (_: Exception) { /* fall through to https */ }
        }
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(httpsUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {
            Toast.makeText(context, context.getString(R.string.compose_update_open_link_failed), Toast.LENGTH_SHORT).show()
        }
    }

    /** "What's new in {version}" and the release's highlights, one check-marked line each; the list scrolls. */
    @Composable
    private fun ReleaseHighlights(version: String, highlights: List<String>) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    stringResource(R.string.update_whats_new, version),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { heading() },
                )
                Column(
                    modifier = Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    highlights.forEach { line ->
                        Row(verticalAlignment = Alignment.Top) {
                            Icon(
                                Icons.Rounded.CheckCircle,
                                // Decorative: each line is read as its own text.
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = 1.dp).size(18.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun VersionUpdateDialogContent(
        currentVersion: String,
        latestVersion: String,
        highlights: List<String>,
        onPlayStore: () -> Unit,
        onDownload: () -> Unit,
        onLater: () -> Unit,
    ) {
        Card(modifier = Modifier.padding(24.dp).fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                 Text(stringResource(R.string.compose_update_available), style = MaterialTheme.typography.titleLarge)
                Text(
                    stringResource(R.string.compose_update_version_summary, currentVersion, latestVersion),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (highlights.isNotEmpty()) ReleaseHighlights(latestVersion, highlights)
                FilledTonalButton(onClick = onPlayStore, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.compose_update_get_play_store))
                }
                OutlinedButton(onClick = onDownload, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.compose_update_download_github))
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    OutlinedButton(onClick = onLater, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.compose_update_later)) }
                }
            }
        }
    }
}
