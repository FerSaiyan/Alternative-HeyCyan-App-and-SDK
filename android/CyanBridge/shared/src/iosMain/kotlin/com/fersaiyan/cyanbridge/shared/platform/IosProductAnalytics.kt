package com.fersaiyan.cyanbridge.shared.platform

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.shared.analytics.SyncCensus
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.analytics_share_body
import com.fersaiyan.cyanbridge.shared.generated.resources.analytics_share_no
import com.fersaiyan.cyanbridge.shared.generated.resources.analytics_share_title
import com.fersaiyan.cyanbridge.shared.generated.resources.analytics_share_yes
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.compose.resources.stringResource
import platform.Foundation.NSBundle
import platform.Foundation.NSDate
import platform.Foundation.NSUUID
import platform.Foundation.timeIntervalSince1970

/**
 * Android AnalyticsClient.recordDailyHeartbeat on iOS: one POST /api/analytics/heartbeat per UTC day, only when the
 * app comes to the front, and only after the user chose to share ([AppPrefs.Analytics], same keys as Android). The
 * install id is the one Pro feedback already sends ([ProPrefs.Feedback.installationId]).
 */
@OptIn(kotlin.experimental.ExperimentalNativeApi::class)
internal object IosProductAnalytics {
    private const val TAG = "ProductAnalytics"
    private const val HEARTBEAT_URL = "https://cyanbridgelabs.com/api/analytics/heartbeat"
    private const val CENSUS_URL = "https://cyanbridgelabs.com/api/analytics/glasses-census"

    /** iPhones copy media over the glasses' own hotspot (the server's name for that flow). */
    private const val HOTSPOT_FLOW = "HOTSPOT"
    private const val TIMEOUT_MS = 10_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var inFlight = false
    private var snapshotInFlight = false
    private var syncCensusInFlight = false

    /** The one-time sharing question is up (other one-time dialogs wait for it). */
    var isAsking by mutableStateOf(false)
        private set

    val sharingEnabled: Boolean
        get() = AppPrefs.Analytics.sharingChoiceMade.get() && AppPrefs.Analytics.sharingEnabled.get()

    /** The app came to the front after setup: ask once, else send today's heartbeat. Main thread. */
    fun onForeground() {
        if (!AppPrefs.Analytics.sharingChoiceMade.get()) {
            isAsking = true
            return
        }
        recordDailyHeartbeat()
        flushSyncCensus()
    }

    private fun choose(share: Boolean) {
        AppPrefs.Analytics.sharingEnabled.set(share)
        AppPrefs.Analytics.sharingChoiceMade.set(true)
        isAsking = false
        PlatformLogger.i(TAG, "Analytics sharing chosen: $share")
        if (share) recordDailyHeartbeat()
    }

    /** Main thread (the day check and the in-flight flag are not shared with other threads). */
    private fun recordDailyHeartbeat() {
        if (!sharingEnabled || inFlight) return
        val today = utcDay(NSDate().timeIntervalSince1970.toLong())
        if (AppPrefs.Analytics.lastHeartbeatDay.get() == today) return
        inFlight = true
        post(HEARTBEAT_URL, "distribution", JsonPrimitive(distribution())) { ok ->
            if (ok) AppPrefs.Analytics.lastHeartbeatDay.set(today)
            inFlight = false
        }
    }

    /**
     * Android AnalyticsClient.recordGlassesSnapshot: the connected glasses' family, Bluetooth name and firmware, at
     * most once per UTC day while nothing changed. No address, email or name. Main thread.
     */
    fun recordGlassesSnapshot(snapshot: Map<String, String?>, aqcMode: Boolean) {
        if (!sharingEnabled || snapshotInFlight) return
        val json = buildJsonObject {
            snapshot.forEach { (key, value) -> value?.trim()?.takeIf { it.isNotEmpty() }?.let { put(key, it) } }
            put("aqc_mode", aqcMode)
        }
        val today = utcDay(NSDate().timeIntervalSince1970.toLong())
        val hash = json.toString().hashCode().toString()
        val census = AppPrefs.GlassesCensus
        if (census.lastSnapshotDay.get() == today && census.lastSnapshotHash.get() == hash) return
        snapshotInFlight = true
        post(CENSUS_URL, "snapshot", json) { ok ->
            if (ok) {
                census.lastSnapshotDay.set(today)
                census.lastSnapshotHash.set(hash)
            }
            snapshotInFlight = false
        }
    }

