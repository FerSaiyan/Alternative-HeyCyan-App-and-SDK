package com.fersaiyan.cyanbridge.shared.backup

import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AllPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.MediaPrefs
import com.fersaiyan.cyanbridge.shared.prefs.Pref
import com.fersaiyan.cyanbridge.shared.prefs.PrefFamily
import com.fersaiyan.cyanbridge.shared.prefs.PrefType
import com.fersaiyan.cyanbridge.shared.prefs.PrefsFile
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** A value of Android's prefs.json, with its type tag ("string", "int", "long", "float", "boolean", "string_set"). */
sealed interface BackupPrefValue {
    val type: String

    data class StringValue(val value: String) : BackupPrefValue { override val type get() = "string" }
    data class IntValue(val value: Int) : BackupPrefValue { override val type get() = "int" }
    data class LongValue(val value: Long) : BackupPrefValue { override val type get() = "long" }

    /** Android stores a Float and writes it as a JSON double. */
    data class FloatValue(val value: Double) : BackupPrefValue { override val type get() = "float" }
    data class BooleanValue(val value: Boolean) : BackupPrefValue { override val type get() = "boolean" }
    data class StringSetValue(val value: List<String>) : BackupPrefValue { override val type get() = "string_set" }
}

data class BackupPrefEntry(val key: String, val value: BackupPrefValue)

/** One preferences file of prefs.json: an Android SharedPreferences name and its entries. */
data class BackupPrefsFile(val name: String, val entries: List<BackupPrefEntry>)

/** A value as the platform store keeps it (iOS: NSUserDefaults property-list types). */
sealed interface StoredPrefValue {
    data class Text(val value: String) : StoredPrefValue
    data class Integer(val value: Long) : StoredPrefValue
    data class Real(val value: Double) : StoredPrefValue
    data class Flag(val value: Boolean) : StoredPrefValue
    data class TextList(val value: List<String>) : StoredPrefValue
}

/** Raw access to named preference stores (iOS: NSUserDefaults suites), for backups. */
interface PrefsDomainStore {
    /** The keys stored in [domain] itself (not the global or registration domains). */
    fun read(domain: String): Map<String, StoredPrefValue>
    fun write(domain: String, key: String, value: BackupPrefValue)
    fun remove(domain: String, key: String)
}

