package com.fersaiyan.cyanbridge.analytics

import android.content.Context
import android.os.Build
import android.util.Log
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.agent.ProSubscriptionServerPrefs
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.glasses.GlassesWifiChipInfo
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCensus
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs.GlassesCensus
import com.fersaiyan.cyanbridge.shared.prefs.edit
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.ui.MyApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

object AnalyticsClient {
    private const val TAG = "ProductAnalytics"
    private const val SERVICE_BASE_URL = "https://cyanbridgelabs.com"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 8_000
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val heartbeatInFlight = AtomicBoolean(false)
    private val acquisitionInFlight = AtomicBoolean(false)
    private val glassesSnapshotInFlight = AtomicBoolean(false)
    private val syncCensusInFlight = AtomicBoolean(false)
    private val syncCountsLock = Any()
    private val firmwareCensusInFlight = AtomicBoolean(false)
    private val firmwareCountsLock = Any()
    private const val CENSUS_PATH = "/api/analytics/glasses-census"

    fun recordDailyHeartbeat(context: Context) {
        val appContext = context.applicationContext
        // A submitted survey is independent of the optional daily heartbeat preference.
        flushPendingAcquisition(appContext)
        if (!AnalyticsPreferences.isSharingEnabled(appContext)) return
        val today = utcDay()
        if (AnalyticsPreferences.getLastHeartbeatDay(appContext) == today) {
            flushPendingAcquisition(appContext)
            return
        }
        if (!heartbeatInFlight.compareAndSet(false, true)) return

        scope.launch {
            try {
                val body = JSONObject()
                    .put("installation_id", InstallationIdentity.getOrCreate(appContext))
                    .put("app_version", BuildConfig.VERSION_NAME)
                    .put("platform", "android")
                    .put("distribution", distribution(appContext))
                val responseCode = postJson(appContext, "/api/analytics/heartbeat", body)
                if (responseCode in 200..299) {
                    AnalyticsPreferences.setLastHeartbeatDay(appContext, today)
                }
            } catch (_: Exception) {
                // Analytics must never interfere with app startup or local-first features.
            } finally {
                heartbeatInFlight.set(false)
                flushPendingAcquisition(appContext)
            }
        }
    }

    fun queueAcquisitionResponse(
        context: Context,
        primaryReason: String,
        secondaryReasons: Collection<String>,
        otherText: String?,
    ) {
        val appContext = context.applicationContext
        val pending = JSONObject()
            .put("installation_id", InstallationIdentity.getOrCreate(appContext))
            .put("primary_reason", primaryReason)
            .put("secondary_reasons", JSONArray(secondaryReasons.distinct().take(2)))
            .put("other_text", otherText?.trim().orEmpty().take(500))
        AnalyticsPreferences.setPendingAcquisition(appContext, pending.toString())
        AnalyticsPreferences.markAcquisitionComplete(appContext)
        flushPendingAcquisition(appContext)
    }

    fun skipAcquisition(context: Context) {
        AnalyticsPreferences.markAcquisitionComplete(context.applicationContext)
    }

    fun flushPendingAcquisition(context: Context) {
        val appContext = context.applicationContext
        val pending = AnalyticsPreferences.getPendingAcquisition(appContext)
        if (pending.isBlank() || !acquisitionInFlight.compareAndSet(false, true)) return

        scope.launch {
            try {
                val payload = JSONObject(pending)
                val responseCode = postJson(appContext, "/api/analytics/acquisition", payload)
                if (responseCode in 200..299) {
                    AnalyticsPreferences.setPendingAcquisition(appContext, null)
                }
            } catch (error: Exception) {
                // Keep the queued response for a later foreground session.
                Log.w(TAG, "Acquisition delivery failed; response remains queued", error)
            } finally {
                acquisitionInFlight.set(false)
            }
        }
    }

