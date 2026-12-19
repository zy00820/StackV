package com.stackv.ble

import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * 局域网 HTTP 文件服务（支持 HEAD / GET / Range），用于手表直接下载本地 RPK。
 */
class LocalHttpServer(
    private val fileData: ByteArray,
    private val fileName: String,
    private val log: (String) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false
    var port: Int = 0
        private set

    fun start(): Int {
        val ss = ServerSocket(0)
        serverSocket = ss
        port = ss.localPort
        running = true
        thread(name = "StackVHttp") {
            while (running) {
                try {
                    val client = ss.accept()
                    pool.execute { handle(client) }
                } catch (e: Exception) {
                    if (running) log("HTTP 服务异常: ${e.message}")
                }
            }
        }
        return port
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        pool.shutdownNow()
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 15000
            val input = BufferedInputStream(socket.getInputStream())
            val header = readHeader(input) ?: return
            val lines = header.split("\r\n")
            val first = lines.firstOrNull().orEmpty()
            val parts = first.split(" ")
            val method = parts.getOrNull(0)?.uppercase(Locale.US) ?: "GET"
            val path = parts.getOrNull(1) ?: "/"
            log("HTTP ← $method $path")
            val out = socket.getOutputStream()
            val rangeHeader = lines.firstOrNull { it.lowercase(Locale.US).startsWith("range:") }
                ?.substringAfter(":", "")?.trim()
            var start = 0
            var end = fileData.size - 1
            var partial = false
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                val spec = rangeHeader.removePrefix("bytes=").substringBefore(",")
                val dash = spec.indexOf('-')
                if (dash >= 0) {
                    val s = spec.substring(0, dash).toIntOrNull()
                    val e = spec.substring(dash + 1).toIntOrNull()
                    if (s != null) {
                        start = s.coerceIn(0, maxOf(0, fileData.size - 1))
                        end = (e ?: (fileData.size - 1)).coerceIn(start, maxOf(start, fileData.size - 1))
                        partial = true
                    } else if (e != null) {
                        // bytes=-N 表示最后 N 字节
                        start = maxOf(0, fileData.size - e)
                        end = fileData.size - 1
                        partial = true
                    }
                }
            }
            val length = if (fileData.isEmpty()) 0 else end - start + 1
            val sb = StringBuilder()
            if (partial) sb.append("HTTP/1.1 206 Partial Content\r\n") else sb.append("HTTP/1.1 200 OK\r\n")
            sb.append("Content-Type: application/octet-stream\r\n")
            sb.append("Accept-Ranges: bytes\r\n")
            sb.append("Content-Length: $length\r\n")
            if (partial) sb.append("Content-Range: bytes $start-$end/${fileData.size}\r\n")
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray(Charsets.US_ASCII))
            if (method != "HEAD" && length > 0) {
                out.write(fileData, start, length)
            }
            out.flush()
            log("HTTP → ${if (partial) 206 else 200} $length B (${start}-$end/${fileData.size})")
        } catch (e: Exception) {
            log("HTTP 处理失败: ${e.message}")
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun readHeader(input: BufferedInputStream): String? {
        val buf = StringBuilder()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.isEmpty()) null else buf.toString()
            buf.append(b.toChar())
            last4 = (last4 shl 8) or (b and 0xff)
            if (last4 == 0x0d0a0d0a) return buf.toString()
            if (buf.length > 16384) return buf.toString()
        }
    }

    companion object {
        fun lanIp(): String? {
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                var fallback: String? = null
                while (ifaces != null && ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr: InetAddress = addrs.nextElement()
                        if (!addr.isLoopbackAddress && addr.address.size == 4) {
                            val ip = addr.hostAddress ?: continue
                            if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) return ip
                            if (fallback == null) fallback = ip
                        }
                    }
                }
                return fallback
            } catch (_: Exception) {
                return null
            }
        }
    }
}