object BackupPrefsJson {
    /** Android's buildPrefsJson layout: {"files":[{"name":…,"entries":[{"key":…,"type":…,"value":…}]}]}. */
    fun build(files: List<BackupPrefsFile>): String = LocalDataBackupFormat.json.encodeToString(
        JsonElement.serializer(),
        buildJsonObject {
            putJsonArray("files") {
                files.sortedBy { it.name }.forEach { file ->
                    addJsonObject {
                        put("name", file.name)
                        putJsonArray("entries") {
                            file.entries.forEach { entry ->
                                addJsonObject {
                                    put("key", entry.key)
                                    put("type", entry.value.type)
                                    when (val value = entry.value) {
                                        is BackupPrefValue.StringValue -> put("value", value.value)
                                        is BackupPrefValue.IntValue -> put("value", value.value)
                                        is BackupPrefValue.LongValue -> put("value", value.value)
                                        is BackupPrefValue.FloatValue -> put("value", value.value)
                                        is BackupPrefValue.BooleanValue -> put("value", value.value)
                                        is BackupPrefValue.StringSetValue -> putJsonArray("value") {
                                            value.value.forEach { add(JsonPrimitive(it)) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
    )

    /** Android's restorePrefs reading: blank names, keys and types and unknown types are skipped. */
    fun parse(text: String): List<BackupPrefsFile> {
        val files = LocalDataBackupFormat.parseObject(text)?.get("files") as? JsonArray ?: return emptyList()
        return files.mapNotNull { element ->
            val file = element as? JsonObject ?: return@mapNotNull null
            val name = file.optString("name").trim()
            if (name.isBlank()) return@mapNotNull null
            val entries = (file["entries"] as? JsonArray).orEmpty().mapNotNull { entryElement ->
                val entry = entryElement as? JsonObject ?: return@mapNotNull null
                val key = entry.optString("key").trim()
                val type = entry.optString("type").trim()
                if (key.isBlank() || type.isBlank()) return@mapNotNull null
                val raw = entry["value"]
                val primitive = raw as? JsonPrimitive
                val value: BackupPrefValue = when (type) {
                    "string" -> BackupPrefValue.StringValue(entry.optString("value"))
                    "int" -> BackupPrefValue.IntValue(primitive?.asLong()?.toInt() ?: 0)
                    "long" -> BackupPrefValue.LongValue(primitive?.asLong() ?: 0L)
                    "float" -> BackupPrefValue.FloatValue(primitive?.asDouble() ?: 0.0)
                    "boolean" -> BackupPrefValue.BooleanValue(primitive?.asBoolean() ?: false)
                    "string_set" -> BackupPrefValue.StringSetValue(
                        (raw as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.content ?: it.toString() },
                    )
                    else -> return@mapNotNull null
                }
                BackupPrefEntry(key, value)
            }
            BackupPrefsFile(name, entries)
        }
    }
}

/**
 * Maps the shared preference registry ([AllPrefs]) between Android's prefs.json and this platform's stores, so a
 * setting moves between Android and iOS: an Android file and key restore into the suite and key iOS reads them
 * from ([Pref.storeName] / [Pref.storeKey]), and iOS exports them under the Android names.
 *
 * Left out both ways: encrypted files, and [platformBoundFiles] (installed models, paired glasses, store
 * purchases), which describe one phone rather than the user's settings. The vault lock and its
 * passphrase-wrapped key travel (IosVaultLock reads Android's blob format).
 * [platformOnlyStores] (iOS stores outside the registry, e.g. the meeting list) travel only between iOS phones.
 */
class BackupPrefsMapper(
    private val files: List<PrefsFile> = AllPrefs.files,
    private val platformBoundFiles: Set<String> = PLATFORM_BOUND_FILES,
    private val platformOnlyStores: Set<String> = IOS_ONLY_STORES,
) {
    private val byName: Map<String, PrefsFile> = files.associateBy { it.name }

    /** Which file owns each (store, key) the registry declares. */
    private val owners: Map<Pair<String, String>, PrefsFile> = buildMap {
        files.forEach { file -> file.prefs().forEach { pref -> put(pref.storeName to pref.storeKey, file) } }
    }

    private fun isCarried(file: PrefsFile) = !file.secure && file.name !in platformBoundFiles

    private fun claimedByOther(store: String, key: String, file: PrefsFile): Boolean =
        owners[store to key]?.let { it !== file } ?: false

    /** The registered files and platform-only stores, under their Android names. */
    fun export(store: PrefsDomainStore): List<BackupPrefsFile> {
        val cache = mutableMapOf<String, Map<String, StoredPrefValue>>()
        fun domain(name: String) = cache.getOrPut(name) { store.read(name) }

        val out = mutableListOf<BackupPrefsFile>()
        files.filter(::isCarried).forEach { file ->
            val prefs = file.prefs()
            val entries = LinkedHashMap<String, BackupPrefValue>()
            domain(file.storeName).forEach { (storeKey, stored) ->
                if (claimedByOther(file.storeName, storeKey, file)) return@forEach
                val pref = prefs.firstOrNull { it.storeName == file.storeName && it.storeKey == storeKey }
                val key = pref?.key ?: storeKey
                val type = pref?.type ?: file.familyType(storeKey)
                toBackupValue(stored, type)?.let { entries[key] = it }
            }
            prefs.filter { it.storeName != file.storeName }.forEach { pref ->
                domain(pref.storeName)[pref.storeKey]?.let { toBackupValue(it, pref.type) }?.let { entries[pref.key] = it }
            }
            if (entries.isNotEmpty()) {
                out += BackupPrefsFile(file.name, entries.entries.sortedBy { it.key }.map { BackupPrefEntry(it.key, it.value) })
            }
        }
        platformOnlyStores.filter { it !in byName }.sorted().forEach { name ->
            val entries = domain(name).entries.sortedBy { it.key }.mapNotNull { (key, stored) ->
                toBackupValue(stored, null)?.let { BackupPrefEntry(key, it) }
            }
            if (entries.isNotEmpty()) out += BackupPrefsFile(name, entries)
        }
        return out
    }

    /**
     * Android's restorePrefs: each file in the backup is cleared, then its entries are written. Files this
     * platform does not declare are skipped; platform-only stores are restored only from a backup made by the same
     * platform ([fromSamePlatform]). Returns the number of files restored.
     */
    fun restore(store: PrefsDomainStore, backup: List<BackupPrefsFile>, fromSamePlatform: Boolean): Int {
        var restored = 0
        backup.forEach { backupFile ->
            val file = byName[backupFile.name]
            when {
                file != null && isCarried(file) -> {
                    restoreRegistered(store, file, backupFile)
                    restored++
                }
                file == null && fromSamePlatform && backupFile.name in platformOnlyStores -> {
                    store.read(backupFile.name).keys.forEach { store.remove(backupFile.name, it) }
                    backupFile.entries.forEach { store.write(backupFile.name, it.key, it.value) }
                    restored++
                }
            }
        }
        return restored
    }

    private fun restoreRegistered(store: PrefsDomainStore, file: PrefsFile, backupFile: BackupPrefsFile) {
        val prefs = file.prefs()
        store.read(file.storeName).keys.forEach { key ->
            if (!claimedByOther(file.storeName, key, file)) store.remove(file.storeName, key)
        }
        prefs.filter { it.storeName != file.storeName }.forEach { store.remove(it.storeName, it.storeKey) }
        backupFile.entries.forEach { entry ->
            val pref = prefs.firstOrNull { it.key == entry.key }
            when {
                pref != null -> store.write(pref.storeName, pref.storeKey, entry.value)
                claimedByOther(file.storeName, entry.key, file) -> Unit
                else -> store.write(file.storeName, entry.key, entry.value)
            }
        }
    }

    companion object {
        /** Stores the iOS app keeps outside the shared registry that a backup carries (iOS to iOS only). */
        val IOS_ONLY_STORES: Set<String> = setOf("cyanbridge_recordings", "cyanbridge_memory")

        /** Files that describe one phone's installs, hardware, purchases or keys. */
        val PLATFORM_BOUND_FILES: Set<String> = listOf(
            AgentPrefs.LocalModels,
            AgentPrefs.LocalModelSettings,
            AgentPrefs.LocalModelRegistry,
            AgentPrefs.ParakeetTranscription,
            AgentPrefs.NpuModelFallback,
            AgentPrefs.LocalModelProjectors,
            AgentPrefs.LocalModelMtp,
            AgentPrefs.LlamaGpu,
            AppPrefs.DeviceProfile,
            AppPrefs.MentraSdkDevice,
            AppPrefs.MetaRegistration,
            AppPrefs.MetaPermissionRequests,
            AppPrefs.VersionCheck,
            ProPrefs.Subscription,
            ProPrefs.Server,
            ProPrefs.LegacyCheckout,
            ProPrefs.Donation,
            MediaPrefs.AdaptiveP2pProfiles,
            MediaPrefs.VideoFontCache,
        ).mapTo(mutableSetOf()) { it.name }

        /**
         * A stored value in Android's type: the declared [type] when the registry has one, else inferred (whole
         * numbers that fit an Int are "int", like most Android counters; larger ones, such as times, "long").
         */
        fun toBackupValue(stored: StoredPrefValue, type: PrefType?): BackupPrefValue? = when (type) {
            PrefType.STRING -> when (stored) {
                is StoredPrefValue.Text -> BackupPrefValue.StringValue(stored.value)
                is StoredPrefValue.Integer -> BackupPrefValue.StringValue(stored.value.toString())
                is StoredPrefValue.Real -> BackupPrefValue.StringValue(stored.value.toString())
                is StoredPrefValue.Flag -> BackupPrefValue.StringValue(stored.value.toString())
                is StoredPrefValue.TextList -> null
            }
            PrefType.INT -> stored.asLong()?.let { BackupPrefValue.IntValue(it.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()) }
            PrefType.LONG -> stored.asLong()?.let { BackupPrefValue.LongValue(it) }
            PrefType.FLOAT -> stored.asDouble()?.let { BackupPrefValue.FloatValue(it) }
            PrefType.BOOLEAN -> when (stored) {
                is StoredPrefValue.Flag -> BackupPrefValue.BooleanValue(stored.value)
                is StoredPrefValue.Integer -> BackupPrefValue.BooleanValue(stored.value != 0L)
                is StoredPrefValue.Text -> stored.value.trim().lowercase().toBooleanStrictOrNull()?.let { BackupPrefValue.BooleanValue(it) }
                else -> null
            }
            PrefType.STRING_SET -> (stored as? StoredPrefValue.TextList)?.let { BackupPrefValue.StringSetValue(it.value) }
            null -> when (stored) {
                is StoredPrefValue.Text -> BackupPrefValue.StringValue(stored.value)
                is StoredPrefValue.Integer -> if (stored.value in Int.MIN_VALUE..Int.MAX_VALUE) {
                    BackupPrefValue.IntValue(stored.value.toInt())
                } else {
                    BackupPrefValue.LongValue(stored.value)
                }
                is StoredPrefValue.Real -> BackupPrefValue.FloatValue(stored.value)
                is StoredPrefValue.Flag -> BackupPrefValue.BooleanValue(stored.value)
                is StoredPrefValue.TextList -> BackupPrefValue.StringSetValue(stored.value)
            }
        }

        private fun StoredPrefValue.asLong(): Long? = when (this) {
            is StoredPrefValue.Integer -> value
            is StoredPrefValue.Real -> value.toLong()
            is StoredPrefValue.Text -> value.trim().toLongOrNull()
            is StoredPrefValue.Flag -> if (value) 1L else 0L
            is StoredPrefValue.TextList -> null
        }

        private fun StoredPrefValue.asDouble(): Double? = when (this) {
            is StoredPrefValue.Integer -> value.toDouble()
            is StoredPrefValue.Real -> value
            is StoredPrefValue.Text -> value.trim().toDoubleOrNull()
            else -> null
        }
    }
}

private fun PrefsFile.prefs(): List<Pref<*>> = entries.filterIsInstance<Pref<*>>()

/** The type of a [PrefFamily] key such as `last_generated_ts_2026-12-08`; null when no family matches. */
private fun PrefsFile.familyType(key: String): PrefType? = entries.filterIsInstance<PrefFamily<*>>()
    .firstOrNull { family ->
        val parts = family.pattern.split('*')
        parts.size == 2 && key.length > parts[0].length + parts[1].length &&
            key.startsWith(parts[0]) && key.endsWith(parts[1])
    }?.type
