package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import kotlinx.coroutines.Dispatchers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.MGF1ParameterSpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/** The signing-server client over OkHttp and JCA. */
internal fun androidServerAuthClient(config: HeyCyanServerAuthConfig, http: OkHttpClient = OkHttpClient()) =
    HeyCyanServerAuthClient(
        config = config,
        http = HeyCyanAuthHttp { url, body, headers ->
            val request = Request.Builder().url(url)
                .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            headers.forEach { (name, value) -> request.addHeader(name, value) }
            http.newCall(request.build()).execute().use { HeyCyanAuthHttpAnswer(it.code, it.body?.string().orEmpty()) }
        },
        crypto = JcaHeyCyanAuthCrypto,
        dispatcher = Dispatchers.IO,
    )

internal object JcaHeyCyanAuthCrypto : HeyCyanAuthCrypto {
    override fun randomUuid(): String = UUID.randomUUID().toString()

    override fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    override fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, sealed: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }
            .doFinal(sealed)

    override fun newRsaKey(): HeyCyanAuthCrypto.RsaKey {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        return object : HeyCyanAuthCrypto.RsaKey {
            override val publicKeyDer: ByteArray = pair.public.encoded

            override fun unwrapOaep(ciphertext: ByteArray): ByteArray =
                Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").apply {
                    init(
                        Cipher.DECRYPT_MODE,
                        pair.private,
                        OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec("SHA-1"), PSource.PSpecified.DEFAULT),
                    )
                }.doFinal(ciphertext)
        }
    }
}
