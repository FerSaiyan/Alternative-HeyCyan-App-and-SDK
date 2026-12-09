package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.backup.BackupPrefValue
import com.fersaiyan.cyanbridge.shared.backup.StoredPrefValue
import platform.Foundation.NSUserDefaults
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Backups read a suite's own keys with their property-list types and write what PlatformPreferences reads. */
class IosPrefsDomainStoreTest {
    private val suite = "cyanbridge_backup_test_suite"

    @AfterTest
    fun removeSuite() {
        NSUserDefaults.standardUserDefaults.removePersistentDomainForName(suite)
    }

    @Test
    fun readsOnlyTheSuiteWithItsTypes() {
        val prefs = createPlatformPreferences(suite)
        prefs.putBoolean("flag", true)
        prefs.putInt("count", 3)
        prefs.putLong("stamp", 1765100000000L)
        prefs.putFloat("scale", 1.5f)
        prefs.putString("name", "Olá")
        prefs.putStringSet("tags", setOf("a"))

        val read = IosPrefsDomainStore().read(suite)

        assertEquals(StoredPrefValue.Flag(true), read["flag"])
        assertEquals(StoredPrefValue.Integer(3), read["count"])
        assertEquals(StoredPrefValue.Integer(1765100000000L), read["stamp"])
        assertEquals(StoredPrefValue.Real(1.5), read["scale"])
        assertEquals(StoredPrefValue.Text("Olá"), read["name"])
        assertEquals(StoredPrefValue.TextList(listOf("a")), read["tags"])
        assertFalse("AppleLanguages" in read, "the global domain is not part of a suite")
        assertEquals(6, read.size)
    }

    @Test
    fun writesWhatPlatformPreferencesRead() {
        val store = IosPrefsDomainStore()
        store.write(suite, "flag", BackupPrefValue.BooleanValue(true))
        store.write(suite, "count", BackupPrefValue.IntValue(9))
        store.write(suite, "stamp", BackupPrefValue.LongValue(1765100000000L))
        store.write(suite, "scale", BackupPrefValue.FloatValue(0.25))
        store.write(suite, "tags", BackupPrefValue.StringSetValue(listOf("x", "y")))

        val prefs = createPlatformPreferences(suite)
        assertTrue(prefs.getBoolean("flag", false))
        assertEquals(9, prefs.getInt("count", 0))
        assertEquals(1765100000000L, prefs.getLong("stamp", 0L))
        assertEquals(0.25f, prefs.getFloat("scale", 0f))
        assertEquals(setOf("x", "y"), prefs.getStringSet("tags"))

        store.clear(suite)
        assertTrue(store.read(suite).isEmpty())
    }
}
