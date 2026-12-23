package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanAuthCrypto
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.RsaFormats
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CCHmac
import platform.CoreCrypto.CC_SHA1
import platform.CoreCrypto.CC_SHA1_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA256
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.CoreCrypto.kCCHmacAlgSHA256
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSNumber
import platform.Foundation.NSUUID
import platform.Security.SecKeyCopyExternalRepresentation
import platform.Security.SecKeyCopyPublicKey
import platform.Security.SecKeyCreateDecryptedData
import platform.Security.SecKeyCreateRandomKey
import platform.Security.SecKeyRef
import platform.Security.kSecAttrKeySizeInBits
import platform.Security.kSecAttrKeyType
import platform.Security.kSecAttrKeyTypeRSA
import platform.Security.kSecKeyAlgorithmRSAEncryptionRaw
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner

/** The activation's cryptography on iOS: CommonCrypto hashes, Security's RSA, and the host's CryptoKit AES-GCM. */
@OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)
internal object IosHeyCyanAuthCrypto : HeyCyanAuthCrypto {
    override fun randomUuid(): String = NSUUID().UUIDString.lowercase()

    override fun sha256(data: ByteArray): ByteArray = digest(CC_SHA256_DIGEST_LENGTH) { out ->
        data.withBytes { CC_SHA256(it, data.size.toUInt(), out) }
    }

    private fun sha1(data: ByteArray): ByteArray = digest(CC_SHA1_DIGEST_LENGTH) { out ->
        data.withBytes { CC_SHA1(it, data.size.toUInt(), out) }
    }

    override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = digest(CC_SHA256_DIGEST_LENGTH) { out ->
        key.withBytes { keyBytes ->
            data.withBytes { CCHmac(kCCHmacAlgSHA256, keyBytes, key.size.toULong(), it, data.size.toULong(), out) }
        }
    }

    override fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, sealed: ByteArray): ByteArray =
        IosSecurityRegistry.require().openAesGcm(key.toNSData(), iv.toNSData(), sealed.toNSData(), null)?.toKotlinBytes()
            ?: error("AES-GCM tag does not match")

    override fun newRsaKey(): HeyCyanAuthCrypto.RsaKey {
        val attributes = CFDictionaryCreateMutable(null, 2, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        val bits = CFBridgingRetain(NSNumber(int = RsaFormats.MODULUS_BYTES * 8))
        val key = try {
            CFDictionarySetValue(attributes, kSecAttrKeyType, kSecAttrKeyTypeRSA)
            CFDictionarySetValue(attributes, kSecAttrKeySizeInBits, bits)
            SecKeyCreateRandomKey(attributes, null)
        } finally {
            CFRelease(bits)
            CFRelease(attributes)
        } ?: error("could not create an RSA key")
        return SessionRsaKey(key)
    }

    private class SessionRsaKey(private val key: SecKeyRef) : HeyCyanAuthCrypto.RsaKey {
        @Suppress("unused")
        private val releaseKey = createCleaner(key) { CFRelease(it) }

        override val publicKeyDer: ByteArray = run {
            val publicKey = SecKeyCopyPublicKey(key) ?: error("the RSA key has no public part")
            try {
                val pkcs1 = CFBridgingRelease(SecKeyCopyExternalRepresentation(publicKey, null)) as? NSData
                    ?: error("could not export the RSA public key")
                RsaFormats.subjectPublicKeyInfo(pkcs1.toKotlinBytes())
            } finally {
                CFRelease(publicKey)
            }
        }

        /** iOS's own OAEP algorithms use one hash for the label and MGF1; the server mixes SHA-256 and SHA-1. */
        override fun unwrapOaep(ciphertext: ByteArray): ByteArray {
            val input = CFBridgingRetain(ciphertext.toNSData())
            val raw = try {
                CFBridgingRelease(SecKeyCreateDecryptedData(key, kSecKeyAlgorithmRSAEncryptionRaw, input?.reinterpret(), null)) as? NSData
            } finally {
                CFRelease(input)
            } ?: error("RSA decryption failed")
            val bytes = raw.toKotlinBytes()
            // Leading zero bytes may be missing from the raw number.
            val block = ByteArray(maxOf(RsaFormats.MODULUS_BYTES, bytes.size)).also { bytes.copyInto(it, it.size - bytes.size) }
            return RsaFormats.oaepUnpad(block, ::sha256, ::sha1)
        }
    }

    private fun digest(length: Int, fill: (CPointer<UByteVar>) -> Unit): ByteArray =
        ByteArray(length).also { out -> out.usePinned { fill(it.addressOf(0).reinterpret()) } }

    /** Pins the bytes; an empty array has no address, so it gets a dummy one with length 0. */
    private fun ByteArray.withBytes(block: (CPointer<UByteVar>) -> Unit) {
        (if (isEmpty()) ByteArray(1) else this).usePinned { block(it.addressOf(0).reinterpret()) }
    }
}