    /**
     * Anonymous glasses usage census: the last selected/connected glasses' family, Bluetooth name
     * and BLE/Wi-Fi firmware. Opt-out respected ([AnalyticsPreferences.isSharingEnabled]); deduped by
     * content hash and sent at most once per UTC day, like the heartbeat. No MAC, email or name.
     * See docs/GLASSES_CENSUS.md on the website.
     */
    fun recordGlassesSnapshot(context: Context) {
        val appContext = context.applicationContext
        if (!AnalyticsPreferences.isSharingEnabled(appContext)) return
        val profile = DeviceProfileStore.loadLastSelected(appContext) ?: return
        val app = runCatching { MyApplication.getInstance() }.getOrNull()

        val snapshot = JSONObject()
            .put("family", profile.selectedClass.name)
            .put("selected_class", profile.selectedClass.name)
            .put("detected_class", profile.detectedClass.name)
            .put("aqc_mode", DeviceProfileStore.isAqcMode(appContext, profile.macAddress))
            .putOpt("ble_name", profile.advertisedName.cleanField())
            .putOpt("ble_firmware", app?.firmwareVersion.cleanField())
            .putOpt("ble_hardware", app?.hardwareVersion.cleanField())
            .putOpt("wifi_firmware", GlassesWifiChipInfo.firmwareVersion.cleanField())
            .putOpt("wifi_hardware", GlassesWifiChipInfo.hardwareVersion.cleanField())

        val today = utcDay()
        val hash = snapshot.toString().hashCode().toString()
        if (GlassesCensus.lastSnapshotDay[appContext] == today && GlassesCensus.lastSnapshotHash[appContext] == hash) {
            return
        }
        if (!glassesSnapshotInFlight.compareAndSet(false, true)) return

        scope.launch {
            try {
                val body = JSONObject()
                    .put("installation_id", InstallationIdentity.getOrCreate(appContext))
                    .put("app_version", BuildConfig.VERSION_NAME)
                    .put("platform", "android")
                    .put("snapshot", snapshot)
                if (postJson(appContext, CENSUS_PATH, body) in 200..299) {
                    GlassesCensus.edit(appContext) {
                        this[GlassesCensus.lastSnapshotDay] = today
                        this[GlassesCensus.lastSnapshotHash] = hash
                    }
                }
            } catch (_: Exception) {
                // Analytics must never interfere with the app; the snapshot retries next session.
            } finally {
                glassesSnapshotInFlight.set(false)
            }
        }
    }

    /**
     * Count one media-sync attempt for the flow/outcome census. Increments a local batch (keyed by
     * flow + family + outcome + fallback + purpose + stage + glasses BLE [firmware]) and then tries to upload it.
     * Opt-out respected. The server stores it with this install's hashed id, like the snapshot.
     *
     * [hotspotFallback]: on a HOTSPOT row, the attempt was the automatic fallback; on a Wi-Fi Direct failure row,
     * that attempt handed over to the hotspot. [purpose] is `full_sync` or `image_question`; [stage] is a short
     * lower-case failure-stage token (empty for successes).
     */
    fun recordSyncAttempt(
        context: Context,
        flow: String,
        family: String,
        success: Boolean,
        hotspotFallback: Boolean,
        purpose: String = "",
        stage: String = "",
        firmware: String? = null,
    ) {
        val appContext = context.applicationContext
        val outcome = if (success) "success" else "failure"
        val cleanStage = censusToken(stage)
        val cleanPurpose = censusToken(purpose)
        val firmwareField = firmware.cleanField()?.replace("|", "/")?.take(64).orEmpty()
        val key = "$flow|$family|$outcome|${if (hotspotFallback) 1 else 0}|$cleanPurpose|$cleanStage|$firmwareField"
        // Local log only (nothing leaves the phone here): lets support logs and test rigs see each counted attempt.
        Log.i(TAG, "Sync census: $key")
        if (!AnalyticsPreferences.isSharingEnabled(appContext)) return
        synchronized(syncCountsLock) {
            val counts = parseCounts(GlassesCensus.pendingSyncCounts[appContext])
            counts.put(key, counts.optInt(key, 0) + 1)
            GlassesCensus.pendingSyncCounts[appContext] = counts.toString()
        }
        flushSyncCensus(appContext)
    }

