package com.fersaiyan.cyanbridge.shared.backup

import com.fersaiyan.cyanbridge.shared.prefs.AllPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.PrefsFile
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A file with an iOS suite name and one key kept in another suite, like the real registry's glasses keys. */
private object TestSettings : PrefsFile("android_settings", iosName = "ios_settings_suite") {
    val enabled = boolean("enabled", false)
    val count = int("count", 0)
    val lastSeen = long("last_seen_ms", 0L)
    val scale = float("scale", 1f)
    val tags = optionalStringSet("tags")
    val mode = string("mode", "auto", iosFile = "shared_glasses_suite", iosKey = "glasses_mode")
    val stamps = longFamily("ts_*", 0L)
}

private object TestSecrets : PrefsFile("test_secrets", secure = true)

private object TestDevice : PrefsFile("test_device") {
    val mac = optionalString("mac")
}

/** The platform's stores, keyed by suite (iOS) or file (Android) name. */
private class FakeStore : PrefsDomainStore {
    val domains = mutableMapOf<String, MutableMap<String, StoredPrefValue>>()

    fun put(domain: String, key: String, value: StoredPrefValue) {
        domains.getOrPut(domain) { mutableMapOf() }[key] = value
    }

    override fun read(domain: String): Map<String, StoredPrefValue> = domains[domain].orEmpty().toMap()

    override fun write(domain: String, key: String, value: BackupPrefValue) = put(
        domain,
        key,
        when (value) {
            is BackupPrefValue.StringValue -> StoredPrefValue.Text(value.value)
            is BackupPrefValue.IntValue -> StoredPrefValue.Integer(value.value.toLong())
            is BackupPrefValue.LongValue -> StoredPrefValue.Integer(value.value)
            is BackupPrefValue.FloatValue -> StoredPrefValue.Real(value.value)
            is BackupPrefValue.BooleanValue -> StoredPrefValue.Flag(value.value)
            is BackupPrefValue.StringSetValue -> StoredPrefValue.TextList(value.value)
        },
    )

    override fun remove(domain: String, key: String) {
        domains[domain]?.remove(key)
    }
}

class BackupPrefsTest {
    private val mapper = BackupPrefsMapper(
        files = listOf(TestSettings, TestSecrets, TestDevice),
        platformBoundFiles = setOf(TestDevice.name),
        platformOnlyStores = setOf("ios_only_store"),
    )

    /** prefs.json as Android's buildPrefsJson writes it (org.json toString(2)). */
    private val androidPrefs = """
        {
          "files": [
            {
              "name": "android_settings",
              "entries": [
                {"key": "enabled", "type": "boolean", "value": false},
                {"key": "count", "type": "int", "value": 9},
                {"key": "last_seen_ms", "type": "long", "value": 1765100000000},
                {"key": "scale", "type": "float", "value": 1.5},
                {"key": "tags", "type": "string_set", "value": ["a", "b"]},
                {"key": "mode", "type": "string", "value": "manual \/ quiet"},
                {"key": "unknown_key", "type": "string", "value": "u"},
                {"key": "odd", "type": "double", "value": 1},
                {"key": "", "type": "string", "value": "blank key"}
              ]
            },
            {"name": "not_registered", "entries": [{"key": "k", "type": "string", "value": "v"}]},
            {"name": "test_device", "entries": [{"key": "mac", "type": "string", "value": "AA:BB"}]},
            {"name": "test_secrets", "entries": [{"key": "token", "type": "string", "value": "secret"}]},
            {"name": "ios_only_store", "entries": [{"key": "recordings_json", "type": "string", "value": "[]"}]},
            {"name": "", "entries": []}
          ]
        }
    """.trimIndent()

    @Test
    fun parsesAndroidPrefsJson() {
        val files = BackupPrefsJson.parse(androidPrefs)
        assertEquals(listOf("android_settings", "not_registered", "test_device", "test_secrets", "ios_only_store"), files.map { it.name })
        val entries = files.first().entries.associate { it.key to it.value }
        assertEquals(BackupPrefValue.BooleanValue(false), entries["enabled"])
        assertEquals(BackupPrefValue.IntValue(9), entries["count"])
        assertEquals(BackupPrefValue.LongValue(1765100000000L), entries["last_seen_ms"])
        assertEquals(BackupPrefValue.FloatValue(1.5), entries["scale"])
        assertEquals(BackupPrefValue.StringSetValue(listOf("a", "b")), entries["tags"])
        assertEquals(BackupPrefValue.StringValue("manual / quiet"), entries["mode"])
        assertFalse("odd" in entries, "unknown types are skipped, as Android's restorePrefs does")
        assertEquals(7, entries.size)
    }

    @Test
    fun prefsJsonRoundTrips() {
        val files = BackupPrefsJson.parse(androidPrefs)
        assertEquals(files.sortedBy { it.name }, BackupPrefsJson.parse(BackupPrefsJson.build(files)))
    }

