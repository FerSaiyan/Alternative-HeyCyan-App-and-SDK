package com.fersaiyan.cyanbridge.shared.backup

import com.fersaiyan.cyanbridge.data.local.dao.MemoryVaultDao
import com.fersaiyan.cyanbridge.data.local.entity.LocalEmbeddingStoreEntity
import com.fersaiyan.cyanbridge.data.local.entity.LocalSearchIndexStateEntity
import com.fersaiyan.cyanbridge.data.local.entity.MemoryModePreferenceEntity
import com.fersaiyan.cyanbridge.data.local.entity.MemoryPolicyMetadataEntity
import com.fersaiyan.cyanbridge.data.local.entity.MigrationStateEntity
import com.fersaiyan.cyanbridge.data.local.entity.SyncPayloadManifestEntity
import com.fersaiyan.cyanbridge.data.local.entity.SyncPreparationQueueEntity
import com.fersaiyan.cyanbridge.data.local.entity.VaultItemEntity
import com.fersaiyan.cyanbridge.data.local.entity.VaultItemKeyEntity
import com.fersaiyan.cyanbridge.data.local.entity.VaultLockStateEntity
import com.fersaiyan.cyanbridge.shared.settings.MemoryPrivacyMode
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** The memory vault tables, as Android's MemoryVaultService snapshot holds them. */
data class VaultSnapshot(
    val vaultItems: List<VaultItemEntity> = emptyList(),
    val vaultItemKeys: List<VaultItemKeyEntity> = emptyList(),
    val policies: List<MemoryPolicyMetadataEntity> = emptyList(),
    val payloadManifests: List<SyncPayloadManifestEntity> = emptyList(),
    val syncQueue: List<SyncPreparationQueueEntity> = emptyList(),
    val embeddings: List<LocalEmbeddingStoreEntity> = emptyList(),
    val indexState: List<LocalSearchIndexStateEntity> = emptyList(),
    val migrationState: List<MigrationStateEntity> = emptyList(),
    val modePreference: MemoryModePreferenceEntity? = null,
    val lockState: VaultLockStateEntity? = null,
)

/**
 * vault/vault_snapshot.json: Android's MemoryVaultService.exportSnapshotJson / importSnapshotJson over the shared
 * [MemoryVaultDao]. Same keys, Base64 (standard, no line breaks) for the binary columns, org.json's habit of
 * leaving null fields out, and Android's opt* defaults when reading.
 */
@OptIn(ExperimentalEncodingApi::class)
object VaultSnapshotCodec {
    suspend fun read(dao: MemoryVaultDao): VaultSnapshot = VaultSnapshot(
        vaultItems = dao.listVaultItems(),
        vaultItemKeys = dao.listVaultKeys(),
        policies = dao.listPolicies(),
        payloadManifests = dao.listPayloadManifests(),
        syncQueue = dao.listSyncQueue(),
        embeddings = dao.listEmbeddings(),
        indexState = dao.listIndexState(),
        migrationState = dao.listMigrationState(),
        modePreference = dao.getModePreference(),
        lockState = dao.getLockState(),
    )

    /** Android's importSnapshotJson: upserts in its order (keys before the items that use them). */
    suspend fun write(dao: MemoryVaultDao, snapshot: VaultSnapshot) {
        snapshot.vaultItemKeys.forEach { dao.upsertVaultItemKey(it) }
        snapshot.vaultItems.forEach { dao.upsertVaultItem(it) }
        snapshot.policies.forEach { dao.upsertPolicy(it) }
        snapshot.payloadManifests.forEach { dao.insertPayloadManifest(it) }
        snapshot.syncQueue.forEach { dao.insertSyncQueue(it) }
        snapshot.embeddings.forEach { dao.upsertEmbedding(it) }
        snapshot.indexState.forEach { dao.upsertIndexState(it) }
        snapshot.migrationState.forEach { dao.upsertMigrationState(it) }
        snapshot.modePreference?.let { dao.upsertModePreference(it) }
        snapshot.lockState?.let { dao.upsertLockState(it) }
    }