    /** Upload the batched media-sync counts, if any; clears exactly what was sent on success. */
    fun flushSyncCensus(context: Context) {
        val appContext = context.applicationContext
        if (!AnalyticsPreferences.isSharingEnabled(appContext)) return
        val sent = synchronized(syncCountsLock) { parseCounts(GlassesCensus.pendingSyncCounts[appContext]) }
        if (sent.length() == 0) return
        if (!syncCensusInFlight.compareAndSet(false, true)) return

        scope.launch {
            try {
                val countsArray = JSONArray()
                sent.keys().forEach { key ->
                    val parsed = parseSyncCountKey(key) ?: return@forEach
                    val row = JSONObject()
                        .put("flow", parsed.flow)
                        .put("family", parsed.family)
                        .put("outcome", parsed.outcome)
                        .put("hotspot_fallback", parsed.hotspotFallback)
                        .put("count", sent.optInt(key, 0))
                    if (parsed.purpose.isNotEmpty()) row.put("purpose", parsed.purpose)
                    if (parsed.stage.isNotEmpty()) row.put("stage", parsed.stage)
                    if (parsed.firmware.isNotEmpty()) row.put("firmware", parsed.firmware)
                    countsArray.put(row)
                }
                if (countsArray.length() == 0) return@launch
                val body = JSONObject()
                    .put("installation_id", InstallationIdentity.getOrCreate(appContext))
                    .put("app_version", BuildConfig.VERSION_NAME)
                    .put("platform", "android")
                    .put("sync_counts", countsArray)
                if (postJson(appContext, CENSUS_PATH, body) in 200..299) {
                    // Subtract only what we uploaded; counts added mid-flight stay queued.
                    synchronized(syncCountsLock) {
                        val latest = parseCounts(GlassesCensus.pendingSyncCounts[appContext])
                        sent.keys().forEach { key ->
                            val remaining = latest.optInt(key, 0) - sent.optInt(key, 0)
                            if (remaining > 0) latest.put(key, remaining) else latest.remove(key)
                        }
                        GlassesCensus.pendingSyncCounts[appContext] = latest.toString()
                    }
                }
            } catch (_: Exception) {
                // Keep the queued counts for a later session.
            } finally {
                syncCensusInFlight.set(false)
            }
        }
    }

    /**
     * Count one firmware-update census event. [phase] is [FirmwareCensus.PHASE_UPDATE] (did the OTA
     * finish) or [FirmwareCensus.PHASE_RECONNECT] (did the glasses come back on the new build);
     * [outcome] is [FirmwareCensus.OUTCOME_SUCCESS]/[FirmwareCensus.OUTCOME_FAILURE]. Keyed only by
     * non-identifying version strings — no MAC or name. Opt-out respected.
     */
    fun recordFirmwareAttempt(
        context: Context,
        base: String,
        target: String,
        phase: String,
        outcome: String,
        family: String = FirmwareCensus.FAMILY_HEYCYAN,
    ) {
        val appContext = context.applicationContext
        if (!AnalyticsPreferences.isSharingEnabled(appContext)) return
        val key = FirmwareCensus.countKey(family, base, target, phase, outcome)
        synchronized(firmwareCountsLock) {
            val counts = parseCounts(GlassesCensus.pendingFirmwareCounts[appContext])
            counts.put(key, counts.optInt(key, 0) + 1)
            GlassesCensus.pendingFirmwareCounts[appContext] = counts.toString()
        }
        flushFirmwareCensus(appContext)
    }

