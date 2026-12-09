package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.data.local.iosAppDatabase
import com.fersaiyan.cyanbridge.shared.memoryvault.MemoryVaultMaintenance
import com.fersaiyan.cyanbridge.shared.memoryvault.crypto.CipherEnvelope
import com.fersaiyan.cyanbridge.shared.memoryvault.crypto.VaultCrypto
import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs.VaultKeys
import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs.VaultLock
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * The memory vault lock on iOS, with Android's semantics (VaultLockStateManager + VaultKeyManager): a random master
 * key held by the device (Android: wrapped by the Keystore; iOS: the Keychain, this device only) and, once a
 * passphrase is set, also wrapped with a PBKDF2 key of that passphrase (AES-GCM, the same `nonce:ciphertext`
 * base64 blob and preferences as Android, so the setting moves with a backup). Locking forgets the unwrapped key;
 * unlocking unwraps it again with the device, or with the passphrase while one is required.
 */
@OptIn(ExperimentalEncodingApi::class)
internal object IosVaultLock : SharedVaultControl {
    private const val KEY_MASTER = "vault_master_key"

    // An earlier iOS build stored only a PBKDF2 verifier of the passphrase in the Keychain.
    private const val LEGACY_SALT = "vault_passphrase_salt"
    private const val LEGACY_VERIFIER = "vault_passphrase_verifier"

    private var cachedMaster: ByteArray? = null
    private val maintenance get() = MemoryVaultMaintenance(iosAppDatabase)
    private val bridge get() = IosSecurityRegistry.bridge

    override fun isLocked(): Boolean = VaultLock.locked.get()

    override fun requiresPassphrase(): Boolean = VaultKeys.requiresPassphrase.get() || hasLegacyPassphrase()

    override suspend fun lock() {
        val now = platformCurrentTimeMillis()
        VaultLock.locked.set(true)
        VaultLock.lockedAt.set(now)
        dropCache()
        persist()
    }

    override suspend fun unlockWithDevice(): Boolean {
        if (!ensureMasterKeyExists() || requiresPassphrase()) return false
        val master = deviceMasterKey() ?: return false
        replaceCached(master)
        markUnlocked()
        return true
    }

    override suspend fun unlockWithPassphrase(passphrase: String): Boolean {
        if (!ensureMasterKeyExists()) return false
        val chars = passphrase.toCharArray()
        if (VaultKeys.masterPassWrapped.get().isNullOrBlank() && hasLegacyPassphrase()) {
            // The old verifier matches: unlock and keep the passphrase the Android way from now on.
            if (!legacyPassphraseMatches(chars)) return false
            val master = deviceMasterKey() ?: return false
            if (!storePassphraseWrappedKey(master, chars)) return false
            deleteLegacyPassphrase()
            replaceCached(master)
            markUnlocked()
            return true
        }
        val salt = VaultKeys.passphraseSalt.get()?.let { runCatching { Base64.decode(it) }.getOrNull() } ?: return false
        val blob = decodeBlob(VaultKeys.masterPassWrapped.get()) ?: return false
        val derived = runCatching { VaultCrypto.derivePassphraseKey(chars, salt) }.getOrNull() ?: return false
        val master = runCatching {
            VaultCrypto.decryptAesGcm(derived, CipherEnvelope(version = 1, nonce = blob.first, ciphertext = blob.second))
        }.getOrNull()
        VaultCrypto.destroy(derived)
        if (master == null) return false
        replaceCached(master)
        markUnlocked()
        return true
    }

    override suspend fun setPassphrase(passphrase: String): Boolean {
        val master = unlockedMasterKey() ?: return false
        val stored = storePassphraseWrappedKey(master, passphrase.toCharArray())
        VaultCrypto.destroy(master)
        if (!stored) return false
        deleteLegacyPassphrase()
        VaultLock.locked.set(true)
        dropCache()
        persist()
        return true
    }

    override suspend fun clearPassphrase() {
        VaultKeys.requiresPassphrase.set(false)
        VaultKeys.passphraseSalt.set(null)
        VaultKeys.masterPassWrapped.set(null)
        deleteLegacyPassphrase()
        persist()
    }

