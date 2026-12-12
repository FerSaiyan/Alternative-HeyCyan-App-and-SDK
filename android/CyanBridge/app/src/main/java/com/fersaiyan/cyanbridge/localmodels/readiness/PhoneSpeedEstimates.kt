package com.fersaiyan.cyanbridge.localmodels.readiness

import android.content.Context
import android.os.Build
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService
import com.fersaiyan.cyanbridge.localmodels.engine.NpuCatalogVariants
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelRuntime
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.shared.localmodels.ModelExpectation
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupProgressHub
import com.fersaiyan.cyanbridge.shared.localmodels.PhoneSpeedDb
import com.fersaiyan.cyanbridge.shared.localmodels.PhoneSpeedDevice
import com.fersaiyan.cyanbridge.shared.localmodels.PhoneSpeedMatch
import com.fersaiyan.cyanbridge.shared.localmodels.PhoneSpeedMatchKind
import com.fersaiyan.cyanbridge.shared.localmodels.PhoneSpeedRow
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.ai.router.AiProviderPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Expected answer times before a model is downloaded, from the website's phone-speed table ([refreshIfDue], once per app version;
 * measured rows plus rows predicted from benchmark scores) or the bundled `assets/phone_speed_db.json` (Device Run
 * benches; rows flagged internal are never shipped, see scripts/import_phone_speed_db.py), matched on this phone's chip, then
 * its model name, then phones with the same RAM tier and backend (a rough estimate). Once the preparation's speed
 * check ran, [PhoneSpeed.verdict] (this phone's own measurement) wins.
 */
object PhoneSpeedEstimates {
    private const val TAG = "PhoneSpeedEstimates"
    const val ASSET = "phone_speed_db.json"

    @Volatile private var triedThisRun = false
    @Volatile private var cachedRows: List<PhoneSpeedRow>? = null

    /** The website's table cached by [refreshIfDue] (measured and predicted rows), else the bundled asset. */
    fun rows(context: Context): List<PhoneSpeedRow> = cachedRows
        ?: AppPrefs.PhoneSpeed.payload[context].takeIf { it.isNotEmpty() }?.let(PhoneSpeedDb::parse)?.takeIf { it.isNotEmpty() }
            ?.also { cachedRows = it }
        ?: runCatching {
            context.assets.open(ASSET).bufferedReader().use { it.readText() }
        }.map(PhoneSpeedDb::parse)
            .onFailure { Log.w(TAG, "$ASSET not readable: ${it.message}") }
            .getOrDefault(emptyList())
            .also { cachedRows = it }

    /**
     * Fetches {relay}/api/public/phone-speed in the background once per app version: after a successful fetch it is
     * not asked again until the app updates. A failed fetch is retried on the next app start; nothing waits for it, and
     * a body without rows keeps the current table.
     */
    fun refreshIfDue(context: Context) {
        val app = context.applicationContext
        if (triedThisRun || AppPrefs.PhoneSpeed.fetchedVersion[app] == BuildConfig.VERSION_CODE.toLong()) return
        triedThisRun = true
        CoroutineScope(Dispatchers.IO).launch { runCatching { refresh(app) }.onFailure { Log.w(TAG, "refresh failed: ${it.message}") } }
    }

    private fun refresh(context: Context) {
        val url = URL("${AiProviderPrefs.getRelayBaseUrl(context).trimEnd('/')}/api/public/phone-speed")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 5000
        }
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "phone-speed HTTP $code")
                return
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val rows = PhoneSpeedDb.parse(body)
            if (rows.isEmpty()) {
                Log.w(TAG, "phone-speed table has no rows; keeping the current one")
                return
            }
            AppPrefs.PhoneSpeed.payload[context] = body
            AppPrefs.PhoneSpeed.fetchedVersion[context] = BuildConfig.VERSION_CODE.toLong()
            cachedRows = rows
            Log.i(TAG, "phone-speed table updated (${rows.size} rows, ${rows.count { it.predicted }} predicted)")
        } finally {
            connection.disconnect()
        }
    }

    /** The backend [catalogId] would use here (the user's choice, else this phone's default). */
    private fun backend(context: Context, catalogId: String): String {
        if (LocalModelCatalogRepository.findById(catalogId)?.npuOnly == true) return "NPU"
        return runCatching { LocalModelSettingsRepository.getForModel(context, catalogId).computeBackend.name }.getOrDefault("CPU")
    }

    fun device(context: Context, catalogId: String): PhoneSpeedDevice = PhoneSpeedDevice(
        socManufacturer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else null,
        socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null,
        model = Build.MODEL,
        ramTierGb = runCatching { DeviceCapabilityService.ramTierGb(context) }.getOrDefault(0.0),
        backend = backend(context, catalogId),
    )

    fun match(context: Context, catalogId: String): PhoneSpeedMatch? =
        PhoneSpeedDb.match(rows(context), device(context, catalogId), catalogId)

    /** How long [modelId]'s preparation usually takes here: this phone's row, else the slowest phone with the same backend. */
    fun prepareSeconds(context: Context, modelId: String): Double? {
        val rows = rows(context)
        val device = device(context, modelId)
        return PhoneSpeedDb.match(rows, device, modelId)?.row?.prepareS
            ?: PhoneSpeedDb.typicalPrepareSeconds(rows, modelId, device.backend)
    }

    /**
     * The popup before [catalogIds] download (the last one is the model questions use; an NPU build after its GPU
     * backup): their size on this phone, the last measured download rate, the preparation and the answer times.
     */
    fun expectation(context: Context, catalogIds: List<String>): ModelExpectation? {
        val targetId = catalogIds.lastOrNull() ?: return null
        val target = LocalModelCatalogRepository.findById(targetId) ?: return null
        val bytes = catalogIds.sumOf { id ->
            val entry = LocalModelCatalogRepository.findById(id) ?: return@sumOf 0L
            (runCatching { NpuCatalogVariants.forDevice(context, entry).entry }.getOrNull() ?: entry).sizeBytes
        }
        val optimizes = runCatching {
            LocalModelSettingsRepository.getForModel(context, targetId).modelRuntime == LocalModelRuntime.LITERT
        }.getOrDefault(true)
        refreshIfDue(context)
        val measured = runCatching { PhoneSpeed.verdict(context, targetId) }.getOrNull()
        val match = match(context, targetId)
        val base = ModelExpectation(
            modelName = target.displayName,
            downloadBytes = bytes,
            measuredRateBytesPerSecond = ModelSetupProgressHub.lastRateBytesPerSecond,
            prepareSeconds = if (optimizes) prepareSeconds(context, targetId) else null,
            optimizes = optimizes,
        )
        return when {
            measured != null -> {
                // The speed check under-predicts voice 1.4-2x on 4 GB CPU phones (Device Run 2026-12-10): when this
                // phone (same chip or model) was measured end to end, show the slower of the two.
                val row = match?.takeIf { it.kind != PhoneSpeedMatchKind.SIMILAR && !it.row.predicted }?.row
                val voiceMs = maxOf(measured.voiceMs, row?.voiceS?.let { (it * 1000).roundToLong() } ?: 0L)
                val photoMs = measured.photoMs?.let { p -> maxOf(p, row?.photoS?.let { (it * 1000).roundToLong() } ?: 0L) }
                base.copy(
                    voiceMs = voiceMs,
                    photoMs = photoMs,
                    source = ModelExpectation.Source.MEASURED,
                    tooSlow = measured.speedClass == PhoneSpeedClass.TOO_SLOW || voiceMs > PhoneSpeedModel.TOO_SLOW_VOICE_MS,
                )
            }
            match != null -> {
                val voiceMs = ((match.row.voiceS ?: 0.0) * 1000).roundToLong()
                base.copy(
                    voiceMs = voiceMs,
                    photoMs = match.row.photoS?.let { (it * 1000).roundToLong() },
                    // Rows the website extrapolated from benchmark scores read as estimates, like similar phones.
                    source = if (match.kind == PhoneSpeedMatchKind.SIMILAR || match.row.predicted) {
                        ModelExpectation.Source.SIMILAR
                    } else {
                        ModelExpectation.Source.PHONE
                    },
                    // The speed check's too_slow rule (voice answers over 5 s), as the weak-phone screen uses it.
                    tooSlow = voiceMs > PhoneSpeedModel.TOO_SLOW_VOICE_MS,
                )
            }
            else -> base
        }
    }
}