    /** Upload the batched firmware-update counts, if any; clears exactly what was sent on success. */
    fun flushFirmwareCensus(context: Context) {
        val appContext = context.applicationContext
        if (!AnalyticsPreferences.isSharingEnabled(appContext)) return
        val sent = synchronized(firmwareCountsLock) { parseCounts(GlassesCensus.pendingFirmwareCounts[appContext]) }
        if (sent.length() == 0) return
        if (!firmwareCensusInFlight.compareAndSet(false, true)) return

        scope.launch {
            try {
                val countsArray = JSONArray()
                sent.keys().forEach { key ->
                    FirmwareCensus.parseCountKey(key)?.let { fields ->
                        countsArray.put(
                            JSONObject()
                                .put("family", fields.family)
                                .put("base", fields.base)
                                .put("target", fields.target)
                                .put("phase", fields.phase)
                                .put("outcome", fields.outcome)
                                .put("count", sent.optInt(key, 0)),
                        )
                    }
                }
                if (countsArray.length() == 0) return@launch
                val body = JSONObject()
                    .put("installation_id", InstallationIdentity.getOrCreate(appContext))
                    .put("app_version", BuildConfig.VERSION_NAME)
                    .put("platform", "android")
                    .put("firmware_counts", countsArray)
                if (postJson(appContext, CENSUS_PATH, body) in 200..299) {
                    // Subtract only what we uploaded; counts added mid-flight stay queued.
                    synchronized(firmwareCountsLock) {
                        val latest = parseCounts(GlassesCensus.pendingFirmwareCounts[appContext])
                        sent.keys().forEach { key ->
                            val remaining = latest.optInt(key, 0) - sent.optInt(key, 0)
                            if (remaining > 0) latest.put(key, remaining) else latest.remove(key)
                        }
                        GlassesCensus.pendingFirmwareCounts[appContext] = latest.toString()
                    }
                }
            } catch (_: Exception) {
                // Keep the queued counts for a later session.
            } finally {
                firmwareCensusInFlight.set(false)
            }
        }
    }

    internal data class SyncCountKey(
        val flow: String,
        val family: String,
        val outcome: String,
        val hotspotFallback: Boolean,
        val purpose: String,
        val stage: String,
        /** The glasses' BLE firmware when the sync ran ("" when unknown). */
        val firmware: String,
    )

    /**
     * A queued counter key: 7 parts since 2.6.1 (purpose, stage, firmware); 4 parts were queued by 2.6.0 and 6 by
     * 2.6.1 development builds (no firmware); anything else is null.
     */
    internal fun parseSyncCountKey(key: String): SyncCountKey? {
        val parts = key.split("|")
        if (parts.size != 4 && parts.size != 6 && parts.size != 7) return null
        return SyncCountKey(
            flow = parts[0],
            family = parts[1],
            outcome = parts[2],
            hotspotFallback = parts[3] == "1",
            purpose = parts.getOrNull(4).orEmpty(),
            stage = parts.getOrNull(5).orEmpty(),
            firmware = parts.getOrNull(6).orEmpty(),
        )
    }

    /** Lower-case `[a-z0-9_]`, at most 40 chars (the website's validation); anything else is dropped. */
    internal fun censusToken(value: String): String =
        value.trim().lowercase().filter { it in 'a'..'z' || it in '0'..'9' || it == '_' }.take(40)

    private fun parseCounts(raw: String): JSONObject =
        runCatching { JSONObject(raw) }.getOrDefault(JSONObject())

    private fun String?.cleanField(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

    private fun postJson(context: Context, path: String, body: JSONObject): Int {
        // Pre-launch robots accept the sharing prompt and would count as installs and active users.
        check(!com.fersaiyan.cyanbridge.diagnostics.TestLabEnvironment.isTestLab(context)) { "Firebase Test Lab device" }
        val connection = URL("$SERVICE_BASE_URL$path").openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")
            runCatching { ProSubscriptionServerPrefs.getApiToken(context) }
                .getOrDefault("")
                .trim()
                .takeIf { it.isNotBlank() }
                ?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            connection.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(body.toString())
            }
            val code = connection.responseCode
            val responseBody = runCatching {
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                stream?.bufferedReader()?.use { it.readText() }
            }.getOrNull()
            if (code !in 200..299) {
                Log.w(TAG, "POST $path failed with HTTP $code: ${responseBody.orEmpty().take(200)}")
            }
            code
        } finally {
            connection.disconnect()
        }
    }

    private fun distribution(context: Context): String {
        val installer = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getInstallerPackageName(context.packageName)
            }
        }.getOrNull().orEmpty()
        return if (installer == "com.android.vending") "google_play" else "direct"
    }

    private fun utcDay(nowMs: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(nowMs))
}