    /** Android AnalyticsClient.recordSyncAttempt: counts one media sync, then sends the queued counts. Main thread. */
    fun recordSyncAttempt(family: String, success: Boolean, stage: String, firmware: String?) {
        val key = SyncCensus.key(HOTSPOT_FLOW, family, success, hotspotFallback = false, purpose = "full_sync", stage = stage, firmware = firmware)
        // Local log only: a support report then shows every counted attempt.
        PlatformLogger.i(TAG, "Sync census: $key")
        if (!sharingEnabled) return
        val queue = AppPrefs.GlassesCensus.pendingSyncCounts
        queue.set(SyncCensus.add(queue.get(), key))
        // On the glasses' hotspot there is no internet yet: what fails now goes with the next foreground.
        flushSyncCensus()
    }

    private fun flushSyncCensus() {
        val queue = AppPrefs.GlassesCensus.pendingSyncCounts
        val sent = queue.get()
        val rows = SyncCensus.rows(sent)
        if (!sharingEnabled || syncCensusInFlight || rows.isEmpty()) return
        syncCensusInFlight = true
        post(CENSUS_URL, "sync_counts", rows) { ok ->
            if (ok) queue.set(SyncCensus.remove(queue.get(), sent))
            syncCensusInFlight = false
        }
    }

    /** Sends [value] as [field] with the installation fields; [onDone] runs on the main thread. */
    private fun post(url: String, field: String, value: JsonElement, onDone: (Boolean) -> Unit) {
        val body = buildJsonObject {
            put("installation_id", installationId())
            put("app_version", NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: "unknown")
            put("platform", "ios")
            put(field, value)
        }.toString()
        val token = runCatching { IosProAccountPlatform.apiToken() }.getOrDefault("").trim()
        val headers = buildMap {
            put("Accept", "application/json")
            if (token.isNotBlank()) put("Authorization", "Bearer $token")
        }
        scope.launch {
            // Analytics must never get in the way of the app: failures are retried on the next foreground.
            val ok = runCatching { withTimeout(TIMEOUT_MS) { PlatformHttpClient().post(url, body, headers) } }
                .onFailure { PlatformLogger.i(TAG, "Analytics not sent ($field): ${it.message}") }
                .getOrNull()?.isSuccessful == true
            launch(Dispatchers.Main) { onDone(ok) }
        }
    }

    private fun installationId(): String {
        val current = ProPrefs.Feedback.installationId.get().trim()
        if (current.isNotBlank()) return current
        return NSUUID().UUIDString.lowercase().also { ProPrefs.Feedback.installationId.set(it) }
    }

    /** debug (Xcode build), testflight (sandbox receipt) or app_store. */
    fun distribution(): String = when {
        Platform.isDebugBinary -> "debug"
        NSBundle.mainBundle.appStoreReceiptURL?.lastPathComponent == "sandboxReceipt" -> "testflight"
        else -> "app_store"
    }


    /** Android asks this in the install-reason question; iOS asks it alone. Never over another dialog. */
    @Composable
    fun Dialog(otherDialogShown: Boolean) {
        if (!isAsking || otherDialogShown) return
        AlertDialog(
            // A choice is required (as on Android): tapping outside does not close it.
            onDismissRequest = {},
            title = { Text(stringResource(Res.string.analytics_share_title)) },
            text = { Text(stringResource(Res.string.analytics_share_body)) },
            confirmButton = {
                TextButton(onClick = { choose(true) }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(Res.string.analytics_share_yes))
                }
            },
            dismissButton = {
                TextButton(onClick = { choose(false) }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(Res.string.analytics_share_no))
                }
            },
        )
    }
}

/** yyyy-MM-dd in UTC for Unix seconds (days-from-civil inverse, proleptic Gregorian), as Android's utcDay. */
internal fun utcDay(epochSeconds: Long): String {
    val z = epochSeconds.floorDiv(86_400L) + 719_468L
    val era = z.floorDiv(146_097L)
    val doe = z - era * 146_097L
    val yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val day = doy - (153 * mp + 2) / 5 + 1
    val month = if (mp < 10) mp + 3 else mp - 9
    val year = yoe + era * 400 + if (month <= 2) 1 else 0
    return "${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"
}
