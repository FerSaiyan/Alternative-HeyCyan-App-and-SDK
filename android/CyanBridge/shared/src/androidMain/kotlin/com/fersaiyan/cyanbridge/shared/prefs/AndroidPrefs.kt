package com.fersaiyan.cyanbridge.shared.prefs

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException

/** The SharedPreferences behind this file; a secure file opens its Keystore-encrypted copy (once per process). */
fun PrefsFile.sharedPreferences(context: Context): SharedPreferences {
    if (!secure) return context.getSharedPreferences(name, Context.MODE_PRIVATE)
    return SecurePreferences.get(context, name)
}

/**
 * The encrypted SharedPreferences of the [PrefsFile.secure] files, one instance per file and process. Opening one reads
 * the Keystore master key and decrypts the Tink keyset, which took seconds on a busy phone and ran on every secure read
 * (2.6.0 ANR on a Blu VIEW PRO 5G). [warm] opens them off the main thread at app start.
 */
object SecurePreferences {
    private const val TAG = "SecurePreferences"
    private val opened = ConcurrentHashMap<String, SharedPreferences>()
    private val lock = Any()

    /** Opens the encrypted file [name]; replaceable in tests (no Android Keystore there). */
    @VisibleForTesting
    var opener: (Context, String) -> SharedPreferences = ::openEncrypted

    fun get(context: Context, name: String): SharedPreferences {
        opened[name]?.let { return it }
        val appContext = context.applicationContext ?: context
        return synchronized(lock) {
            opened[name] ?: open(appContext, name).also { opened[name] = it }
        }
    }

    /** Opens [files] on the calling (background) thread so the first read on the main thread finds them open. */
    fun warm(context: Context, files: List<PrefsFile>) {
        files.filter { it.secure }.forEach { file ->
            runCatching { get(context, file.name) }.onFailure { Log.w(TAG, "Could not open ${file.name}", it) }
        }
    }

    private fun open(context: Context, name: String): SharedPreferences = try {
        opener(context, name)
    } catch (err: Exception) {
        if (!err.isBadTag()) throw err
        // The file can't be decrypted any more (restored from a backup, Keystore key replaced): its values are lost
        // already. Start it over once rather than failing every read.
        // The unreadable file is kept as <name>.undecryptable-<time>.xml (never overwritten) for support.
        Log.w(TAG, "$name can't be decrypted; recreating it empty", err)
        runCatching {
            val dir = java.io.File(context.applicationInfo.dataDir, "shared_prefs")
            val file = java.io.File(dir, "$name.xml")
            if (file.exists()) file.renameTo(java.io.File(dir, "$name.undecryptable-${System.currentTimeMillis()}.xml"))
        }.onFailure { Log.w(TAG, "Could not keep the unreadable $name", it) }
        context.deleteSharedPreferences(name)
        opener(context, name)
    }

    private fun Throwable.isBadTag(): Boolean =
        generateSequence(this) { it.cause }.take(8).any { it is AEADBadTagException }

    private fun openEncrypted(context: Context, name: String): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            name,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    @VisibleForTesting
    fun clearForTest() = opened.clear()
}

fun PrefsFile.store(context: Context): PlatformPreferences = PlatformPreferences(sharedPreferences(context))

/** Applies the writes in [block] as one edit; see [PlatformPreferences.edit]. */
fun PrefsFile.edit(context: Context, commit: Boolean = false, block: PlatformPreferences.() -> Unit): Boolean =
    store(context).edit(commit, block)

fun PrefsFile.clear(context: Context) = store(context).clear()

operator fun <T> PrefValue<T>.get(context: Context): T = read(file.store(context))

operator fun <T> PrefValue<T>.set(context: Context, value: T) = write(file.store(context), value)

fun Pref<*>.isSet(context: Context): Boolean = isSet(file.store(context))

fun Pref<*>.remove(context: Context) = remove(file.store(context))