    @Test
    fun restoreWritesWhereThisPlatformReads() {
        val store = FakeStore()
        store.put(TestSettings.storeName, "stale", StoredPrefValue.Text("old"))
        store.put(TestSettings.mode.storeName, TestSettings.mode.storeKey, StoredPrefValue.Text("old mode"))

        val restored = mapper.restore(store, BackupPrefsJson.parse(androidPrefs), fromSamePlatform = false)

        assertEquals(1, restored)
        assertNull(store.read(TestSettings.storeName)["stale"], "the file is cleared first")
        assertEquals(StoredPrefValue.Flag(false), store.read(TestSettings.enabled.storeName)[TestSettings.enabled.storeKey])
        assertEquals(StoredPrefValue.Integer(9), store.read(TestSettings.count.storeName)[TestSettings.count.storeKey])
        assertEquals(StoredPrefValue.Text("manual / quiet"), store.read(TestSettings.mode.storeName)[TestSettings.mode.storeKey])
        assertEquals(StoredPrefValue.Text("u"), store.read(TestSettings.storeName)["unknown_key"])
        assertTrue(store.read("not_registered").isEmpty())
        assertTrue(store.read(TestDevice.storeName).isEmpty(), "a phone's own hardware is not restored")
        assertTrue(store.read(TestSecrets.storeName).isEmpty(), "encrypted files are not restored")
        assertTrue(store.read("ios_only_store").isEmpty(), "this app's own stores come only from its own backups")
    }

    @Test
    fun platformOnlyStoresComeBackFromTheSamePlatform() {
        val store = FakeStore()
        store.put("ios_only_store", "leftover", StoredPrefValue.Text("x"))
        assertEquals(2, mapper.restore(store, BackupPrefsJson.parse(androidPrefs), fromSamePlatform = true))
        assertEquals(mapOf("recordings_json" to StoredPrefValue.Text("[]")), store.read("ios_only_store"))
    }

    @Test
    fun exportUsesAndroidNamesAndTypes() {
        val store = FakeStore()
        store.put(TestSettings.enabled.storeName, TestSettings.enabled.storeKey, StoredPrefValue.Flag(true))
        store.put(TestSettings.count.storeName, TestSettings.count.storeKey, StoredPrefValue.Integer(3))
        store.put(TestSettings.lastSeen.storeName, TestSettings.lastSeen.storeKey, StoredPrefValue.Integer(42))
        store.put(TestSettings.scale.storeName, TestSettings.scale.storeKey, StoredPrefValue.Integer(2))
        store.put(TestSettings.tags.storeName, TestSettings.tags.storeKey, StoredPrefValue.TextList(listOf("x")))
        store.put(TestSettings.mode.storeName, TestSettings.mode.storeKey, StoredPrefValue.Text("live"))
        store.put(TestSettings.storeName, "ts_2026-12-08", StoredPrefValue.Integer(5))
        store.put(TestSettings.storeName, "undeclared", StoredPrefValue.Integer(7))
        store.put(TestDevice.storeName, "mac", StoredPrefValue.Text("AA:BB"))
        store.put("ios_only_store", "recordings_json", StoredPrefValue.Text("[]"))

        val files = mapper.export(store).associateBy { it.name }

        assertEquals(setOf("android_settings", "ios_only_store"), files.keys)
        val entries = files.getValue("android_settings").entries.associate { it.key to it.value }
        assertEquals(BackupPrefValue.BooleanValue(true), entries["enabled"])
        assertEquals(BackupPrefValue.IntValue(3), entries["count"])
        // A small value of a long setting stays "long", or Android's getLong would fail on it.
        assertEquals(BackupPrefValue.LongValue(42), entries["last_seen_ms"])
        assertEquals(BackupPrefValue.FloatValue(2.0), entries["scale"])
        assertEquals(BackupPrefValue.StringSetValue(listOf("x")), entries["tags"])
        assertEquals(BackupPrefValue.StringValue("live"), entries["mode"], "exported under the Android key")
        assertEquals(BackupPrefValue.LongValue(5), entries["ts_2026-12-08"], "family keys keep the family's type")
        assertEquals(BackupPrefValue.IntValue(7), entries["undeclared"])
        assertEquals(8, entries.size)
    }

    @Test
    fun theRealRegistryMapsCleanly() {
        assertEquals(AllPrefs.files.size, AllPrefs.files.map { it.name }.toSet().size, "file names are unique")
        assertTrue(AppPrefs.DeviceProfile.name in BackupPrefsMapper.PLATFORM_BOUND_FILES)
        assertTrue(ProPrefs.Subscription.name in BackupPrefsMapper.PLATFORM_BOUND_FILES)
        assertTrue(BackupPrefsMapper().export(FakeStore()).isEmpty())
    }
}
