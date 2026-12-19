package com.stackv.ble

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 极简 MessagePack 编解码器。
 * 蓝河手表协议载荷是“连续多个 MessagePack 值”的流，而不是单个数组。
 */
object MsgPack {
    private const val TAG_NIL = 0xc0
    private const val TAG_FALSE = 0xc2
    private const val TAG_TRUE = 0xc3
    private const val TAG_BIN8 = 0xc4
    private const val TAG_BIN16 = 0xc5
    private const val TAG_BIN32 = 0xc6
    private const val TAG_EXT8 = 0xc7
    private const val TAG_EXT16 = 0xc8
    private const val TAG_EXT32 = 0xc9
    private const val TAG_FLOAT32 = 0xca
    private const val TAG_FLOAT64 = 0xcb
    private const val TAG_UINT8 = 0xcc
    private const val TAG_UINT16 = 0xcd
    private const val TAG_UINT32 = 0xce
    private const val TAG_UINT64 = 0xcf
    private const val TAG_INT8 = 0xd0
    private const val TAG_INT16 = 0xd1
    private const val TAG_INT32 = 0xd2
    private const val TAG_INT64 = 0xd3
    private const val TAG_FIXEXT1 = 0xd4
    private const val TAG_FIXEXT2 = 0xd5
    private const val TAG_FIXEXT4 = 0xd6
    private const val TAG_FIXEXT8 = 0xd7
    private const val TAG_FIXEXT16 = 0xd8
    private const val TAG_STR8 = 0xd9
    private const val TAG_STR16 = 0xda
    private const val TAG_STR32 = 0xdb
    private const val TAG_ARRAY16 = 0xdc
    private const val TAG_ARRAY32 = 0xdd
    private const val TAG_MAP16 = 0xde
    private const val TAG_MAP32 = 0xdf

    fun encodeValue(value: Any?, out: ByteArrayOutputStream) {
        when (value) {
            null -> out.write(TAG_NIL)
            is Boolean -> out.write(if (value) TAG_TRUE else TAG_FALSE)
            is ByteArray -> {
                val n = value.size
                when {
                    n <= 0xff -> {
                        out.write(TAG_BIN8)
                        out.write(n)
                    }
                    n <= 0xffff -> {
                        out.write(TAG_BIN16)
                        writeU16(out, n)
                    }
                    else -> {
                        out.write(TAG_BIN32)
                        writeU32(out, n)
                    }
                }
                out.write(value)
            }
            is String -> {
                val b = value.toByteArray(Charsets.UTF_8)
                val n = b.size
                when {
                    n <= 31 -> out.write(0xa0 or n)
                    n <= 0xff -> {
                        out.write(TAG_STR8)
                        out.write(n)
                    }
                    n <= 0xffff -> {
                        out.write(TAG_STR16)
                        writeU16(out, n)
                    }
                    else -> {
                        out.write(TAG_STR32)
                        writeU32(out, n)
                    }
                }
                out.write(b)
            }
            is Int -> encodeLong(value.toLong(), out)
            is Long -> encodeLong(value, out)
            is Short -> encodeLong(value.toLong(), out)
            is Byte -> encodeLong(value.toLong(), out)
            is Double -> {
                out.write(TAG_FLOAT64)
                val buf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putDouble(value)
                out.write(buf.array())
            }
            is Float -> {
                out.write(TAG_FLOAT32)
                val buf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putFloat(value)
                out.write(buf.array())
            }
            is List<*> -> {
                val n = value.size
                when {
                    n <= 15 -> out.write(0x90 or n)
                    n <= 0xffff -> {
                        out.write(TAG_ARRAY16)
                        writeU16(out, n)
                    }
                    else -> {
                        out.write(TAG_ARRAY32)
                        writeU32(out, n)
                    }
                }
                for (v in value) encodeValue(v, out)
            }
            is Map<*, *> -> {
                val n = value.size
                if (n <= 0xffff) {
                    out.write(TAG_MAP16); writeU16(out, n)
                } else {
                    out.write(TAG_MAP32); writeU32(out, n)
                }
                for ((k, v) in value) {
                    encodeValue(k, out)
                    encodeValue(v, out)
                }
            }
            else -> encodeValue(value.toString(), out)
        }
    }

