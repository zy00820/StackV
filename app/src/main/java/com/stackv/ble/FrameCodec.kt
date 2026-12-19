package com.stackv.ble

import java.io.ByteArrayOutputStream
import kotlin.experimental.and
import kotlin.experimental.or

/**
 * 蓝河手表 SPP 帧编解码。
 * V2: 10 | L(LEn) | total-1 | index | sid(LEn) | bid | flags | cid | payload... | crc16(高16位, LEn)
 *      其中 L = payloadLen + 3，整帧长 = L + 9 = payloadLen + 12。
 * V1: 9f f9 | L(LEn) | ... | crc16，整帧长 = L + 6。
 * eRPC raw: 9f | len(LEn) | body(>=8) | 9f。
 */
object FrameCodec {
    const val CMD_V2 = 0x10
    private val CRC_TABLE = IntArray(256).also { table ->
        for (i in 0 until 256) {
            var c = i
            for (k in 0 until 8) {
                c = if (c and 1 != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1
            }
            table[i] = c
        }
    }

    fun crc32(data: ByteArray, off: Int = 0, len: Int = data.size): Int {
        var crc = -1
        for (i in off until off + len) {
            crc = CRC_TABLE[(crc xor data[i].toInt()) and 0xff] xor (crc ushr 8)
        }
        return crc.inv()
    }

    /** 协议使用的 2 字节校验: CRC32 高 16 位，小端写入 */
    fun checksum(data: ByteArray, len: Int = data.size): Int {
        return (crc32(data, 0, len) ushr 16) and 0xffff
    }

    data class Message(val bid: Int, val cid: Int, val payload: ByteArray, val sid: Int)

    class V2Builder(
        private val bid: Int,
        private val cid: Int,
        private val sid: Int,
        private val chunkSize: Int = 4096
    ) {
        /** 将载荷分片为 V2 帧 */
        fun build(payload: ByteArray): List<ByteArray> {
            val chunk = chunkSize.coerceIn(64, 32000)
            val total = if (payload.isEmpty()) 1 else (payload.size + chunk - 1) / chunk
            val frames = ArrayList<ByteArray>(total)
            for (idx in 0 until total) {
                val start = idx * chunk
                val end = minOf(payload.size, start + chunk)
                val partLen = if (payload.isEmpty()) 0 else end - start
                val frameLen = partLen + 12
                val frame = ByteArray(frameLen)
                val l = partLen + 3
                frame[0] = CMD_V2.toByte()
                frame[1] = (l and 0xff).toByte()
                frame[2] = ((l ushr 8) and 0xff).toByte()
                frame[3] = (total - 1).toByte()
                frame[4] = idx.toByte()
                frame[5] = (sid and 0xff).toByte()
                frame[6] = ((sid ushr 8) and 0xff).toByte()
                frame[7] = bid.toByte()
                frame[8] = 0
                frame[9] = cid.toByte()
                if (partLen > 0) System.arraycopy(payload, start, frame, 10, partLen)
                val cs = checksum(frame, frameLen - 2)
                frame[frameLen - 2] = (cs and 0xff).toByte()
                frame[frameLen - 1] = ((cs ushr 8) and 0xff).toByte()
                frames.add(frame)
            }
            return frames
        }
    }

    fun buildRawErpc(body: ByteArray): ByteArray {
        // 长度字段包含尾部 0x9f
        val len = body.size + 1
        val out = ByteArray(3 + len + 1)
        out[0] = 0x9f.toByte()
        out[1] = (len and 0xff).toByte()
        out[2] = ((len ushr 8) and 0xff).toByte()
        System.arraycopy(body, 0, out, 3, body.size)
        out[out.size - 1] = 0x9f.toByte()
        return out
    }

    interface Listener {
        fun onMessage(msg: Message)
        fun onRawErpc(frame: ByteArray)
        fun onV1(frame: ByteArray)
        fun onFrameError(note: String)
    }

    /** 流式解析器：支持 V2 多帧重组、V1、raw eRPC 混流 */
    class StreamParser(private val listener: Listener) {
        private val buf = ByteArrayOutputStream()
        private val partials = HashMap<Int, Partial>()

        private class Partial(val total: Int) {
            val parts = arrayOfNulls<ByteArray>(total)
            var received = 0
            var bid = 0
            var cid = 0
            var sid = 0
        }

        fun feed(data: ByteArray) {
            synchronized(buf) {
                buf.write(data)
                val all = buf.toByteArray()
                var pos = 0
                while (pos < all.size) {
                    val first = all[pos].toInt() and 0xff
                    if (first == CMD_V2) {
                        if (all.size - pos < 12) break
                        val l = (all[pos + 1].toInt() and 0xff) or ((all[pos + 2].toInt() and 0xff) shl 8)
                        val totalLen = l + 9
                        if (totalLen < 12) {
                            listener.onFrameError("V2 帧长度异常 L=$l")
                            pos += 1
                            continue
                        }
                        if (all.size - pos < totalLen) break
                        handleV2(all, pos, totalLen)
                        pos += totalLen
                    } else if (first == 0x9f) {
                        if (all.size - pos < 2) break
                        val second = all[pos + 1].toInt() and 0xff
                        if (second == 0xf9) {
                            // V1: 9f f9 L(2) ... crc(2); 总长 = L + 6
                            if (all.size - pos < 4) break
                            val l = (all[pos + 2].toInt() and 0xff) or ((all[pos + 3].toInt() and 0xff) shl 8)
                            val totalLen = l + 6
                            if (totalLen < 9) {
                                listener.onFrameError("V1 帧长度异常 L=$l")
                                pos += 1
                                continue
                            }
                            if (all.size - pos < totalLen) break
                            val frame = all.copyOfRange(pos, pos + totalLen)
                            verifyAndDeliverV1(frame)
                            pos += totalLen
                        } else {
                            // raw eRPC: 9f lenLE body 9f
                            if (all.size - pos < 4) break
                            val len = (all[pos + 1].toInt() and 0xff) or ((all[pos + 2].toInt() and 0xff) shl 8)
                            // 长度字段包含尾部 9f
                            val totalA = 3 + len + 1
                            // 兼容长度字段不包含尾部 9f 的情况
                            val totalB = 3 + len
                            var totalLen = 0
                            if (len >= 1 && all.size - pos >= totalA &&
                                (all[pos + totalA - 1].toInt() and 0xff) == 0x9f) {
                                totalLen = totalA
                            } else if (len >= 8 && all.size - pos >= totalB &&
                                (all[pos + totalB - 1].toInt() and 0xff) == 0x9f) {
                                totalLen = totalB
                            } else if (all.size - pos < totalA && len >= 1) {
                                break
                            } else {
                                listener.onFrameError("eRPC 帧尾不匹配 len=$len")
                                pos += 1
                                continue
                            }
                            val frame = all.copyOfRange(pos, pos + totalLen)
                            listener.onRawErpc(frame)
                            pos += totalLen
                        }
                    } else {
                        // 非法字节，跳过
                        pos += 1
                    }
                }
                buf.reset()
                if (pos < all.size) buf.write(all, pos, all.size - pos)
            }
        }

        private fun handleV2(all: ByteArray, pos: Int, totalLen: Int) {
            val frame = all.copyOfRange(pos, pos + totalLen)
            val expected = (frame[totalLen - 2].toInt() and 0xff) or ((frame[totalLen - 1].toInt() and 0xff) shl 8)
            val calc = checksum(frame, totalLen - 2)
            if (expected != calc) {
                listener.onFrameError("V2 CRC失败 calc=0x${calc.toString(16)} got=0x${expected.toString(16)} len=$totalLen")
            }
            val totalFrames = (frame[3].toInt() and 0xff) + 1
            val index = frame[4].toInt() and 0xff
            val sid = (frame[5].toInt() and 0xff) or ((frame[6].toInt() and 0xff) shl 8)
            val bid = frame[7].toInt() and 0xff
            val cid = frame[9].toInt() and 0xff
            val payload = frame.copyOfRange(10, totalLen - 2)
            if (totalFrames == 1) {
                if (expected != calc) return
                listener.onMessage(Message(bid, cid, payload, sid))
                return
            }
            if (expected != calc) return
            val key = (sid shl 16) or (bid shl 8) or cid
            val p = partials.getOrPut(key) { Partial(totalFrames) }
            if (index in 0 until totalFrames) {
                if (p.parts[index] == null) {
                    p.parts[index] = payload
                    p.received++
                }
                p.bid = bid
                p.cid = cid
                p.sid = sid
                if (p.received >= totalFrames) {
                    partials.remove(key)
                    val out = ByteArrayOutputStream()
                    for (i in 0 until totalFrames) out.write(p.parts[i] ?: ByteArray(0))
                    listener.onMessage(Message(p.bid, p.cid, out.toByteArray(), p.sid))
                }
            }
        }

        private fun verifyAndDeliverV1(frame: ByteArray) {
            val expected = (frame[frame.size - 2].toInt() and 0xff) or ((frame[frame.size - 1].toInt() and 0xff) shl 8)
            val calc = checksum(frame, frame.size - 2)
            if (expected != calc) {
                listener.onFrameError("V1 CRC失败 calc=0x${calc.toString(16)} got=0x${expected.toString(16)}")
            }
            listener.onV1(frame)
        }
    }

    fun hex(data: ByteArray, max: Int = 4096): String {
        val n = minOf(data.size, max)
        val sb = StringBuilder(n * 2)
        for (i in 0 until n) {
            val v = data[i].toInt() and 0xff
            sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0xf])
        }
        if (data.size > max) sb.append("...")
        return sb.toString()
    }
}
