package com.stackv.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.UUID

/**
 * 最小 BLE 探针：扫描 → 连接 → 枚举服务 → 订阅通知 → 分片写特征。
 * 只做透传，不假设任何 vivo 私有协议，所有收发都以十六进制写入日志。
 */
class BleProbe(private val context: Context) {

    interface Listener {
        fun log(msg: String)
        fun onScanResults(list: List<ScanResult>)
        fun onConnected(name: String?, address: String)
        fun onDisconnected()
        fun onServices(chars: List<CharInfo>)
        fun onMtuChanged(mtu: Int) {}
        fun onWriteProgress(sent: Int, total: Int, done: Boolean, ok: Boolean, note: String)
    }

    var listener: Listener? = null

    private val main = Handler(Looper.getMainLooper())
    private val manager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    val adapter get() = manager.adapter

    private var gatt: BluetoothGatt? = null
    private var scanning = false
    private var nameFilter = ""
    private val found = LinkedHashMap<String, ScanResult>()

    var chars: List<CharInfo> = emptyList()
        private set

    var mtu: Int = 23
        private set

    private var writeChar: BluetoothGattCharacteristic? = null
    private var writeData: ByteArray = ByteArray(0)
    private var writeChunk = 240
    private var writeOffset = 0
    private var writeWithResponse = true
    private var writeGapMs = 15L
    private var lastChunkLen = 0
    private var lastProgressAt = 0L
    private var writing = false

    val isConnected: Boolean get() = gatt != null

    private fun log(msg: String) {
        main.post { listener?.log(msg) }
    }

    // ---------------- 扫描 ----------------

