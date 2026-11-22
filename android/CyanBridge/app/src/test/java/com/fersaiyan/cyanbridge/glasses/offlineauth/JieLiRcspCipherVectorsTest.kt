package com.fersaiyan.cyanbridge.glasses.offlineauth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

 





class JieLiRcspCipherVectorsTest {

    private data class Vectors(
        val defaultKey: ByteArray,
        val key2: ByteArray,
        val dir0: List<Pair<ByteArray, ByteArray>>,
        val dir1: List<Pair<ByteArray, ByteArray>>,
        val dir0Key2: List<Pair<ByteArray, ByteArray>>,
    )

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { ((s[it * 2].digitToInt(16) shl 4) or s[it * 2 + 1].digitToInt(16)).toByte() }

     
    private fun loadVectors(): Vectors {
        val text = javaClass.getResourceAsStream("/offlineauth/jlrcsp_vectors.json")!!
            .bufferedReader().readText()

        fun scalar(key: String): String =
            Regex("\"$key\"\\s*:\\s*\"([0-9a-fA-F]+)\"").find(text)!!.groupValues[1]

        fun pairs(key: String): List<Pair<ByteArray, ByteArray>> {
            val arr = Regex("\"$key\"\\s*:\\s*\\[(.*?)\\]\\s*(,\\s*\"|})", RegexOption.DOT_MATCHES_ALL)
                .find(text)!!.groupValues[1]
            return Regex("\\{(.*?)\\}", RegexOption.DOT_MATCHES_ALL).findAll(arr).map { m ->
                val obj = m.groupValues[1]
                val ch = Regex("\"challenge\"\\s*:\\s*\"([0-9a-fA-F]+)\"").find(obj)!!.groupValues[1]
                val rp = Regex("\"response\"\\s*:\\s*\"([0-9a-fA-F]+)\"").find(obj)!!.groupValues[1]
                hex(ch) to hex(rp)
            }.toList()
        }

        return Vectors(
            defaultKey = hex(scalar("default_link_key")),
            key2 = hex(scalar("key2")),
            dir0 = pairs("vectors_dir0_defaultkey"),
            dir1 = pairs("vectors_dir1_defaultkey"),
            dir0Key2 = pairs("vectors_dir0_key2"),
        )
    }

    @Test
    fun reproducesAll66FirmwareVectors() {
        val v = loadVectors()
        val schedDefault = JieLiRcspCipher.keySchedule(v.defaultKey)
        val schedKey2 = JieLiRcspCipher.keySchedule(v.key2)

        var checked = 0
        fun check(vecs: List<Pair<ByteArray, ByteArray>>, sched: ByteArray, dir: Int) {
            for ((challenge, expected) in vecs) {
                val got = JieLiRcspCipher.core(challenge, sched, dir)
                assertEquals(
                    "dir=$dir challenge=${expected.toHex()}",
                    expected.toHex(),
                    got.toHex(),
                )
                checked++
            }
        }
        check(v.dir0, schedDefault, 0)
        check(v.dir1, schedDefault, 1)
        check(v.dir0Key2, schedKey2, 0)

        assertEquals("expected all 66 firmware vectors", 66, checked)
    }

    @Test
    fun defaultCipherDirIsExecutionValidatedDir1() {
         
        assertEquals(1, JieLiRcspCipher.RCSP_DIR)
        val v = loadVectors()
        val challenge = v.dir1.first().first
        val expected = v.dir1.first().second
        assertTrue(JieLiRcspCipher.transform(v.defaultKey, challenge).contentEquals(expected))
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