    fun encode(snapshot: VaultSnapshot): String = LocalDataBackupFormat.json.encodeToString(
        JsonElement.serializer(),
        buildJsonObject {
            put("schema_version", 1)
            putJsonArray("vault_items") {
                snapshot.vaultItems.forEach { item ->
                    addJsonObject {
                        put("id", item.id)
                        put("memoryRef", item.memoryRef)
                        put("keyRef", item.keyRef)
                        put("cryptoVersion", item.cryptoVersion)
                        put("nonce", Base64.encode(item.nonce))
                        put("ciphertext", Base64.encode(item.ciphertext))
                        putIfNotNull("aad", item.aad)
                        put("createdAt", item.createdAt)
                        put("updatedAt", item.updatedAt)
                    }
                }
            }
            putJsonArray("vault_item_keys") {
                snapshot.vaultItemKeys.forEach { key ->
                    addJsonObject {
                        put("id", key.id)
                        put("keyRef", key.keyRef)
                        put("wrappingVersion", key.wrappingVersion)
                        put("wrappedKeyNonce", Base64.encode(key.wrappedKeyNonce))
                        put("wrappedKeyCiphertext", Base64.encode(key.wrappedKeyCiphertext))
                        put("createdAt", key.createdAt)
                        put("rotatedAt", key.rotatedAt)
                    }
                }
            }
            putJsonArray("memory_policy_metadata") {
                snapshot.policies.forEach { p ->
                    addJsonObject {
                        put("memoryRef", p.memoryRef)
                        put("sourceType", p.sourceType)
                        put("sensitivityLevel", p.sensitivityLevel)
                        put("syncEligibility", p.syncEligibility)
                        putIfNotNull("retentionPolicy", p.retentionPolicy)
                        putIfNotNull("derivedFromIdsCsv", p.derivedFromIdsCsv)
                        putIfNotNull("provenance", p.provenance)
                        put("containsPotentialSecrets", p.containsPotentialSecrets)
                        put("requiresExplicitConsentForCloud", p.requiresExplicitConsentForCloud)
                        put("sourceTimestampMs", p.sourceTimestampMs)
                        put("createdAt", p.createdAt)
                        put("updatedAt", p.updatedAt)
                    }
                }
            }
            putJsonArray("sync_payload_manifest") {
                snapshot.payloadManifests.forEach { item ->
                    addJsonObject {
                        put("id", item.id)
                        put("memoryRef", item.memoryRef)
                        put("schemaVersion", item.schemaVersion)
                        put("payloadJson", item.payloadJson)
                        put("checksumSha256", item.checksumSha256)
                        put("createdAt", item.createdAt)
                    }
                }
            }
            putJsonArray("sync_preparation_queue") {
                snapshot.syncQueue.forEach { item ->
                    addJsonObject {
                        put("id", item.id)
                        put("memoryRef", item.memoryRef)
                        put("actionType", item.actionType)
                        put("status", item.status)
                        put("payloadManifestId", item.payloadManifestId)
                        putIfNotNull("lastError", item.lastError)
                        put("createdAt", item.createdAt)
                        put("updatedAt", item.updatedAt)
                    }
                }
            }
            putJsonArray("local_embedding_store") {
                snapshot.embeddings.forEach { item ->
                    addJsonObject {
                        put("memoryRef", item.memoryRef)
                        put("embeddingJson", item.embeddingJson)
                        put("tagsJson", item.tagsJson)
                        put("modelVersion", item.modelVersion)
                        put("updatedAt", item.updatedAt)
                    }
                }
            }
            putJsonArray("local_search_index_state") {
                snapshot.indexState.forEach { item ->
                    addJsonObject {
                        put("stateKey", item.stateKey)
                        put("stateValue", item.stateValue)
                        put("updatedAt", item.updatedAt)
                    }
                }
            }
            putJsonArray("migration_state") {
                snapshot.migrationState.forEach { item ->
                    addJsonObject {
                        put("migrationKey", item.migrationKey)
                        put("status", item.status)
                        putIfNotNull("lastProcessedRef", item.lastProcessedRef)
                        put("updatedAt", item.updatedAt)
                    }
                }
            }
            snapshot.modePreference?.let { item ->
                putJsonObject("memory_mode_preferences") {
                    put("id", item.id)
                    put("selectedMode", item.selectedMode)
                    put("screenOcrRetentionDays", item.screenOcrRetentionDays)
                    put("screenOcrCaptureEnabled", item.screenOcrCaptureEnabled)
                    put("explicitFactsSyncEnabled", item.explicitFactsSyncEnabled)
                    put("dailyFactsSyncEnabled", item.dailyFactsSyncEnabled)
                    put("screenOcrSyncEnabled", item.screenOcrSyncEnabled)
                    put("derivedSummariesSyncEnabled", item.derivedSummariesSyncEnabled)
                    put("updatedAt", item.updatedAt)
                }
            }
            snapshot.lockState?.let { item ->
                putJsonObject("vault_lock_state") {
                    put("id", item.id)
                    put("isLocked", item.isLocked)
                    put("requiresPassphrase", item.requiresPassphrase)
                    put("lockedAt", item.lockedAt)
                    put("lastUnlockedAt", item.lastUnlockedAt)
                }
            }
        },
    )

