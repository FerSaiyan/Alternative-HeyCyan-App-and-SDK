package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.MGF1ParameterSpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/**
 * OkHttp client for the HeyCyan device-auth signing endpoints, building the request envelope the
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
 * NOTE: the RSA unwrap uses `RSA/ECB/OAEPWithSHA-256AndMGF1Padding`; the MGF1 inner digest is
 * parameterized by [oaepMgf1Digest] (default SHA-1). Change it if a deployment requires SHA-256.
 */
class HeyCyanServerAuthClient(
    private val config: HeyCyanServerAuthConfig,
    private val globalRegion: Boolean = true,
    private val http: OkHttpClient = OkHttpClient(),
    private val oaepMgf1Digest: String = "SHA-1",
) : HeyCyanServerAuthApi {

    private val base: String get() = config.baseUrlFor(globalRegion).trimEnd('/') + "/"

    @Volatile private var credentials: HeyCyanAppCredentials? = null

    override suspend fun fetchTicket(mac: String, challenge: ByteArray): ServerSignedTicket =
        withContext(Dispatchers.IO) { fetch("sdk/ai/device/ticket", mac, challenge, offline = true) }

    override suspend fun fetchOnlineAuth(mac: String, challenge: ByteArray): ServerSignedTicket =
        withContext(Dispatchers.IO) { fetch("sdk/ai/device/auth", mac, challenge, offline = false) }

    private fun fetch(path: String, mac: String, challenge: ByteArray, offline: Boolean): ServerSignedTicket {
        val creds = ensureCredentials()
        val normalizedMac = HeyCyanTicketCache.normalize(mac)
        val bodyJson = JSONObject()
            .put("mac", normalizedMac)
            .put("challenge", HeyCyanSignatureCodec.encodeHex(challenge)) // lowercase hex of the glasses' bytes
            .toString()
        val body = bodyJson.toByteArray(Charsets.UTF_8)
        val target = "/" + base.toHttpPath() + path
        val signer = HeyCyanRequestSigner(creds.keyId, creds.apiSecret)
        // Guest sessions sign with the guest JWT returned by getGlassesKey; account sessions fall back
        // to the configured account token.
        val headers = signer.headers("POST", target, body, creds.requestToken)

        val reqBuilder = Request.Builder().url(base + path)
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        headers.forEach { (k, v) -> reqBuilder.addHeader(k, v) }

        val respBody = http.newCall(reqBuilder.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw HeyCyanServerAuthException(
                    reasonForHttp(resp.code), "device-auth HTTP ${resp.code}: ${text.take(200)}",
                )
            }
            text
        }
        return parseTicket(normalizedMac, respBody, offline)
    }

    private fun parseTicket(mac: String, json: String, offline: Boolean): ServerSignedTicket {
        val root = runCatching { JSONObject(json) }.getOrElse {
            throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "non-JSON response")
        }
        val retCode = root.optInt("retCode", root.optInt("code", 0))
        if (retCode != 0) {
            val reason = if (retCode == 401) HeyCyanServerAuthException.Reason.TOKEN_REJECTED
            else HeyCyanServerAuthException.Reason.SERVER_ERROR
            throw HeyCyanServerAuthException(reason, "device-auth retCode=$retCode: ${root.optString("msg")}")
        }
        val data = root.optJSONObject("data")
            ?: throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "missing data")

        val sigField = if (offline) "ticketSignature" else "signature"
        val issuedField = if (offline) "ticketIssued" else "issued"
        val expiresField = if (offline) "ticketExpires" else "expires"

        val sigStr = data.optString(sigField).ifBlank { data.optString("signature") }
        val signature = runCatching { HeyCyanSignatureCodec.decodeSignature(sigStr) }.getOrElse {
            throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "signature != 256 bytes")
        }
        // The server returns issued/expires in DEVICE-EPOCH seconds. Convert to Unix here
        // (fromServerDeviceEpoch); the frame builder re-applies the offset for the wire.
        val issuedDevice = data.optLong(issuedField).takeIf { it > 0 }
            ?: HeyCyanServerAuthFrames.toDeviceEpoch(System.currentTimeMillis() / 1000)
        val expiresDevice = data.optLong(expiresField).takeIf { it > 0 }
            ?: throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "missing expiry")
        return ServerSignedTicket.fromServerDeviceEpoch(mac, issuedDevice, expiresDevice, signature)
    }

    // ---- getGlassesKey bootstrap -------------------------------------------------------------

    @Synchronized
    private fun ensureCredentials(): HeyCyanAppCredentials {
        credentials?.let { if (it.isUsable && !it.isExpired()) return it }
        val fresh = provision()
        credentials = fresh
        return fresh
    }

    private fun provision(): HeyCyanAppCredentials {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(keyPair.public.encoded) // X.509 SubjectPublicKeyInfo DER
        val reqJson = JSONObject()
            .put("keyType", "glassesKey")
            .put("publicKey", pubB64)
            .put("type", 1)
            .put("app", config.appId)
            .toString()
        // getGlassesKey is exempt from the v2 signature (POST /encryption/getGlassesKey); the token
        // header is the only credential it needs. It returns the per-session signing credential.
        val body = reqJson.toByteArray(Charsets.UTF_8)
        val req = Request.Builder().url(base + "encryption/getGlassesKey")
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .addHeader("token", config.accountToken)
            .build()
        val text = http.newCall(req).execute().use { resp ->
            val t = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw HeyCyanServerAuthException(
                    reasonForHttp(resp.code), "getGlassesKey HTTP ${resp.code}: ${t.take(200)}",
                )
            }
            t
        }
        return parseGlassesKey(text, keyPair)
    }

    private fun parseGlassesKey(json: String, keyPair: KeyPair): HeyCyanAppCredentials {
        val root = runCatching { JSONObject(json) }.getOrElse {
            throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "getGlassesKey non-JSON")
        }
        val retCode = root.optInt("retCode", 0)
        if (retCode != 0) {
            val reason = if (retCode == 401 || retCode == 403) {
                HeyCyanServerAuthException.Reason.TOKEN_REJECTED
            } else {
                HeyCyanServerAuthException.Reason.NOT_AUTHORIZED
            }
            val message = root.optString("message").ifBlank { root.optString("msg") }
            throw HeyCyanServerAuthException(reason, "getGlassesKey retCode=$retCode: $message")
        }
        val data = root.optJSONObject("data")
            ?: root.optJSONArray("data")?.optJSONObject(0)
            ?: throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "getGlassesKey missing data")
        val signatureVersion = data.optInt("signatureVersion", 0)
        if (signatureVersion != 2) {
            throw HeyCyanServerAuthException(
                HeyCyanServerAuthException.Reason.BAD_RESPONSE,
                "getGlassesKey signatureVersion=$signatureVersion (v2 required)",
            )
        }
        val keyId = data.optString("keyId")
        if (!isUuid(keyId)) {
            throw HeyCyanServerAuthException(
                HeyCyanServerAuthException.Reason.BAD_RESPONSE, "getGlassesKey keyId is not a UUID",
            )
        }
        val encryptedAesKey = data.optString("encryptedAESKey")
        val iv = data.optString("iv")
        val encryptedSigningKey = data.optString("encryptedApiKey")
        if (encryptedAesKey.isBlank() || iv.isBlank() || encryptedSigningKey.isBlank()) {
            throw HeyCyanServerAuthException(
                HeyCyanServerAuthException.Reason.BAD_RESPONSE, "getGlassesKey missing wrapped key fields",
            )
        }
        val aesKey = rsaUnwrapBytes(encryptedAesKey, keyPair)
        val signingKey = aesGcmDecrypt(encryptedSigningKey, aesKey, iv)
        if (signingKey.isBlank()) {
            throw HeyCyanServerAuthException(
                HeyCyanServerAuthException.Reason.BAD_RESPONSE, "getGlassesKey empty signing key",
            )
        }
        val expiresAtSeconds = data.optLong("expiresAt", 0L)
        val expiresAtMs = if (expiresAtSeconds in 1..(Long.MAX_VALUE / 1000)) expiresAtSeconds * 1000 else 0L
        val guestJwt = data.optString("guestJwt")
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

    private fun rsaUnwrapBytes(b64: String, keyPair: KeyPair): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        val spec = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec(oaepMgf1Digest), PSource.PSpecified.DEFAULT)
        cipher.init(Cipher.DECRYPT_MODE, keyPair.private, spec)
        return cipher.doFinal(Base64.getDecoder().decode(b64))
    }

    private fun aesGcmDecrypt(b64Ciphertext: String, aesKey: ByteArray, b64Iv: String): String {
        val iv = Base64.getDecoder().decode(b64Iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(Base64.getDecoder().decode(b64Ciphertext)), Charsets.UTF_8)
    }

    private fun isUuid(value: String): Boolean =
        value.isNotBlank() && runCatching { java.util.UUID.fromString(value) }.isSuccess

    private fun reasonForHttp(code: Int) = when (code) {
        401, 403 -> HeyCyanServerAuthException.Reason.TOKEN_REJECTED
        else -> HeyCyanServerAuthException.Reason.SERVER_ERROR
    }

    private fun String.toHttpPath(): String =
        substringAfter("://").substringAfter('/', "")
}
