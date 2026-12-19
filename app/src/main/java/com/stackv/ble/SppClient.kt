package com.stackv.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 蓝河手表经典蓝牙 SPP 客户端：连接、协议握手、安装请求。
 */
class SppClient(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val listener: Listener
) {
    interface Listener {
        fun onLog(msg: String)
        fun onConnectionChanged(connected: Boolean, name: String?, mac: String?)
        fun onPhaseChanged(phase: String)
        fun onBusinessReady(ready: Boolean, summary: String)
        fun onInstallAccepted(code: Int, raw: String)
        fun onInstallProgress(cid: Int, text: String)
        fun onScanDevices(list: List<DeviceItem>)
    }

    data class DeviceItem(val name: String, val mac: String, val bonded: Boolean, val rssi: Int?)

    private val adapter: BluetoothAdapter?
        get() = BluetoothAdapter.getDefaultAdapter()

    private var socket: BluetoothSocket? = null
    private var out: OutputStream? = null
    private var readerThread: Thread? = null
    private var worker: Thread? = null
    @Volatile private var closed = false
    @Volatile private var connected = false
    @Volatile var businessReady = false
        private set
    var deviceMac: String = ""
        private set
    var deviceName: String? = null
        private set

    private val parity = ArrayList<DeviceItem>()
    private var scanReceiver: BroadcastReceiver? = null
    private var scanning = false

    private val pendingLock = Object()
    private val pending = HashMap<Int, ArrayDeque<FrameCodec.Message>>()

    // 协议层状态
    private var sidCounter = 0x1000
    private var chunkSize = 4096
    private var openId: String = ""
    private var magicPhone: String = "***********"
    private var phoneDeviceId: String = "13b091ddc931b2f9"
    private var watchVersion: String = "65106"
    private var authSeq: Int? = null
    private var bindSeq: Int? = null
    private var initSeq: Int = 0
    private var sn: String = ""
    private val rng = Random()

    private val parser = FrameCodec.StreamParser(object : FrameCodec.Listener {
        override fun onMessage(msg: FrameCodec.Message) {
            handleMessage(msg)
        }

        override fun onRawErpc(frame: ByteArray) {
            val body = if (frame.size > 4) frame.copyOfRange(3, frame.size - 1) else ByteArray(0)
            val service = if (body.size > 2) body[2].toInt() and 0xff else -1
            val method = if (body.size > 1) body[1].toInt() and 0xff else -1
            val seq = if (body.size >= 8) le32(body, 4) else -1
            listener.onLog("← eRPC raw ${frame.size}B svc=$service method=$method seq=$seq")
        }

        override fun onV1(frame: ByteArray) {
            val payload = if (frame.size >= 11) frame.copyOfRange(9, frame.size - 2) else ByteArray(0)
            val bid = if (frame.size > 5) frame[4].toInt() and 0xff else -1
            val cid = if (frame.size > 6) frame[5].toInt() and 0xff else -1
            listener.onLog("← V1 帧 ${frame.size}B BID=$bid CID=$cid payload=${FrameCodec.hex(payload, 64)}")
        }

        override fun onFrameError(note: String) {
            listener.onLog("帧警告: $note")
        }
    })

    // ---------------- 扫描 ----------------

    @SuppressLint("MissingPermission")
    fun startScan() {
        val a = adapter ?: run {
            listener.onLog("没有蓝牙适配器")
            return
        }
        if (!hasScanPerm()) {
            listener.onLog("缺少蓝牙扫描权限")
            return
        }
        if (scanning) return
        parity.clear()
        val bonded = try {
            a.bondedDevices ?: emptySet()
        } catch (_: Exception) {
            emptySet()
        }
        for (d in bonded) {
            parity.add(DeviceItem(safeName(d), d.address, true, null))
        }
        listener.onScanDevices(sorted(parity))
        scanning = true
        try {
            if (a.isDiscovering) a.cancelDiscovery()
            val recv = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action != BluetoothDevice.ACTION_FOUND) return
                    @Suppress("DEPRECATION")
                    val d: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    if (d == null) return
                    val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                    val mac = d.address
                    val item = DeviceItem(safeName(d), mac, d.bondState == BluetoothDevice.BOND_BONDED, rssi)
                    parity.removeAll { it.mac == mac && it.bonded == item.bonded }
                    parity.add(item)
                    listener.onScanDevices(sorted(parity))
                }
            }
            scanReceiver = recv
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(recv, IntentFilter(BluetoothDevice.ACTION_FOUND), Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(recv, IntentFilter(BluetoothDevice.ACTION_FOUND))
            }
            a.startDiscovery()
        } catch (e: Exception) {
            listener.onLog("扫描失败: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        scanning = false
        try {
            scanReceiver?.let { context.unregisterReceiver(it) }
        } catch (_: Exception) {
        }
        scanReceiver = null
        try {
            adapter?.cancelDiscovery()
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    fun bondedDevices(): List<DeviceItem> {
        val a = adapter ?: return emptyList()
        return try {
            (a.bondedDevices ?: emptySet()).map { DeviceItem(safeName(it), it.address, true, null) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun sorted(list: List<DeviceItem>): List<DeviceItem> = list.sortedWith(
        compareBy<DeviceItem> { if (isWatchLike(it.name)) 0 else 1 }
            .thenByDescending { it.bonded }
            .thenByDescending { it.rssi ?: -999 }
    )

    private fun isWatchLike(n: String): Boolean {
        val s = n.uppercase(Locale.US)
        return s.contains("WATCH") || s.contains("IQOO") || s.contains("VIVO") ||
                s.contains("BLUE") || s.contains("GT") || s.contains("ORBIT")
    }

    @SuppressLint("MissingPermission")
    private fun safeName(d: BluetoothDevice): String = try {
        d.name ?: d.address
    } catch (_: Exception) {
        d.address
    }

    // ---------------- 连接 ----------------

    @SuppressLint("MissingPermission")
    fun connect(mac: String) {
        val a = adapter
        if (a == null) {
            listener.onLog("没有蓝牙适配器")
            return
        }
        if (!hasConnectPerm()) {
            listener.onLog("缺少蓝牙连接权限")
            return
        }
        val device = try {
            a.getRemoteDevice(mac)
        } catch (e: Exception) {
            listener.onLog("无效设备地址: $mac")
            return
        }
        closeInternal(silent = true)
        deviceMac = mac
        deviceName = safeName(device)
        listener.onPhaseChanged("连接中")
        worker = Thread({ doConnect(device) }, "StackVSppConnect").also { it.start() }
    }

    @SuppressLint("MissingPermission")
    private fun doConnect(device: BluetoothDevice) {
        try {
            stopScan()
            try { adapter?.cancelDiscovery() } catch (_: Exception) {}
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                listener.onLog("正在配对 ${safeName(device)}…")
                try {
                    device.createBond()
                } catch (e: Exception) {
                    listener.onLog("createBond 异常: ${e.message}")
                }
                val deadline = System.currentTimeMillis() + 15000
                while (System.currentTimeMillis() < deadline && !closed) {
                    val st = try { device.bondState } catch (_: Exception) { BluetoothDevice.BOND_NONE }
                    if (st == BluetoothDevice.BOND_BONDED) break
                    if (st == BluetoothDevice.BOND_NONE && System.currentTimeMillis() > deadline - 5000) break
                    Thread.sleep(200)
                }
                listener.onLog("配对状态: ${try { device.bondState } catch (_: Exception) { -1 }}")
            }
            val s = connectSocket(device)
            if (s == null) {
                listener.onLog("SPP 连接失败")
                listener.onConnectionChanged(false, deviceName, deviceMac)
                listener.onPhaseChanged("未连接")
                return
            }
            socket = s
            out = s.outputStream
            connected = true
            businessReady = false
            closed = false
            listener.onLog("SPP 已连接: ${deviceName} ($deviceMac)")
            listener.onConnectionChanged(true, deviceName, deviceMac)
            // 读取线程
            readerThread = Thread({ readLoop(s) }, "StackVSppRead").also { it.start() }
            Thread({ runHandshake() }, "StackVSppHandshake").start()
        } catch (e: Exception) {
            listener.onLog("连接异常: ${e.message}")
            listener.onConnectionChanged(false, deviceName, deviceMac)
            listener.onPhaseChanged("未连接")
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectSocket(device: BluetoothDevice): BluetoothSocket? {
        val uuid = UUID.fromString(SPP_UUID)
        // 尝试 1: 标准 SPP
        try {
            listener.onLog("尝试 SPP 标准 UUID…")
            val s = device.createRfcommSocketToServiceRecord(uuid)
            s.connect()
            listener.onLog("SPP 标准 UUID 连接成功")
            return s
        } catch (e: Exception) {
            listener.onLog("标准 SPP 失败: ${e.message}")
        }
        if (closed) return null
        // 尝试 2: 反射 channel 1
        try {
            listener.onLog("尝试反射 channel 1…")
            val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            val s = m.invoke(device, 1) as BluetoothSocket
            s.connect()
            listener.onLog("反射 channel 1 连接成功")
            return s
        } catch (e: Exception) {
            listener.onLog("channel 1 失败: ${e.message}")
        }
        if (closed) return null
        // 尝试 3: 不安全 SPP
        try {
            listener.onLog("尝试不安全 SPP…")
            val s = device.createInsecureRfcommSocketToServiceRecord(uuid)
            s.connect()
            listener.onLog("不安全 SPP 连接成功")
            return s
        } catch (e: Exception) {
            listener.onLog("不安全 SPP 失败: ${e.message}")
        }
        return null
    }

    private fun readLoop(s: BluetoothSocket) {
        val buf = ByteArray(4096)
        try {
            val input: InputStream = s.inputStream
            while (!closed) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) parser.feed(buf.copyOf(n))
            }
        } catch (e: Exception) {
            if (!closed) listener.onLog("读取结束: ${e.message}")
        }
        if (!closed) {
            listener.onLog("SPP 连接断开")
            closeInternal(silent = false)
        }
    }

    fun disconnect() {
        closeInternal(silent = false)
    }

    private fun closeInternal(silent: Boolean) {
        val wasConnected = connected || socket != null
        closed = true
        connected = false
        businessReady = false
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        out = null
        if (wasConnected && !silent) {
            listener.onConnectionChanged(false, null, null)
            listener.onPhaseChanged("未连接")
        }
        if (!silent) {
            listener.onBusinessReady(false, "已断开")
        }
    }

    // ---------------- 发送 ----------------

    private fun sendV2(bid: Int, cid: Int, payload: ByteArray, logNote: String? = null) {
        val o = out ?: run {
            listener.onLog("发送失败: SPP 未连接")
            return
        }
        val sid = (sidCounter++) and 0xffff
        val frames = FrameCodec.V2Builder(bid, cid, sid, chunkSize).build(payload)
        synchronized(pendingLock) {
            try {
                for (f in frames) {
                    o.write(f)
                }
                o.flush()
            } catch (e: Exception) {
                listener.onLog("发送异常: ${e.message}")
                return
            }
        }
        val extra = if (logNote != null) " $logNote" else ""
        listener.onLog("→ BID=$bid CID=$cid ${payload.size}B ${frames.size}帧 sid=0x${sid.toString(16)}$extra")
    }

    private fun awaitMessage(bid: Int, cid: Int, timeoutMs: Long): FrameCodec.Message? {
        val key = (bid shl 8) or cid
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(pendingLock) {
            while (true) {
                val q = pending[key]
                if (q != null && q.isNotEmpty()) return q.removeFirst()
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) return null
                try {
                    pendingLock.wait(remain)
                } catch (_: InterruptedException) {
                    return null
                }
            }
        }
    }

    private fun clearPending(bid: Int, cid: Int) {
        synchronized(pendingLock) {
            pending.remove((bid shl 8) or cid)
        }
    }

    // ---------------- 收包分发 ----------------

    private fun handleMessage(msg: FrameCodec.Message) {
        val bid = msg.bid
        val cid = msg.cid
        if (bid != 38) {
            val preview = buildString {
                append("← BID=$bid CID=$cid ${msg.payload.size}B sid=0x${msg.sid.toString(16)}")
                if (msg.payload.isNotEmpty()) {
                    append(" ")
                    append(FrameCodec.hex(msg.payload, 48))
                }
            }
            listener.onLog(preview)
        }
        // 手表主动请求
        if (bid == 25 && cid == 1) {
            // PhoneInfoRequest
            sendPhoneInfoResponse()
            return
        }
        if (bid == 25 && cid == 3) {
            listener.onLog("收到手表动态信息推送，回复 ACK")
            sendV2(25, 3 + 128, ByteArray(0), "(ACK)")
            return
        }
        if (bid == 38) {
            // eRPC 隧道载荷，先记录
            listener.onLog("← BID=38 CID=$cid ${msg.payload.size}B ${FrameCodec.hex(msg.payload, 64)}")
            handleErpcPayload(cid, msg.payload)
            return
        }
        // 进度/状态推送异步显示
        if (bid == 41) {
            when (cid) {
                132 -> listener.onInstallProgress(cid, "下载进度推送: ${decodeProgress(msg.payload)}")
                133 -> listener.onInstallProgress(cid, "安装进度推送: ${decodeProgress(msg.payload)}")
                134 -> listener.onInstallProgress(cid, "安装结果推送: ${decodeProgress(msg.payload)}")
            }
        }
        val key = (bid shl 8) or cid
        synchronized(pendingLock) {
            pending.getOrPut(key) { ArrayDeque() }.addLast(msg)
            pendingLock.notifyAll()
        }
    }

    private fun decodeProgress(payload: ByteArray): String {
        return try {
            val vals = MsgPack.decodeStream(payload)
            vals.joinToString(", ") { v ->
                when (v) {
                    is ByteArray -> "bin(${v.size})=" + String(v, Charsets.UTF_8).take(120)
                    else -> v.toString()
                }
            }
        } catch (_: Exception) {
            FrameCodec.hex(payload, 64)
        }
    }

    // ---------------- eRPC 隧道（占位，记录帧与简单响应） ----------------

    private fun handleErpcPayload(cid: Int, payload: ByteArray) {
        // 当前版本先完整记录原始数据，便于下一版实现 HTTP 劫持
        if (payload.size >= 8) {
            val b0 = payload[0].toInt() and 0xff
            val method = payload[1].toInt() and 0xff
            val service = payload[2].toInt() and 0xff
            val version = payload[3].toInt() and 0xff
            val seq = le32(payload, 4)
            listener.onLog("  eRPC: type=$b0 method=$method svc=$service ver=$version seq=$seq body=${FrameCodec.hex(payload.copyOfRange(8, payload.size), 80)}")
        }
    }

    // ---------------- 握手 ----------------

    private fun runHandshake() {
        try {
            loadPrefsForDevice()
            listener.onPhaseChanged("握手中")
            listener.onLog("开始协议握手…… isVivo=${isVivoDevice()}")
            var gotAuth = false
            var gotInit = false

            // 已有 openId：先发 BindAuthRequest
            if (openId.isNotEmpty()) {
                gotAuth = doBindAuth()
            }
            // 没有 openId 或没有认证成功：先发 BindInitRequest 拿 openId
            if (openId.isEmpty()) {
                gotInit = doBindInit(if (authSeq != null) authSeq!! + 21 else (rng.nextInt(65536)))
            }
            if (!gotAuth && openId.isNotEmpty()) {
                gotAuth = doBindAuth()
                if (gotAuth) {
                    // 认证后按原版逻辑再发一次 BindInit（携带 AuthSeq+21）
                    gotInit = doBindInit(authSeq!! + 21)
                }
            } else if (gotAuth && openId.isNotEmpty()) {
                // 已有 openId 且认证成功，再发 BindInit
                gotInit = doBindInit((authSeq ?: 0) + 21)
            }

            if (!gotInit && bindSeq == null) {
                listener.onLog("⚠️ 未收到 BindInitResponse，仍继续尝试后续握手")
            }
            // 能力协商
            doCapability()
            // DeviceInfo
            doDeviceInfo()
            // ConnectConfirm
            val confirmOk = doConnectConfirm()
            businessReady = confirmOk
            listener.onBusinessReady(confirmOk, if (confirmOk) "握手完成·可安装" else "握手未确认·可重试")
            listener.onPhaseChanged(if (confirmOk) "已就绪" else "握手未确认")
        } catch (e: Exception) {
            listener.onLog("握手异常: ${e.message}")
            listener.onPhaseChanged("握手异常")
        }
    }

    private fun loadPrefsForDevice() {
        val key = "watch_open_id_$deviceMac"
        openId = (prefs.getString(key, "") ?: "").trim()
        magicPhone = prefs.getString("watch_magic_phone_$deviceMac", "")?.takeIf { it.isNotEmpty() } ?: "***********"
        phoneDeviceId = prefs.getString("watch_phone_device_id_$deviceMac", "")?.takeIf { it.isNotEmpty() } ?: "13b091ddc931b2f9"
        watchVersion = prefs.getString("watch_version_$deviceMac", "")?.takeIf { it.isNotEmpty() } ?: "65106"
        sn = prefs.getString("watch_sn_$deviceMac", "") ?: ""
        if (openId.isNotEmpty()) listener.onLog("本地缓存 openId=${openId.take(12)}…")
    }

    private fun saveOpenId(v: String) {
        openId = v
        prefs.edit().putString("watch_open_id_$deviceMac", v).apply()
    }

    private fun isVivoDevice(): Boolean {
        val m = (Build.MANUFACTURER + " " + Build.BRAND).lowercase(Locale.US)
        return m.contains("vivo") || m.contains("iqoo")
    }

    private fun doBindAuth(): Boolean {
        if (openId.isEmpty()) return false
        val random = rng.nextInt(0x10000)
        val encField = buildEncField(openId, random)
        val payload = MsgPack.encodeStream(listOf(
            magicPhone.ifEmpty { "***********" },
            openId,
            random,
            encField,
            11,
            magicPhone.ifEmpty { "***********" }
        ))
        clearPending(15, 129)
        listener.onLog("发送 BindAuthRequest random=$random encField=${encField.size}B")
        sendV2(15, 1, payload, "(BindAuthRequest)")
        val resp = awaitMessage(15, 129, 6000)
        if (resp == null) {
            listener.onLog("⚠️ BindAuthResponse 超时")
            return false
        }
        return parseBindAuthResponse(resp.payload)
    }

    private fun parseBindAuthResponse(payload: ByteArray): Boolean {
        return try {
            val vals = MsgPack.decodeStream(payload)
            val code = MsgPack.toInt(vals.getOrNull(0)) ?: -1
            val rSn = MsgPack.toStr(vals.getOrNull(1)) ?: ""
            val rRandom = MsgPack.toInt(vals.getOrNull(2))
            val aesSign = vals.getOrNull(3) as? ByteArray
            val bidVersion = MsgPack.toInt(vals.getOrNull(4))
            val seq = MsgPack.toInt(vals.getOrNull(5))
            if (rSn.isNotEmpty()) {
                sn = rSn
                prefs.edit().putString("watch_sn_$deviceMac", rSn).apply()
            }
            authSeq = seq
            listener.onLog("BindAuthResponse: code=$code SN=$rSn random=$rRandom aesSign=${aesSign?.size ?: 0}B bidVersion=$bidVersion seq=$seq")
            code == 0
        } catch (e: Exception) {
            listener.onLog("解析 BindAuthResponse 失败: ${e.message}")
            false
        }
    }

    private fun doBindInit(seq: Int): Boolean {
        initSeq = seq
        val osType = if (isVivoDevice()) 0 else 1
        val payload = MsgPack.encodeStream(listOf(
            osType,
            true,
            watchVersion.ifEmpty { "65106" },
            "OrbitV Android",
            phoneDeviceId.ifEmpty { "13b091ddc931b2f9" },
            seq
        ))
        clearPending(15, 130)
        listener.onLog("发送 BindInitRequest seq=$seq")
        sendV2(15, 2, payload, "(BindInitRequest)")
        // 手表可能连续下发多条 CID=130（例如先一条 code!=0 的占位响应，再一条有效响应）
        val deadline = System.currentTimeMillis() + 6000
        var got = false
        while (System.currentTimeMillis() < deadline) {
            val resp = awaitMessage(15, 130, deadline - System.currentTimeMillis()) ?: break
            if (parseBindInitResponse(resp.payload)) {
                got = true
                break
            }
        }
        if (!got) listener.onLog("⚠️ BindInitResponse 超时或无效")
        return got
    }

    private fun parseBindInitResponse(payload: ByteArray): Boolean {
        return try {
            val vals = MsgPack.decodeStream(payload)
            if (vals.isEmpty()) {
                listener.onLog("BindInitResponse 为空")
                return false
            }
            val code = MsgPack.toInt(vals.getOrNull(0)) ?: 0
            fun clean(v: Any?): String = (MsgPack.toStr(v) ?: "").trim('\u0000', ' ', '\t', '\r', '\n')
            val rOpenId = clean(vals.getOrNull(1))
            val version = clean(vals.getOrNull(2))
            val packSize = MsgPack.toInt(vals.getOrNull(3)) ?: 0
            val state = MsgPack.toInt(vals.getOrNull(4)) ?: 0
            val rDeviceId = clean(vals.getOrNull(5))
            val lastAppVersion = clean(vals.getOrNull(6))
            val rSeq = MsgPack.toInt(vals.getOrNull(8))
            val maxDataLength = MsgPack.toInt(vals.getOrNull(10)) ?: 0
            val rMagic = clean(vals.getOrNull(11))
            listener.onLog("BindInitResponse: code=$code openId=${rOpenId.take(16)}… version=$version packSize=$packSize state=$state seq=$rSeq maxDataLength=$maxDataLength magicPhone=${if (rMagic.isEmpty()) "(空)" else rMagic}")
            if (code != 0) {
                listener.onLog("BindInitResponse code=$code，丢弃该条")
                return false
            }
            if (rSeq != null && rSeq > 0) bindSeq = rSeq
            if (rOpenId.isNotEmpty()) saveOpenId(rOpenId)
            if (rDeviceId.isNotEmpty()) {
                phoneDeviceId = rDeviceId
                prefs.edit().putString("watch_phone_device_id_$deviceMac", rDeviceId).apply()
            }
            if (lastAppVersion.isNotEmpty()) {
                watchVersion = lastAppVersion
                prefs.edit().putString("watch_version_$deviceMac", lastAppVersion).apply()
            }
            if (rMagic.isNotEmpty()) {
                magicPhone = rMagic
                prefs.edit().putString("watch_magic_phone_$deviceMac", rMagic).apply()
            }
            if (packSize in 128..32000) chunkSize = packSize
            else if (maxDataLength in 128..32000) chunkSize = maxDataLength
            return rOpenId.isNotEmpty()
        } catch (e: Exception) {
            listener.onLog("解析 BindInitResponse 失败: ${e.message}")
            false
        }
    }

    private fun buildEncField(openId: String, random: Int): ByteArray {
        val randomHex = String.format(Locale.US, "%04x", random and 0xffff)
        val openIdHex = toHex(openId.toByteArray(Charsets.UTF_8))
        val combined1 = openIdHex + randomHex
        val bytes1 = hexToBytes(combined1)
        val crcHigh = (FrameCodec.crc32(bytes1) ushr 16) and 0xffff
        val crcHex = String.format(Locale.US, "%04x", crcHigh)
        val combined2 = combined1 + crcHex
        val plaintext = hexToBytes(combined2)
        val key = hexToBytes("0a0b0c0d0102030a0a0a0a0f0f0f0f")
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val spec = SecretKeySpec(key, "AES")
        cipher.init(Cipher.ENCRYPT_MODE, spec, IvParameterSpec(key))
        return cipher.doFinal(plaintext)
    }

    private fun toHex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) {
            val v = x.toInt() and 0xff
            sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0xf])
        }
        return sb.toString()
    }

    private fun hexToBytes(s: String): ByteArray {
        val n = s.length / 2
        val out = ByteArray(n)
        for (i in 0 until n) {
            out[i] = s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun doCapability() {
        val payload = buildCapabilityPayload()
        clearPending(25, 134)
        listener.onLog("发送 CapabilityNegotiation ${payload.size}B")
        sendV2(25, 6, payload, "(Capability)")
        val resp = awaitMessage(25, 134, 5000)
        if (resp == null) listener.onLog("⚠️ 能力协商响应超时，继续")
        else listener.onLog("能力协商响应已收到 ${resp.payload.size}B")
    }

    private fun buildCapabilityPayload(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(0xc3) // phoneVersionChanged = true
        out.write(0xc3) // true
        out.write(0x00)
        out.write(0xdc)
        out.write(0x00)
        out.write(0x36) // 54
        var i = 0
        while (i + 1 < CAPABILITY_PAIRS.size) {
            val pair = java.io.ByteArrayOutputStream()
            MsgPack.encodeValue(CAPABILITY_PAIRS[i], pair)
            MsgPack.encodeValue(CAPABILITY_PAIRS[i + 1], pair)
            val bytes = pair.toByteArray()
            out.write(0xc4) // bin8
            out.write(bytes.size)
            out.write(bytes)
            i += 2
        }
        return out.toByteArray()
    }

    private fun doDeviceInfo() {
        val now = System.currentTimeMillis()
        val epochSec = (now / 1000).toInt()
        val msPart = (now % 1000).toInt()
        val tzSec = TimeZone.getDefault().getOffset(now) / 1000
        val tzHours = tzSec / 3600
        val vivoInt = if (isVivoDevice()) 1 else 0
        val payload = MsgPack.encodeStream(listOf(
            epochSec,
            tzHours,
            vivoInt,
            msPart,
            tzSec,
            true
        ))
        clearPending(25, 130)
        listener.onLog("发送 DeviceInfoRequest")
        sendV2(25, 2, payload, "(DeviceInfo)")
        val resp = awaitMessage(25, 130, 5000)
        if (resp == null) listener.onLog("⚠️ DeviceInfo 响应超时，继续")
        else listener.onLog("DeviceInfo 响应已收到 ${resp.payload.size}B")
    }

    private fun doConnectConfirm(): Boolean {
        val base = bindSeq ?: return run {
            listener.onLog("⚠️ 缺少 BindInitResponse seq，跳过 ConnectConfirm")
            false
        }
        val seq = base + 61
        val payload = MsgPack.encodeStream(listOf(seq, false))
        clearPending(15, 134)
        listener.onLog("发送 ConnectConfirm seq=$base+61=$seq")
        sendV2(15, 6, payload, "(ConnectConfirm)")
        val resp = awaitMessage(15, 134, 5000)
        if (resp == null) {
            listener.onLog("⚠️ ConnectConfirm 未收到响应")
            return false
        }
        listener.onLog("ConnectConfirm 收到 CID=134 响应，握手完成")
        return true
    }

    private fun sendPhoneInfoResponse() {
        try {
            val now = System.currentTimeMillis()
            val epochSec = (now / 1000).toInt()
            val msPart = (now % 1000).toInt()
            val tzSec = TimeZone.getDefault().getOffset(now) / 1000
            val tzHours = tzSec / 3600
            val payload = MsgPack.encodeStream(listOf(
                0, 2, 340, 120, 46, 2, 66, 2,
                epochSec, tzHours, 0, -1.0, "CN", "", 2, 0, 0x7b2cf580, 0
            ))
            sendV2(25, 129, payload, "(PhoneInfoResponse)")
        } catch (e: Exception) {
            listener.onLog("发送 PhoneInfoResponse 失败: ${e.message}")
        }
    }

    // ---------------- 安装 ----------------

    fun sendInstallRequest(
        appId: String,
        appName: String,
        appSize: Int,
        appUrl: String,
        fileMd5: String,
        appIcon: String = ""
    ) {
        val payload = MsgPack.encodeStream(listOf(
            appId, appName, appSize, appUrl, fileMd5, appIcon,
            null, null, null, null, null, null
        ))
        clearPending(41, 131)
        listener.onLog("发送安装请求 appId=$appId size=$appSize url=$appUrl md5=$fileMd5 payload=${payload.size}B")
        sendV2(41, 3, payload, "(InstallV2)")
    }

    /** 等待安装请求响应 CID=131，在后台线程调用 */
    fun awaitInstallAccepted(timeoutMs: Long = 12000): Boolean {
        val resp = awaitMessage(41, 131, timeoutMs)
        if (resp == null) {
            listener.onLog("⚠️ 安装请求 12s 内未收到 CID=131 响应")
            listener.onInstallAccepted(-999, "")
            return false
        }
        val payload = resp.payload
        val rawHex = FrameCodec.hex(payload, 64)
        var code: Int? = null
        var text: String? = null
        try {
            val vals = MsgPack.decodeStream(payload)
            code = MsgPack.toInt(vals.getOrNull(0))
            if (vals.size > 1) text = vals.drop(1).joinToString(",")
        } catch (_: Exception) {
        }
        if (code == null && payload.isNotEmpty()) code = payload[0].toInt() and 0xff
        val c = code ?: -1
        listener.onLog("CID=131 resultCode=$c raw=$rawHex${if (text != null) " extra=$text" else ""}")
        listener.onInstallAccepted(c, rawHex)
        return c == 0
    }

    private fun le32(data: ByteArray, off: Int): Int {
        if (data.size < off + 4) return 0
        return (data[off].toInt() and 0xff) or
            ((data[off + 1].toInt() and 0xff) shl 8) or
            ((data[off + 2].toInt() and 0xff) shl 16) or
            ((data[off + 3].toInt() and 0xff) shl 24)
    }

    private fun hasScanPerm(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

    private fun hasConnectPerm(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else true

    companion object {
        const val SPP_UUID = "00001101-0000-1000-8000-00805F9B34FB"

        // 54 对官方 BID/版本（来自协议分析）
        private val CAPABILITY_PAIRS = intArrayOf(
            0x1, 0xa, 0x2, 0x1, 0x3, 0xd, 0x4, 0x14, 0x5, 0x8, 0x6, 0x2, 0x7, 0xc, 0x8, 0xb,
            0x9, 0x2, 0xa, 0x1, 0xb, 0x1, 0xc, 0x1, 0xd, 0x1, 0xe, 0x1, 0xf, 0xb, 0x10, 0x1,
            0x11, 0x14, 0x12, 0x1, 0x26, 0x1, 0x13, 0x5, 0x14, 0x44, 0x15, 0x6, 0x16, 0x2, 0x17, 0x5,
            0x18, 0x1, 0x19, 0x15, 0x1a, 0x2, 0x1b, 0x2, 0x1c, 0x6, 0x1d, 0x1, 0x1f, 0x6, 0x21, 0x1,
            0x22, 0x3, 0x23, 0x1, 0x24, 0x3, 0x2f, 0x3, 0x30, 0x8, 0x3d, 0x1, 0x3e, 0x1, 0x3f, 0x1,
            0x40, 0x3, 0x41, 0x3, 0x18, 0x2, 0x1e, 0x1, 0x27, 0x2, 0x28, 0x3, 0x45, 0x1, 0x31, 0x2,
            0x32, 0x1, 0x33, 0x1, 0x36, 0x3, 0x29, 0x3, 0x2a, 0x2, 0x66, 0x2
        )

        fun md5Hex(bytes: ByteArray): String {
            val md = MessageDigest.getInstance("MD5")
            val d = md.digest(bytes)
            val sb = StringBuilder(d.size * 2)
            for (b in d) {
                val v = b.toInt() and 0xff
                sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0xf])
            }
            return sb.toString()
        }
    }
}