    /** Android LocalAgentMemoryStore.resetVault: every vault table, then the lock state and keys. */
    override suspend fun reset() {
        runCatching { maintenance.resetAllVaultTables() }
        clearAll()
    }

    /** Android VaultLockStateManager.clearAll: lock preferences, keys and the stored lock state. */
    suspend fun clearAll() {
        dropCache()
        VaultLock.store().clear()
        VaultKeys.store().clear()
        bridge?.keychainDelete(KEY_MASTER)
        deleteLegacyPassphrase()
        runCatching { maintenance.deleteLockState() }
    }

    private fun ensureMasterKeyExists(): Boolean {
        val keychain = bridge ?: return false
        if (keychain.keychainGet(KEY_MASTER) != null) return true
        val master = VaultCrypto.newAesKeyBytes()
        val saved = keychain.keychainSet(KEY_MASTER, master.toNSData())
        VaultCrypto.destroy(master)
        return saved
    }

    private fun deviceMasterKey(): ByteArray? = bridge?.keychainGet(KEY_MASTER)?.toKotlinBytes()

    /** Android VaultKeyManager.getUnlockedMasterKey: the cached key, else the device key while no passphrase is set. */
    private fun unlockedMasterKey(): ByteArray? {
        cachedMaster?.let { return it.copyOf() }
        if (requiresPassphrase() || !ensureMasterKeyExists()) return null
        val master = deviceMasterKey() ?: return null
        replaceCached(master)
        return cachedMaster?.copyOf()
    }

    private fun storePassphraseWrappedKey(master: ByteArray, passphrase: CharArray): Boolean {
        val salt = VaultCrypto.randomBytes(16)
        val derived = runCatching { VaultCrypto.derivePassphraseKey(passphrase, salt) }.getOrNull() ?: return false
        val envelope = runCatching { VaultCrypto.encryptAesGcm(derived, master) }.getOrNull()
        VaultCrypto.destroy(derived)
        if (envelope == null) return false
        VaultKeys.requiresPassphrase.set(true)
        VaultKeys.passphraseSalt.set(Base64.encode(salt))
        VaultKeys.masterPassWrapped.set(Base64.encode(envelope.nonce) + ":" + Base64.encode(envelope.ciphertext))
        return true
    }

    private fun decodeBlob(raw: String?): Pair<ByteArray, ByteArray>? {
        val parts = raw?.trim().orEmpty().split(':')
        if (parts.size != 2) return null
        return runCatching { Base64.decode(parts[0]) to Base64.decode(parts[1]) }.getOrNull()
    }

    private fun hasLegacyPassphrase(): Boolean = bridge?.keychainGet(LEGACY_VERIFIER) != null

    private fun legacyPassphraseMatches(passphrase: CharArray): Boolean {
        val keychain = bridge ?: return false
        val salt = keychain.keychainGet(LEGACY_SALT)?.toKotlinBytes() ?: return false
        val expected = keychain.keychainGet(LEGACY_VERIFIER)?.toKotlinBytes() ?: return false
        return runCatching { VaultCrypto.derivePassphraseKey(passphrase, salt) }.getOrNull()?.contentEquals(expected) == true
    }

    private fun deleteLegacyPassphrase() {
        bridge?.let {
            it.keychainDelete(LEGACY_SALT)
            it.keychainDelete(LEGACY_VERIFIER)
        }
    }

    private suspend fun markUnlocked() {
        VaultLock.locked.set(false)
        VaultLock.lastUnlockedAt.set(platformCurrentTimeMillis())
        persist()
    }

    private fun replaceCached(bytes: ByteArray) {
        VaultCrypto.destroy(cachedMaster)
        cachedMaster = bytes.copyOf()
        VaultCrypto.destroy(bytes)
    }

    private fun dropCache() {
        VaultCrypto.destroy(cachedMaster)
        cachedMaster = null
    }

    /** Android VaultLockStateManager.persist: the lock state row of the vault tables. */
    private suspend fun persist() {
        runCatching {
            maintenance.saveLockState(
                isLocked = VaultLock.locked.get(),
                requiresPassphrase = requiresPassphrase(),
                lockedAt = VaultLock.lockedAt.get(),
                lastUnlockedAt = VaultLock.lastUnlockedAt.get(),
            )
        }
    }
}