    /** Android's importSnapshotJson reading; [nowMs] replaces missing times as System.currentTimeMillis() does there. */
    fun decode(text: String, nowMs: Long): VaultSnapshot {
        val root = LocalDataBackupFormat.parseObject(text) ?: return VaultSnapshot()
        fun array(key: String): List<JsonObject> = (root[key] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        return VaultSnapshot(
            vaultItemKeys = array("vault_item_keys").map { o ->
                VaultItemKeyEntity(
                    id = o.optLong("id", 0L),
                    keyRef = o.optString("keyRef"),
                    wrappingVersion = o.optInt("wrappingVersion", 1),
                    wrappedKeyNonce = decodeBase64(o.optString("wrappedKeyNonce")),
                    wrappedKeyCiphertext = decodeBase64(o.optString("wrappedKeyCiphertext")),
                    createdAt = o.optLong("createdAt", nowMs),
                    rotatedAt = o.optLong("rotatedAt", nowMs),
                )
            },
            vaultItems = array("vault_items").map { o ->
                VaultItemEntity(
                    id = o.optLong("id", 0L),
                    memoryRef = o.optString("memoryRef"),
                    keyRef = o.optString("keyRef"),
                    cryptoVersion = o.optInt("cryptoVersion", 1),
                    nonce = decodeBase64(o.optString("nonce")),
                    ciphertext = decodeBase64(o.optString("ciphertext")),
                    aad = o.optNullableString("aad"),
                    createdAt = o.optLong("createdAt", nowMs),
                    updatedAt = o.optLong("updatedAt", nowMs),
                )
            },
            policies = array("memory_policy_metadata").map { o ->
                MemoryPolicyMetadataEntity(
                    memoryRef = o.optString("memoryRef"),
                    sourceType = o.optString("sourceType"),
                    sensitivityLevel = o.optString("sensitivityLevel"),
                    syncEligibility = o.optString("syncEligibility"),
                    retentionPolicy = o.optNullableString("retentionPolicy"),
                    derivedFromIdsCsv = o.optNullableString("derivedFromIdsCsv"),
                    provenance = o.optNullableString("provenance"),
                    containsPotentialSecrets = o.optBoolean("containsPotentialSecrets", false),
                    requiresExplicitConsentForCloud = o.optBoolean("requiresExplicitConsentForCloud", false),
                    sourceTimestampMs = o.optLong("sourceTimestampMs", nowMs),
                    createdAt = o.optLong("createdAt", nowMs),
                    updatedAt = o.optLong("updatedAt", nowMs),
                )
            },
            payloadManifests = array("sync_payload_manifest").map { o ->
                SyncPayloadManifestEntity(
                    id = o.optLong("id", 0L),
                    memoryRef = o.optString("memoryRef"),
                    schemaVersion = o.optInt("schemaVersion", 1),
                    payloadJson = o.optString("payloadJson"),
                    checksumSha256 = o.optString("checksumSha256"),
                    createdAt = o.optLong("createdAt", nowMs),
                )
            },
            syncQueue = array("sync_preparation_queue").map { o ->
                SyncPreparationQueueEntity(
                    id = o.optLong("id", 0L),
                    memoryRef = o.optString("memoryRef"),
                    actionType = o.optString("actionType"),
                    status = o.optString("status"),
                    payloadManifestId = o.optLong("payloadManifestId", 0L),
                    lastError = o.optNullableString("lastError"),
                    createdAt = o.optLong("createdAt", nowMs),
                    updatedAt = o.optLong("updatedAt", nowMs),
                )
            },
            embeddings = array("local_embedding_store").map { o ->
                LocalEmbeddingStoreEntity(
                    memoryRef = o.optString("memoryRef"),
                    embeddingJson = o.optString("embeddingJson"),
                    tagsJson = o.optString("tagsJson"),
                    modelVersion = o.optString("modelVersion"),
                    updatedAt = o.optLong("updatedAt", nowMs),
                )
            },
            indexState = array("local_search_index_state").map { o ->
                LocalSearchIndexStateEntity(
                    stateKey = o.optString("stateKey"),
                    stateValue = o.optString("stateValue"),
                    updatedAt = o.optLong("updatedAt", nowMs),
                )
            },
            migrationState = array("migration_state").map { o ->
                MigrationStateEntity(
                    migrationKey = o.optString("migrationKey"),
                    status = o.optString("status"),
                    lastProcessedRef = o.optNullableString("lastProcessedRef"),
                    updatedAt = o.optLong("updatedAt", nowMs),
                )
            },
            modePreference = (root["memory_mode_preferences"] as? JsonObject)?.let { o ->
                MemoryModePreferenceEntity(
                    id = o.optInt("id", 1),
                    selectedMode = o.optStringOrNull("selectedMode") ?: MemoryPrivacyMode.PRIVATE_LOCAL.name,
                    screenOcrRetentionDays = o.optInt("screenOcrRetentionDays", 7),
                    screenOcrCaptureEnabled = o.optBoolean("screenOcrCaptureEnabled", true),
                    explicitFactsSyncEnabled = o.optBoolean("explicitFactsSyncEnabled", true),
                    dailyFactsSyncEnabled = o.optBoolean("dailyFactsSyncEnabled", true),
                    screenOcrSyncEnabled = o.optBoolean("screenOcrSyncEnabled", false),
                    derivedSummariesSyncEnabled = o.optBoolean("derivedSummariesSyncEnabled", false),
                    updatedAt = o.optLong("updatedAt", nowMs),
                )
            },
            lockState = (root["vault_lock_state"] as? JsonObject)?.let { o ->
                VaultLockStateEntity(
                    id = o.optInt("id", 1),
                    isLocked = o.optBoolean("isLocked", false),
                    requiresPassphrase = o.optBoolean("requiresPassphrase", false),
                    lockedAt = o.optLong("lockedAt", 0L),
                    lastUnlockedAt = o.optLong("lastUnlockedAt", 0L),
                )
            },
        )
    }

    /** Android's optNullableString: null, missing and blank read as null. */
    private fun JsonObject.optNullableString(key: String): String? = optStringOrNull(key)?.takeIf { it.isNotBlank() }

    /** android.util.Base64.decode(NO_WRAP) on a bad value throws; an unreadable column restores empty instead. */
    private fun decodeBase64(text: String): ByteArray =
        if (text.isEmpty()) ByteArray(0) else runCatching { Base64.decode(text.trim()) }.getOrElse { ByteArray(0) }

    private fun JsonObjectBuilder.putIfNotNull(key: String, value: String?) {
        if (value != null) put(key, value)
    }
}
