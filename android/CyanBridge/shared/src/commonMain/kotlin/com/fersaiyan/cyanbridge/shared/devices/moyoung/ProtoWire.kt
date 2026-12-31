package com.fersaiyan.cyanbridge.shared.devices.moyoung

/** Writes the few protobuf field kinds the glasses use. As proto3 does, a zero, false or empty field is left out. */
internal class ProtoWriter {
    private var bytes = ByteArray(0)

    fun uint(field: Int, value: Long): ProtoWriter = apply {
        if (value != 0L) bytes += varint(field.toLong() shl 3) + varint(value)
    }

    fun uint(field: Int, value: Int): ProtoWriter = uint(field, value.toLong() and 0xFFFFFFFFL)

    fun bool(field: Int, value: Boolean): ProtoWriter = uint(field, if (value) 1L else 0L)

    fun text(field: Int, value: String): ProtoWriter = apply {
        val content = value.encodeToByteArray()
        if (content.isNotEmpty()) bytes += varint((field.toLong() shl 3) or LENGTH_DELIMITED) + varint(content.size.toLong()) + content
    }

    fun build(): ByteArray = bytes

    private fun varint(value: Long): ByteArray {
        var rest = value
        val out = mutableListOf<Byte>()
        while (rest and 0x7FL.inv() != 0L) {
            out += ((rest and 0x7F) or 0x80).toByte()
            rest = rest ushr 7
        }
        return (out + rest.toByte()).toByteArray()
    }
}

/** The fields of a protobuf message; the last of a repeated number wins, and what follows a broken field is lost. */
internal class ProtoReader(bytes: ByteArray) {
    private val numbers = mutableMapOf<Int, Long>()
    private val contents = mutableMapOf<Int, ByteArray>()

    init {
        var at = 0
        fun varint(): Long? {
            var value = 0L
            var shift = 0
            while (at < bytes.size && shift < 64) {
                val next = bytes[at++].toLong()
                value = value or ((next and 0x7F) shl shift)
                if (next and 0x80 == 0L) return value
                shift += 7
            }
            return null
        }
        while (at < bytes.size) {
            val key = varint() ?: break
            val field = (key ushr 3).toInt()
            when (key and 7) {
                0L -> numbers[field] = varint() ?: break
                1L -> at += 8
                LENGTH_DELIMITED -> {
                    val size = varint() ?: break
                    if (size < 0 || size > bytes.size - at) break
                    contents[field] = bytes.copyOfRange(at, at + size.toInt())
                    at += size.toInt()
                }
                5L -> at += 4
                else -> break
            }
        }
    }

    fun int(field: Int): Int = numbers[field]?.toInt() ?: 0

    fun bool(field: Int): Boolean = int(field) != 0

    fun bytes(field: Int): ByteArray = contents[field] ?: ByteArray(0)
}

private const val LENGTH_DELIMITED = 2L
