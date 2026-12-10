package com.fersaiyan.cyanbridge.shared.backup

import com.fersaiyan.cyanbridge.data.local.entity.MemoryModePreferenceEntity
import com.fersaiyan.cyanbridge.data.local.entity.VaultItemEntity
import com.fersaiyan.cyanbridge.data.local.entity.VaultItemKeyEntity
import com.fersaiyan.cyanbridge.data.local.entity.VaultLockStateEntity
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** vault/vault_snapshot.json, as Android's MemoryVaultService writes and reads it. */
class VaultSnapshotCodecTest {
    /** Android's export: org.json leaves null fields out (aad, retentionPolicy, …). */
    private val androidSnapshot = """
        {
          "schema_version": 1,
          "vault_items": [
            {
              "id": 3,
              "memoryRef": "file:user_facts.md",
              "keyRef": "9f2c",
              "cryptoVersion": 1,
              "nonce": "AAECAwQFBgcICQoL",
              "ciphertext": "3q2+7w==",
              "createdAt": 1765100000000,
              "updatedAt": 1765100001000
            }
          ],
          "vault_item_keys": [
            {
              "id": 1,
              "keyRef": "9f2c",
              "wrappingVersion": 1,
              "wrappedKeyNonce": "AQID",
              "wrappedKeyCiphertext": "BAUG",
              "createdAt": 1765100000000,
              "rotatedAt": 1765100000000
            }
          ],
          "memory_policy_metadata": [
            {
              "memoryRef": "file:user_facts.md",
              "sourceType": "explicit_user_fact",
              "sensitivityLevel": "normal",
              "syncEligibility": "eligible",
              "containsPotentialSecrets": false,
              "requiresExplicitConsentForCloud": true,
              "sourceTimestampMs": 1765100000000,
              "createdAt": 1765100000000,
              "updatedAt": 1765100000000
            }
          ],
          "sync_payload_manifest": [],
          "sync_preparation_queue": [],
          "local_embedding_store": [],
          "local_search_index_state": [{"stateKey": "fts_version", "stateValue": "2", "updatedAt": 5}],
          "migration_state": [],
          "memory_mode_preferences": {
            "id": 1,
            "selectedMode": "PRIVATE_LOCAL",
            "screenOcrRetentionDays": 14,
            "screenOcrCaptureEnabled": true,
            "explicitFactsSyncEnabled": true,
            "dailyFactsSyncEnabled": false,
            "screenOcrSyncEnabled": false,
            "derivedSummariesSyncEnabled": false,
            "updatedAt": 7
          },
          "vault_lock_state": {"id": 1, "isLocked": true, "requiresPassphrase": true, "lockedAt": 9, "lastUnlockedAt": 8}
        }
    """.trimIndent()

    @Test
    fun readsAndroidSnapshot() {
        val snapshot = VaultSnapshotCodec.decode(androidSnapshot, nowMs = 0L)
        val item = snapshot.vaultItems.single()
        assertEquals("file:user_facts.md", item.memoryRef)
        assertNull(item.aad)
        assertContentEquals(ByteArray(12) { it.toByte() }, item.nonce)
        assertContentEquals(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()), item.ciphertext)
        assertContentEquals(byteArrayOf(1, 2, 3), snapshot.vaultItemKeys.single().wrappedKeyNonce)
        val policy = snapshot.policies.single()
        assertNull(policy.retentionPolicy)
        assertTrue(policy.requiresExplicitConsentForCloud)
        assertEquals("2", snapshot.indexState.single().stateValue)
        assertEquals(14, snapshot.modePreference?.screenOcrRetentionDays)
        assertEquals(true, snapshot.lockState?.isLocked)
    }

    @Test
    fun roundTripsThroughTheAndroidSchema() {
        val snapshot = VaultSnapshot(
            vaultItems = listOf(VaultItemEntity(5, "ref", "key", 1, byteArrayOf(9, 8), byteArrayOf(7), "aad", 1, 2)),
            vaultItemKeys = listOf(VaultItemKeyEntity(2, "key", 1, byteArrayOf(1), byteArrayOf(2, 3), 4, 5)),
            modePreference = MemoryModePreferenceEntity(1, "ENCRYPTED_SYNC", 7, false, true, true, true, false, 11),
            lockState = VaultLockStateEntity(1, false, false, 0, 12),
        )
        val back = VaultSnapshotCodec.decode(VaultSnapshotCodec.encode(snapshot), nowMs = 0L)
        val item = back.vaultItems.single()
        assertEquals(5L, item.id)
        assertEquals("aad", item.aad)
        assertContentEquals(byteArrayOf(9, 8), item.nonce)
        assertContentEquals(byteArrayOf(2, 3), back.vaultItemKeys.single().wrappedKeyCiphertext)
        assertEquals(snapshot.modePreference, back.modePreference)
        assertEquals(snapshot.lockState, back.lockState)
        assertTrue(back.policies.isEmpty())
    }

    @Test
    fun missingSectionsAndBadJsonGiveAnEmptySnapshot() {
        val empty = VaultSnapshotCodec.decode("""{"schema_version": 1}""", nowMs = 0L)
        assertTrue(empty.vaultItems.isEmpty())
        assertNull(empty.modePreference)
        assertTrue(VaultSnapshotCodec.decode("not json", nowMs = 0L).vaultItemKeys.isEmpty())
    }
}
