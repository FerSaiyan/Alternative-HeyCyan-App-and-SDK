package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

 
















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
            .put("challenge", HeyCyanSignatureCodec.encodeHex(challenge))  
            .toString()
        val body = bodyJson.toByteArray(Charsets.UTF_8)
        val target = "/" + base.toHttpPath() + path
        val signer = HeyCyanRequestSigner(creds.keyId, creds.apiSecret)
        val headers = signer.headers("POST", target, body, creds.accountToken)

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
         
         
        val issuedDevice = data.optLong(issuedField).takeIf { it > 0 }
            ?: HeyCyanServerAuthFrames.toDeviceEpoch(System.currentTimeMillis() / 1000)
        val expiresDevice = data.optLong(expiresField).takeIf { it > 0 }
            ?: throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "missing expiry")
        return ServerSignedTicket.fromServerDeviceEpoch(mac, issuedDevice, expiresDevice, signature)
    }

     

    @Synchronized
    private fun ensureCredentials(): HeyCyanAppCredentials {
        credentials?.let { if (it.isUsable && !it.isExpired()) return it }
        val fresh = provision()
        credentials = fresh
        return fresh
    }

    private fun provision(): HeyCyanAppCredentials {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)  
        val reqJson = JSONObject()
            .put("keyType", "aiKeys")
            .put("publicKey", pubB64)
            .put("type", 1)
            .put("app", config.appId)
            .toString()
         
        val body = reqJson.toByteArray(Charsets.UTF_8)
        val target = "/" + base.toHttpPath() + "encryption/getKeys"
        val headers = HeyCyanRequestSigner(config.bootstrapKeyId, config.bootstrapSecret)
            .headers("POST", target, body, config.accountToken)
        val reqBuilder = Request.Builder().url(base + "encryption/getKeys")
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        headers.forEach { (k, v) -> reqBuilder.addHeader(k, v) }
        val req = reqBuilder.build()
        val text = http.newCall(req).execute().use { resp ->
            val t = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw HeyCyanServerAuthException(reasonForHttp(resp.code), "getKeys HTTP ${resp.code}: ${t.take(200)}")
            }
            t
        }
        return parseAppKey(text, keyPair)
    }

    private fun parseAppKey(json: String, keyPair: KeyPair): HeyCyanAppCredentials {
        val root = runCatching { JSONObject(json) }.getOrElse {
            throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "getKeys non-JSON")
        }
        if (root.optInt("retCode", 0) != 0) {
            throw HeyCyanServerAuthException(
                HeyCyanServerAuthException.Reason.NOT_AUTHORIZED,
                "getKeys retCode=${root.optInt("retCode")} (app id not provisioned?)",
            )
        }
         
        val data = root.optJSONObject("data")
            ?: root.optJSONArray("data")?.optJSONObject(0)
            ?: throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "getKeys missing data")
        val apiKey = rsaUnwrap(data.optString("encryptedApiKey"), keyPair)
        val apiSecret = rsaUnwrap(data.optString("encryptedApiSecret"), keyPair)
        if (apiSecret.isBlank()) {
            throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.BAD_RESPONSE, "getKeys missing apiSecret")
        }
         
         
         
        val keyId = data.optString("keyId").ifBlank { java.util.UUID.randomUUID().toString() }
        return HeyCyanAppCredentials(
            keyId = keyId,
            apiSecret = apiSecret,
            apiKey = apiKey,
            accountToken = config.accountToken,
            expiresAtMs = data.optLong("expiresAt", 0L),
        )
    }

    private fun rsaUnwrap(b64: String, keyPair: KeyPair): String {
        if (b64.isBlank()) return ""
        val cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        val spec = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec(oaepMgf1Digest), PSource.PSpecified.DEFAULT)
        cipher.init(Cipher.DECRYPT_MODE, keyPair.private, spec)
        return String(cipher.doFinal(Base64.getDecoder().decode(b64)), Charsets.UTF_8)
    }

    private fun reasonForHttp(code: Int) = when (code) {
        401, 403 -> HeyCyanServerAuthException.Reason.NOT_AUTHORIZED
        else -> HeyCyanServerAuthException.Reason.SERVER_ERROR
    }

    private fun String.toHttpPath(): String =
        substringAfter("://").substringAfter('/', "")
}
