package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

/** One JSON POST with exactly the given headers and body bytes; throws when no answer came. */
fun interface HeyCyanAuthHttp {
    suspend fun post(url: String, body: ByteArray, headers: Map<String, String>): HeyCyanAuthHttpAnswer
}

class HeyCyanAuthHttpAnswer(val code: Int, val body: String) {
    val isSuccessful: Boolean get() = code in 200..299
}

/**
 * Client for the HeyCyan device-auth signing endpoints, building the request envelope the
 * endpoints require:
 *
 *  - Bootstrap `POST {base}encryption/getGlassesKey` with our generated RSA-2048 public key and the
 *    configured app id. That endpoint is exempt from the v2 signature and is authenticated only by
 *    the account/guest token; it returns a per-session key id, an RSA-OAEP-wrapped AES key, and an
 *    AES-GCM-wrapped 43-character signing key, which we unwrap with the in-memory private key.
 *  - `POST {base}sdk/ai/device/ticket` (and `.../device/auth`) with a **plaintext JSON** body
 *    `{"mac","challenge"}` and the signed headers from [HeyCyanRequestSigner]. Response is plaintext
 *    JSON `DeviceAuthData`; `signature`/`ticketSignature` base64-decode to the 256-byte RSA signature.
 *
 * No HeyCyan secret is ever hard-coded here: the signing key is issued at runtime by getGlassesKey and
 * kept only in memory. The only build-time credential is the account/guest token that starts the
 * chain (supplied via build config).
 *
 * The platform supplies the HTTP call and the cryptography; the protocol is the same on both.
 */
