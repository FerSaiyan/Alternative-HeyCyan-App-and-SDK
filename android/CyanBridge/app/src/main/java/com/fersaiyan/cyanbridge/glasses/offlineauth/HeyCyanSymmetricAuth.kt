package com.fersaiyan.cyanbridge.glasses.offlineauth

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

 














class HeyCyanSymmetricAuth(
    private val key: ByteArray = HeyCyanAuthProtocol.DEFAULT_LINK_KEY,
    private val cipher: ChallengeCipher = JieLiRcspPlaceholderCipher,
) {
    init {
        require(key.size == 16) { "link key must be 16 bytes" }
    }

     
    fun respondTo(challenge: ByteArray): ByteArray {
        require(challenge.size == HeyCyanAuthProtocol.CHALLENGE_LEN) {
            "challenge must be ${HeyCyanAuthProtocol.CHALLENGE_LEN} bytes"
        }
        return cipher.transform(key, challenge)
    }

     
    fun verify(challenge: ByteArray, response: ByteArray): Boolean =
        respondTo(challenge).contentEquals(response)

     
    fun interface ChallengeCipher {
        fun transform(key: ByteArray, block: ByteArray): ByteArray
    }

     







    object JieLiRcspPlaceholderCipher : ChallengeCipher {
        override fun transform(key: ByteArray, block: ByteArray): ByteArray {
            val state = block.copyOf()
            for (round in 0 until 8) {
                for (i in state.indices) {
                    val mixed = (state[i].toInt() and 0xFF) xor (key[(i + round) % key.size].toInt() and 0xFF)
                     
                    val rotated = ((mixed + round + i) and 0xFF)
                    state[i] = (((rotated shl 1) or (rotated ushr 7)) and 0xFF).toByte()
                }
            }
            return state
        }
    }

     



    object AesEcbCipher : ChallengeCipher {
        override fun transform(key: ByteArray, block: ByteArray): ByteArray =
            Cipher.getInstance("AES/ECB/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
                doFinal(block)
            }
    }

     




    object XteaCipher : ChallengeCipher {
        private const val ROUNDS = 32
        private const val DELTA = 0x9E3779B9.toInt()

        override fun transform(key: ByteArray, block: ByteArray): ByteArray {
            val k = IntArray(4) { readLe(key, it * 4) }
            val out = ByteArray(16)
            encryptBlock(k, readLe(block, 0), readLe(block, 4)).let { (v0, v1) ->
                writeLe(out, 0, v0); writeLe(out, 4, v1)
            }
            encryptBlock(k, readLe(block, 8), readLe(block, 12)).let { (v0, v1) ->
                writeLe(out, 8, v0); writeLe(out, 12, v1)
            }
            return out
        }

        private fun encryptBlock(k: IntArray, x0: Int, x1: Int): Pair<Int, Int> {
            var v0 = x0
            var v1 = x1
            var sum = 0
            repeat(ROUNDS) {
                v0 += ((v1 shl 4) xor (v1 ushr 5)) + v1 xor (sum + k[sum and 3])
                sum += DELTA
                v1 += ((v0 shl 4) xor (v0 ushr 5)) + v0 xor (sum + k[(sum ushr 11) and 3])
            }
            return v0 to v1
        }

        private fun readLe(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)

        private fun writeLe(b: ByteArray, off: Int, v: Int) {
            b[off] = v.toByte()
            b[off + 1] = (v ushr 8).toByte()
            b[off + 2] = (v ushr 16).toByte()
            b[off + 3] = (v ushr 24).toByte()
        }
    }
}