    @SuppressLint("MissingPermission")
    fun startScan(filter: String) {
        val a = adapter
        if (a == null) { log("本机没有蓝牙适配器"); return }
        if (!a.isEnabled) { log("蓝牙未开启，请先在系统设置里打开"); return }
        val scanner = a.bluetoothLeScanner
        if (scanner == null) { log("拿不到 BLE 扫描器（可能蓝牙正在初始化）"); return }
        stopScan()
        found.clear()
        nameFilter = filter.trim()
        scanning = true
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(null, settings, scanCallback)
        log("开始扫描" + if (nameFilter.isEmpty()) "（全部设备）" else "（名称含「$nameFilter」）")
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (!scanning) return
        scanning = false
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        log("停止扫描，发现 ${found.size} 个有名字的设备")
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName
                ?: try { result.device.name } catch (e: SecurityException) { null }
            if (name.isNullOrBlank()) return
            if (nameFilter.isNotEmpty() && !name.contains(nameFilter, ignoreCase = true)) return
            found[result.device.address] = result
            val list = found.values.toList()
            main.post { listener?.onScanResults(list) }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            log("扫描失败 errorCode=$errorCode（1=太频繁 2=已启动 3=通道/权限问题 4=资源不足）")
        }
    }

    // ---------------- 连接 ----------------

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice) {
        stopScan()
        close()
        log("正在连接 ${device.address} …")
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        gatt?.disconnect()
    }

    @SuppressLint("MissingPermission")
    fun close() {
        writing = false
        main.removeCallbacks(watchdog)
        try {
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        chars = emptyList()
        mtu = 23
    }

    @SuppressLint("MissingPermission")
    fun requestMtu(mtu: Int): Boolean {
        val g = gatt ?: return false
        return g.requestMtu(mtu)
    }

    private val watchdog = Runnable {
        if (!writing) return@Runnable
        if (System.currentTimeMillis() - lastProgressAt >= 3000) {
            finishWrite(false, "写超时：3 秒没有收到 onCharacteristicWrite")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                val name = try { g.device.name } catch (e: SecurityException) { null }
                log("已连接：${name ?: "(无名)"} ${g.device.address}")
                main.post { listener?.onConnected(name, g.device.address) }
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                val ok = g.discoverServices()
                log("discoverServices() = $ok")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("连接断开 status=$status（0=正常 8=超时 19=对端终止 133=常见 Android 异常）")
                writing = false
                main.removeCallbacks(watchdog)
                try {
                    g.close()
                } catch (_: Exception) {
                }
                if (gatt === g) gatt = null
                chars = emptyList()
                mtu = 23
                main.post { listener?.onDisconnected() }
            } else if (status != BluetoothGatt.GATT_SUCCESS) {
                log("连接异常 status=$status newState=$newState")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("服务发现失败 status=$status")
                return
            }
            val list = mutableListOf<CharInfo>()
            log("———— 服务 / 特征 ————")
            for (s in g.services) {
                log("SERVICE ${s.uuid}")
                for (c in s.characteristics) {
                    val info = CharInfo(s.uuid, c)
                    list.add(info)
                    log("  CHAR ${c.uuid}  [${info.propText()}]")
                    for (d in c.descriptors) log("    DESC ${d.uuid}")
                }
            }
            chars = list
            log("共 ${g.services.size} 个服务，${list.size} 个特征")
            val mtuRequested = g.requestMtu(247)
            log("请求 MTU=247 → $mtuRequested")
            main.post { listener?.onServices(list) }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            this@BleProbe.mtu = mtu
            log("MTU = $mtu (status=$status)，单包有效载荷约 ${mtu - 3} 字节")
            main.post { listener?.onMtuChanged(mtu) }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            log("CCCD 写入 ${descriptor.characteristic.uuid} status=$status")
        }

        // API < 33
        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < 33) {
                onNotify(c.uuid, c.value ?: ByteArray(0))
            }
        }

        // API >= 33
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            onNotify(c.uuid, value)
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            log("读 ${c.uuid} status=$status: ${Hex.encode(value)}")
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (Build.VERSION.SDK_INT < 33) {
                log("读 ${c.uuid} status=$status: ${Hex.encode(c.value ?: ByteArray(0))}")
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (!writing || c.uuid != writeChar?.uuid) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                finishWrite(false, "写失败 status=$status")
                return
            }
            writeOffset += lastChunkLen
            val total = writeData.size
            main.removeCallbacks(watchdog)
            main.post { listener?.onWriteProgress(writeOffset, total, false, true, "") }
            if (writeOffset >= total) {
                finishWrite(true, "发送完成：$total 字节")
                return
            }
            main.postDelayed({ doWrite() }, writeGapMs)
        }
    }

    private fun onNotify(uuid: UUID, value: ByteArray) {
        log("← $uuid  ${value.size}B  ${Hex.encode(value)}" +
                if (value.all { it.toInt() and 0xFF in 32..126 }) "  |${Hex.ascii(value)}|" else "")
    }

    // ---------------- 订阅 / 读取 ----------------

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun enableNotify(info: CharInfo): Boolean {
        val g = gatt ?: return false
        val c = info.characteristic
        if (!g.setCharacteristicNotification(c, true)) {
            log("setCharacteristicNotification 失败：${c.uuid}")
            return false
        }
        val cccd = c.getDescriptor(CCCD_UUID)
        if (cccd == null) {
            log("该特征没有 CCCD，可能不用订阅：${c.uuid}")
            return true
        }
        val value = if (info.onlyIndicate)
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        else
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
        } else {
            cccd.value = value
            g.writeDescriptor(cccd)
        }
        log("订阅 ${c.uuid} → ${if (ok) "已发起" else "失败"}")
        return ok
    }

    @SuppressLint("MissingPermission")
    fun read(info: CharInfo): Boolean {
        val g = gatt ?: return false
        val ok = g.readCharacteristic(info.characteristic)
        log("读请求 ${info.uuid} → $ok")
        return ok
    }

    // ---------------- 分片写 ----------------

    @SuppressLint("MissingPermission")
    fun send(
        char: BluetoothGattCharacteristic,
        data: ByteArray,
        chunk: Int,
        withResponse: Boolean,
        gapMs: Long
    ): Boolean {
        if (gatt == null) { log("还没连上，无法发送"); return false }
        if (writing) { log("上一笔传输还没结束"); return false }
        if (data.isEmpty()) { log("数据为空"); return false }
        writeChar = char
        writeData = data
        writeChunk = chunk.coerceIn(1, 512)
        writeWithResponse = withResponse
        writeGapMs = gapMs.coerceIn(0, 500)
        writeOffset = 0
        writing = true
        log("开始发送 ${data.size}B → ${char.uuid}，分片 ${writeChunk}B，" +
                (if (withResponse) "带响应" else "无响应") + "，间隔 ${writeGapMs}ms")
        doWrite()
        return true
    }

    fun cancelWrite() {
        if (!writing) return
        finishWrite(false, "手动取消")
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun doWrite() {
        val g = gatt ?: return
        val c = writeChar ?: return
        if (writeOffset >= writeData.size) {
            finishWrite(true, "发送完成：${writeData.size} 字节")
            return
        }
        val end = minOf(writeOffset + writeChunk, writeData.size)
        val slice = writeData.copyOfRange(writeOffset, end)
        lastChunkLen = slice.size
        val type = if (writeWithResponse)
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        else
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE

        val issued = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, slice, type) == BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = type
            c.value = slice
            g.writeCharacteristic(c)
        }

        if (!issued) {
            finishWrite(false, "writeCharacteristic 返回 false（特征不可写 / 链路忙 / GATT 被占用）")
            return
        }
        lastProgressAt = System.currentTimeMillis()
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, 3000)
    }

    private fun finishWrite(ok: Boolean, note: String) {
        writing = false
        main.removeCallbacks(watchdog)
        log(note)
        val sent = writeOffset
        val total = writeData.size
        main.post { listener?.onWriteProgress(sent, total, true, ok, note) }
        writeChar = null
    }

    companion object {
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