    private fun encodeLong(v: Long, out: ByteArrayOutputStream) {
        when {
            v in 0..0x7f -> out.write(v.toInt())
            v in -32..-1 -> out.write(0xe0 or (v.toInt() and 0x1f))
            v in 0..0xff -> { out.write(TAG_UINT8); out.write(v.toInt() and 0xff) }
            v in 0..0xffff -> { out.write(TAG_UINT16); writeU16(out, v.toInt()) }
            v in 0..0xffffffffL -> { out.write(TAG_UINT32); writeU32(out, v.toInt()) }
            v in 0..Long.MAX_VALUE -> { out.write(TAG_UINT64); writeU64(out, v) }
            v in Byte.MIN_VALUE..Byte.MAX_VALUE -> { out.write(TAG_INT8); out.write(v.toInt() and 0xff) }
            v in Short.MIN_VALUE..Short.MAX_VALUE -> { out.write(TAG_INT16); writeU16(out, v.toInt() and 0xffff) }
            v in Int.MIN_VALUE..Int.MAX_VALUE -> { out.write(TAG_INT32); writeU32(out, v.toInt()) }
            else -> { out.write(TAG_INT64); writeU64(out, v) }
        }
    }

    private fun writeU16(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xff)
        out.write(v and 0xff)
    }

    private fun writeU32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xff)
        out.write((v ushr 16) and 0xff)
        out.write((v ushr 8) and 0xff)
        out.write(v and 0xff)
    }

    private fun writeU64(out: ByteArrayOutputStream, v: Long) {
        for (i in 7 downTo 0) out.write(((v ushr (i * 8)) and 0xff).toInt())
    }

    fun encodeValue(value: Any?): ByteArray {
        val out = ByteArrayOutputStream()
        encodeValue(value, out)
        return out.toByteArray()
    }

    /** 编码多个顶层值（连续流） */
    fun encodeStream(values: List<Any?>): ByteArray {
        val out = ByteArrayOutputStream()
        for (v in values) encodeValue(v, out)
        return out.toByteArray()
    }

    class Reader(val data: ByteArray, var pos: Int = 0) {
        fun remaining(): Int = data.size - pos
        fun need(n: Int) {
            if (remaining() < n) throw IllegalArgumentException("msgpack 数据不足: 需要 $n，剩余 ${remaining()}")
        }
        fun u8(): Int { need(1); return data[pos++].toInt() and 0xff }
        fun u16(): Int { need(2); val v = ((data[pos].toInt() and 0xff) shl 8) or (data[pos + 1].toInt() and 0xff); pos += 2; return v }
        fun u32(): Long {
            need(4)
            val v = ((data[pos].toLong() and 0xff) shl 24) or
                ((data[pos + 1].toLong() and 0xff) shl 16) or
                ((data[pos + 2].toLong() and 0xff) shl 8) or
                (data[pos + 3].toLong() and 0xff)
            pos += 4
            return v
        }
        fun u64(): Long {
            need(8)
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (data[pos + i].toLong() and 0xff)
            pos += 8
            return v
        }
        fun bytes(n: Int): ByteArray {
            need(n)
            val b = data.copyOfRange(pos, pos + n)
            pos += n
            return b
        }
    }

    fun decodeValue(r: Reader): Any? {
        val b = r.u8()
        return when {
            b <= 0x7f -> b
            b >= 0xe0 -> (b - 256)
            (b and 0xf0) == 0x80 -> decodeMap(r, b and 0x0f)
            (b and 0xf0) == 0x90 -> decodeArray(r, b and 0x0f)
            (b and 0xe0) == 0xa0 -> String(r.bytes(b and 0x1f), Charsets.UTF_8)
            b == TAG_NIL -> null
            b == TAG_FALSE -> false
            b == TAG_TRUE -> true
            b == TAG_BIN8 -> r.bytes(r.u8())
            b == TAG_BIN16 -> r.bytes(r.u16())
            b == TAG_BIN32 -> r.bytes(r.u32().toInt())
            b == TAG_STR8 -> String(r.bytes(r.u8()), Charsets.UTF_8)
            b == TAG_STR16 -> String(r.bytes(r.u16()), Charsets.UTF_8)
            b == TAG_STR32 -> String(r.bytes(r.u32().toInt()), Charsets.UTF_8)
            b == TAG_ARRAY16 -> decodeArray(r, r.u16())
            b == TAG_ARRAY32 -> decodeArray(r, r.u32().toInt())
            b == TAG_MAP16 -> decodeMap(r, r.u16())
            b == TAG_MAP32 -> decodeMap(r, r.u32().toInt())
            b == TAG_UINT8 -> r.u8()
            b == TAG_UINT16 -> r.u16()
            b == TAG_UINT32 -> r.u32().toInt().toLong()
            b == TAG_UINT64 -> r.u64()
            b == TAG_INT8 -> r.u8().toByte().toInt()
            b == TAG_INT16 -> r.u16().toShort().toInt()
            b == TAG_INT32 -> r.u32().toInt()
            b == TAG_INT64 -> r.u64()
            b == TAG_FLOAT32 -> {
                val bs = r.bytes(4)
                ByteBuffer.wrap(bs).order(ByteOrder.BIG_ENDIAN).float
            }
            b == TAG_FLOAT64 -> {
                val bs = r.bytes(8)
                ByteBuffer.wrap(bs).order(ByteOrder.BIG_ENDIAN).double
            }
            b == TAG_FIXEXT1 -> { r.u8(); r.bytes(1) }
            b == TAG_FIXEXT2 -> { r.u8(); r.bytes(2) }
            b == TAG_FIXEXT4 -> { r.u8(); r.bytes(4) }
            b == TAG_FIXEXT8 -> { r.u8(); r.bytes(8) }
            b == TAG_FIXEXT16 -> { r.u8(); r.bytes(16) }
            b == TAG_EXT8 -> { val n = r.u8(); r.u8(); r.bytes(n) }
            b == TAG_EXT16 -> { val n = r.u16(); r.u8(); r.bytes(n) }
            b == TAG_EXT32 -> { val n = r.u32().toInt(); r.u8(); r.bytes(n) }
            else -> throw IllegalArgumentException("未知 MessagePack 标记 0x${b.toString(16)}")
        }
    }

    private fun decodeArray(r: Reader, n: Int): List<Any?> {
        val list = ArrayList<Any?>(n)
        repeat(n) { list.add(decodeValue(r)) }
        return list
    }

    private fun decodeMap(r: Reader, n: Int): Map<Any?, Any?> {
        val map = LinkedHashMap<Any?, Any?>(n)
        repeat(n) { map[decodeValue(r)] = decodeValue(r) }
        return map
    }

    /** 解码连续值流 */
    fun decodeStream(data: ByteArray): List<Any?> {
        val r = Reader(data)
        val out = ArrayList<Any?>()
        while (r.remaining() > 0) out.add(decodeValue(r))
        return out
    }

    /** 解码单个值，失败则返回 null */
    fun decodeSingle(data: ByteArray): Any? = try {
        val r = Reader(data)
        if (data.isEmpty()) null else decodeValue(r)
    } catch (_: Exception) {
        null
    }

    fun toInt(v: Any?): Int? = when (v) {
        is Int -> v
        is Long -> v.toInt()
        is Short -> v.toInt()
        is Byte -> v.toInt()
        is Double -> v.toInt()
        is Float -> v.toInt()
        is Boolean -> if (v) 1 else 0
        else -> null
    }

    fun toLong(v: Any?): Long? = when (v) {
        is Int -> v.toLong()
        is Long -> v
        is Short -> v.toLong()
        is Byte -> v.toLong()
        is Double -> v.toLong()
        is Float -> v.toLong()
        is Boolean -> if (v) 1L else 0L
        else -> null
    }

    fun toStr(v: Any?): String? = when (v) {
        is String -> v
        is ByteArray -> String(v, Charsets.UTF_8)
        else -> null
    }

    fun isTrue(v: Any?): Boolean = when (v) {
        is Boolean -> v
        is Number -> v.toInt() != 0
        else -> false
    }
}