class HeyCyanServerAuthClient(
    private val config: HeyCyanServerAuthConfig,
    private val http: HeyCyanAuthHttp,
    private val crypto: HeyCyanAuthCrypto,
    private val dispatcher: CoroutineDispatcher,
    private val globalRegion: Boolean = true,
) : HeyCyanServerAuthApi {

    private val base: String get() = config.baseUrlFor(globalRegion).trimEnd('/') + "/"

    private val credentialsLock = Mutex()
    private var credentials: HeyCyanAppCredentials? = null

    override suspend fun fetchTicket(mac: String, challenge: ByteArray): ServerSignedTicket =
        withContext(dispatcher) { fetch("sdk/ai/device/ticket", mac, challenge, offline = true) }

    override suspend fun fetchOnlineAuth(mac: String, challenge: ByteArray): ServerSignedTicket =
        withContext(dispatcher) { fetch("sdk/ai/device/auth", mac, challenge, offline = false) }

    private suspend fun fetch(path: String, mac: String, challenge: ByteArray, offline: Boolean): ServerSignedTicket {
        val creds = ensureCredentials()
        val normalizedMac = HeyCyanTicketCache.normalize(mac)
        val body = buildJsonObject {
            put("mac", normalizedMac)
            put("challenge", HeyCyanSignatureCodec.encodeHex(challenge)) // lowercase hex of the glasses' bytes
        }.toString().encodeToByteArray()
        val target = "/" + base.toHttpPath() + path
        val signer = HeyCyanRequestSigner(creds.keyId, creds.apiSecret, crypto)
        // Guest sessions sign with the guest JWT returned by getGlassesKey; account sessions fall back
        // to the configured account token.
        val answer = http.post(base + path, body, signer.headers("POST", target, body, creds.requestToken))
        if (!answer.isSuccessful) {
            throw HeyCyanServerAuthException(
                reasonForHttp(answer.code), "device-auth HTTP ${answer.code}: ${answer.body.take(200)}",
            )
        }
        val respBody = answer.body
        return parseTicket(normalizedMac, respBody, offline)
    }

    private fun parseTicket(mac: String, json: String, offline: Boolean): ServerSignedTicket {
        val root = runCatching { Json.parseToJsonElement(json) as JsonObject }.getOrElse {
            throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "non-JSON response")
        }
        val retCode = root.int("retCode", root.int("code", 0))
        if (retCode != 0) {
            val reason = if (retCode == 401) HeyCyanServerAuthException.Reason.TOKEN_REJECTED
            else HeyCyanServerAuthException.Reason.SERVER_ERROR
            throw HeyCyanServerAuthException(reason, "device-auth retCode=$retCode: ${root.string("msg")}")
        }
        val data = root["data"] as? JsonObject
            ?: throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "missing data")

        val sigField = if (offline) "ticketSignature" else "signature"
        val issuedField = if (offline) "ticketIssued" else "issued"
        val expiresField = if (offline) "ticketExpires" else "expires"

        val sigStr = data.string(sigField).ifBlank { data.string("signature") }
        val signature = runCatching { HeyCyanSignatureCodec.decodeSignature(sigStr) }.getOrElse {
            throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "signature != 256 bytes")
        }
        // The server returns issued/expires in DEVICE-EPOCH seconds. Convert to Unix here
        // (fromServerDeviceEpoch); the frame builder re-applies the offset for the wire.
        val issuedDevice = data.long(issuedField).takeIf { it > 0 }
            ?: HeyCyanServerAuthFrames.toDeviceEpoch(platformCurrentTimeMillis() / 1000)
        val expiresDevice = data.long(expiresField).takeIf { it > 0 }
            ?: throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "missing expiry")
        return ServerSignedTicket.fromServerDeviceEpoch(mac, issuedDevice, expiresDevice, signature)
    }

    // ---- getGlassesKey bootstrap -------------------------------------------------------------

    private suspend fun ensureCredentials(): HeyCyanAppCredentials = credentialsLock.withLock {
        credentials?.takeIf { it.isUsable && !it.isExpired() } ?: provision().also { credentials = it }
    }

    private suspend fun provision(): HeyCyanAppCredentials {
        val rsaKey = crypto.newRsaKey()
        // getGlassesKey is exempt from the v2 signature (POST /encryption/getGlassesKey); the token
        // header is the only credential it needs. It returns the per-session signing credential.
        val body = buildJsonObject {
            put("keyType", "glassesKey")
            put("publicKey", Base64.Default.encode(rsaKey.publicKeyDer))
            put("type", 1)
            put("app", config.appId)
        }.toString().encodeToByteArray()
        val answer = http.post(base + "encryption/getGlassesKey", body, mapOf("token" to config.accountToken))
        if (!answer.isSuccessful) {
            throw HeyCyanServerAuthException(
                reasonForHttp(answer.code), "getGlassesKey HTTP ${answer.code}: ${answer.body.take(200)}",
            )
        }
        return parseGlassesKey(answer.body, rsaKey)
    }

    private fun parseGlassesKey(json: String, rsaKey: HeyCyanAuthCrypto.RsaKey): HeyCyanAppCredentials {
        val root = runCatching { Json.parseToJsonElement(json) as JsonObject }.getOrElse {
            throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "getGlassesKey non-JSON")
        }
        val retCode = root.int("retCode", 0)
        if (retCode != 0) {
            val reason = if (retCode == 401 || retCode == 403) {
                HeyCyanServerAuthException.Reason.TOKEN_REJECTED
            } else {
                HeyCyanServerAuthException.Reason.NOT_AUTHORIZED
            }
            val message = root.string("message").ifBlank { root.string("msg") }
            throw HeyCyanServerAuthException(reason, "getGlassesKey retCode=$retCode: $message")
        }
        val data = root["data"] as? JsonObject
            ?: (root["data"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "getGlassesKey missing data")
        val signatureVersion = data.int("signatureVersion", 0)
        if (signatureVersion != 2) {
            throw HeyCyanServerAuthException(
                HeyCyanServerAuthException.Reason.BAD_RESPONSE,
                "getGlassesKey signatureVersion=$signatureVersion (v2 required)",
            )
        }
        val keyId = data.string("keyId")
        if (!isUuid(keyId)) {
            throw HeyCyanServerAuthException(
                HeyCyanServerAuthException.Reason.BAD_RESPONSE, "getGlassesKey keyId is not a UUID",
            )
        }
        val encryptedAesKey = data.string("encryptedAESKey")
        val iv = data.string("iv")
        val encryptedSigningKey = data.string("encryptedApiKey")
        if (encryptedAesKey.isBlank() || iv.isBlank() || encryptedSigningKey.isBlank()) {
            throw HeyCyanServerAuthException(
                HeyCyanServerAuthException.Reason.BAD_RESPONSE, "getGlassesKey missing wrapped key fields",
            )
        }
        val aesKey = rsaKey.unwrapOaep(Base64.Default.decode(encryptedAesKey))
        val signingKey = crypto.aesGcmDecrypt(aesKey, Base64.Default.decode(iv), Base64.Default.decode(encryptedSigningKey))
            .decodeToString()
        if (signingKey.isBlank()) {
            throw HeyCyanServerAuthException(
                HeyCyanServerAuthException.Reason.BAD_RESPONSE, "getGlassesKey empty signing key",
            )
        }
        val expiresAtSeconds = data.long("expiresAt", 0L)
        val expiresAtMs = if (expiresAtSeconds in 1..(Long.MAX_VALUE / 1000)) expiresAtSeconds * 1000 else 0L
        val guestJwt = data.string("guestJwt")
        return HeyCyanAppCredentials(
            keyId = keyId,
            apiSecret = signingKey,
            accountToken = config.accountToken,
            // Guest sessions must present the server-issued JWT on signed requests; account sessions
            // keep using their account token.
            requestToken = guestJwt.ifBlank { config.accountToken },
            expiresAtMs = expiresAtMs,
        )
    }

    private fun isUuid(value: String): Boolean = UUID_PATTERN.matches(value)

    private fun reasonForHttp(code: Int) = when (code) {
        401, 403 -> HeyCyanServerAuthException.Reason.TOKEN_REJECTED
        else -> HeyCyanServerAuthException.Reason.SERVER_ERROR
    }

    private fun String.toHttpPath(): String =
        substringAfter("://").substringAfter('/', "")

    // Values may come as numbers or as text.
    private fun JsonObject.value(key: String): String? = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
    private fun JsonObject.string(key: String): String = value(key).orEmpty()
    private fun JsonObject.long(key: String, fallback: Long = 0L): Long =
        value(key)?.let { it.toLongOrNull() ?: it.toDoubleOrNull()?.toLong() } ?: fallback
    private fun JsonObject.int(key: String, fallback: Int): Int = long(key, fallback.toLong()).toInt()

    private companion object {
        val UUID_PATTERN = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
    }
}
