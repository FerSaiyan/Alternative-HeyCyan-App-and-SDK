package com.fersaiyan.cyanbridge.shared.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.fersaiyan.cyanbridge.shared.analytics.SyncCensus
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.shared.analytics.UsageHost
import com.fersaiyan.cyanbridge.shared.analytics.UsageOutcome
import com.fersaiyan.cyanbridge.shared.analytics.UsageRecorder
import com.fersaiyan.cyanbridge.shared.analytics.utcDay
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs
import com.fersaiyan.cyanbridge.shared.ui.onboarding.AcquisitionReasonScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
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
    private const val ACQUISITION_URL = "https://cyanbridgelabs.com/api/analytics/acquisition"
    private const val CENSUS_URL = "https://cyanbridgelabs.com/api/analytics/glasses-census"

    /** iPhones copy media over the glasses' own hotspot (the server's name for that flow). */
    private const val HOTSPOT_FLOW = "HOTSPOT"
    private const val TIMEOUT_MS = 10_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var inFlight = false
    private var acquisitionInFlight = false
    private var snapshotInFlight = false
    private var syncCensusInFlight = false

    /** The one-time "What brought you" window is up (other one-time dialogs wait for it). */
    var isAsking by mutableStateOf(false)
        private set

    val sharingEnabled: Boolean
        get() = AppPrefs.Analytics.sharingChoiceMade.get() && AppPrefs.Analytics.sharingEnabled.get()

    /** The app came to the front after setup: ask once, else send today's heartbeat. Main thread. */
    fun onForeground() {
        // People who answered the sharing question of an earlier version keep that answer and are not asked again.
        if (!AppPrefs.Analytics.sharingChoiceMade.get()) {
            isAsking = true
            return
        }
        UsageAnalytics.recorder?.onForeground()
        recordDailyHeartbeat()
        flushSyncCensus()
        flushAcquisition()
    }

    /** Android AcquisitionReasonDialog: either button saves the switch; Continue also queues the answer. Main thread. */
    private fun answer(share: Boolean, reasons: JsonObject?) {
        AppPrefs.Analytics.sharingEnabled.set(share)
        AppPrefs.Analytics.sharingChoiceMade.set(true)
        AppPrefs.Analytics.acquisitionComplete.set(true)
        reasons?.let { AppPrefs.Analytics.pendingAcquisition.set(it.toString()) }
        isAsking = false
        PlatformLogger.i(TAG, "Analytics sharing chosen: $share")
        UsageAnalytics.recorder?.onSharingChosen()
        recordDailyHeartbeat()
        flushAcquisition()
    }

    /** Android AnalyticsClient.flushPendingAcquisition: the answer stays queued until the website has it. Main thread. */
    private fun flushAcquisition() {
        val pending = AppPrefs.Analytics.pendingAcquisition.get()
        if (pending.isBlank() || acquisitionInFlight) return
        val reasons = runCatching { Json.parseToJsonElement(pending).jsonObject }.getOrNull() ?: return
        acquisitionInFlight = true
        post(ACQUISITION_URL, reasons) { ok ->
            if (ok) AppPrefs.Analytics.pendingAcquisition.set("")
            acquisitionInFlight = false
        }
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
        UsageAnalytics.recorder?.record(UsageFeature.MEDIA_SYNC, if (success) UsageOutcome.SUCCESS else UsageOutcome.FAILURE, family, stage)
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

    private fun post(url: String, field: String, value: JsonElement, onDone: (Boolean) -> Unit) =
        post(url, buildJsonObject { put(field, value) }, onDone)

    /** Sends [fields] with the installation fields; [onDone] runs on the main thread. */
    private fun post(url: String, fields: JsonObject, onDone: (Boolean) -> Unit) {
        val body = buildJsonObject {
            put("installation_id", installationId())
            put("app_version", appVersionName())
            put("platform", "ios")
            fields.forEach { (key, value) -> put(key, value) }
        }.toString()
        val token = runCatching { IosProAccountPlatform.apiToken() }.getOrDefault("").trim()
        val headers = buildMap {
            put("Accept", "application/json")
            if (token.isNotBlank()) put("Authorization", "Bearer $token")
        }
        scope.launch {
            // Analytics must never get in the way of the app: failures are retried on the next foreground.
            val ok = runCatching { withTimeout(TIMEOUT_MS) { PlatformHttpClient().post(url, body, headers) } }
                .onFailure { PlatformLogger.i(TAG, "Analytics not sent (${fields.keys.first()}): ${it.message}") }
                .getOrNull()?.isSuccessful == true
            launch(Dispatchers.Main) { onDone(ok) }
        }
    }

    private fun appVersionName(): String =
        NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: "unknown"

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

    /** Starts the anonymous usage counts ([UsageRecorder]); called before the first screen. */
    fun installUsage() {
        if (UsageAnalytics.recorder != null) return
        UsageAnalytics.recorder = UsageRecorder(AppPrefs.Analytics.store(), UsageHostIos, scope, ::platformCurrentTimeMillis)
    }

    private object UsageHostIos : UsageHost {
        override val platform = "ios"
        override val appVersion: String get() = appVersionName()
        override val distribution: String get() = distribution()

        override fun installationId(): String = IosProductAnalytics.installationId()

        /** iOS does not tell apps about the screen; a question while the app is not in front is the same case. */
        override fun screenOff(): Boolean = IosBackgroundExecution.isInBackground

        /** Without the Pro token: these counts are never linked to an account. */
        override suspend fun send(body: String): Boolean = withTimeout(TIMEOUT_MS) {
            PlatformHttpClient().post(UsageAnalytics.URL, body, mapOf("Accept" to "application/json"))
        }.isSuccessful
    }

    /** Android's "What brought you to CyanBridge?" window, after setup. Never over another dialog. */
    @Composable
    fun Dialog(otherDialogShown: Boolean) {
        if (!isAsking || otherDialogShown) return
        Dialog(
            // Closed with its own buttons only.
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false),
        ) {
            AcquisitionReasonScreen(
                onSubmit = { primary, secondary, other, share ->
                    answer(
                        share,
                        buildJsonObject {
                            put("primary_reason", primary)
                            put("secondary_reasons", JsonArray(secondary.map(::JsonPrimitive)))
                            put("other_text", other?.trim().orEmpty())
                        },
                    )
                },
                onSkip = { share -> answer(share, reasons = null) },
            )
        }
    }
}
