package com.stackv.ble

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanResult
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 探针主界面。所有 GATT 回调都可能在 binder 线程，统一用 runOnUiThread 回主线程。
 */
class MainActivity : Activity(), BleProbe.Listener {

    private lateinit var probe: BleProbe

    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var deviceSpinner: Spinner
    private lateinit var charSpinner: Spinner
    private lateinit var filterInput: EditText
    private lateinit var mtuInput: EditText
    private lateinit var chunkInput: EditText
    private lateinit var gapInput: EditText
    private lateinit var hexInput: EditText
    private lateinit var fileLabel: TextView
    private lateinit var progressLabel: TextView

    private var devices: List<ScanResult> = emptyList()
    private var chars: List<CharInfo> = emptyList()
    private var fileBytes: ByteArray? = null
    private var fileName = ""
    private var logLines = 0
    private var fileWriter: BufferedWriter? = null
    private var logFile: File? = null

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        probe = BleProbe(this)
        probe.listener = this
        setContentView(buildUi())
        initLogFile()
        ensurePerms()
    }

    override fun onDestroy() {
        super.onDestroy()
        probe.close()
        try {
            fileWriter?.close()
        } catch (_: Exception) {
        }
    }

    // ---------------- UI ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun input(hint: String, value: String): EditText = EditText(this).apply {
        this.hint = hint
        setText(value)
        textSize = 13f
        setSingleLine(true)
        setPadding(dp(6), 0, dp(6), 0)
    }

    private fun button(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 12f
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(8), 0, dp(8), 0)
        setOnClickListener { onClick() }
    }

    private fun rowOf(vararg items: Pair<View, Float>): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) }
        }
        for ((v, w) in items) {
            val lp = LinearLayout.LayoutParams(if (w > 0f) 0 else WRAP, WRAP)
            if (w > 0f) lp.weight = w
            lp.rightMargin = dp(4)
            row.addView(v, lp)
        }
        return row
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(8))
            setBackgroundColor(Color.WHITE)
        }

        root.addView(TextView(this).apply {
            text = "StackV · BLE 探针 v0.1 — 扫描 → 连接 → 特征 → 订阅 → 发包"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#111111"))
        })

        filterInput = input("设备名过滤（可空，如 WATCH）", "")
        root.addView(rowOf(
            filterInput to 1f,
            button("扫描") {
                if (ensurePerms() && ensureAdapterOn()) {
                    probe.startScan(filterInput.text.toString())
                }
            } to 0f,
            button("停止") { probe.stopScan() } to 0f
        ))

        deviceSpinner = Spinner(this)
        root.addView(deviceSpinner, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })

        mtuInput = input("MTU", "247").apply { inputType = InputType.TYPE_CLASS_NUMBER }
        root.addView(rowOf(
            button("连接") { connectSelected() } to 0f,
            button("断开") { probe.disconnect() } to 0f,
            mtuInput to 1f,
            button("设MTU") {
                if (ensurePerms()) {
                    probe.requestMtu(mtuInput.text.toString().toIntOrNull() ?: 247)
                }
            } to 0f
        ))

        charSpinner = Spinner(this)
        root.addView(charSpinner, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })

        root.addView(rowOf(
            button("订阅全部") { subscribeAll() } to 1f,
            button("订阅选中") { selectedInfo()?.let { probe.enableNotify(it) } } to 1f,
            button("读选中") { selectedInfo()?.let { probe.read(it) } } to 1f
        ))

        fileLabel = TextView(this).apply {
            text = "未选择文件"
            textSize = 12f
            setTextColor(Color.parseColor("#666666"))
        }
        root.addView(rowOf(
            button("选择文件") { pickFile() } to 0f,
            fileLabel to 1f
        ))

        chunkInput = input("分片字节", "240").apply { inputType = InputType.TYPE_CLASS_NUMBER }
        gapInput = input("间隔ms", "15").apply { inputType = InputType.TYPE_CLASS_NUMBER }
        root.addView(rowOf(
            chunkInput to 1f,
            gapInput to 1f,
            button("发送文件") { sendFile() } to 0f
        ))

        hexInput = input("HEX 指令，如 01 02 FF", "")
        root.addView(rowOf(
            hexInput to 1f,
            button("发HEX") { sendHex() } to 0f
        ))

        progressLabel = TextView(this).apply {
            text = "—"
            textSize = 12f
            setTextColor(Color.parseColor("#666666"))
        }
        root.addView(progressLabel)

        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextColor(Color.parseColor("#E8E8E8"))
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setTextIsSelectable(true)
        }
        logScroll = ScrollView(this).apply { addView(logView) }
        root.addView(logScroll, LinearLayout.LayoutParams(MATCH, 0).apply {
            weight = 1f
            topMargin = dp(8)
        })

        root.addView(rowOf(
            button("清空日志") { clearLog() } to 1f,
            button("日志路径") { toast(logFile?.absolutePath ?: "无") } to 1f
        ))

        return root
    }

    // ---------------- 权限与蓝牙状态 ----------------

    private fun requiredPerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun ensurePerms(): Boolean {
        val missing = requiredPerms().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return true
        requestPermissions(missing.toTypedArray(), REQ_PERM)
        return false
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM) {
            val granted = grantResults.isNotEmpty() &&
                    grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            append(if (granted) "蓝牙权限已授予" else "蓝牙权限被拒绝，扫描/连接会失败")
        }
    }

    @SuppressLint("MissingPermission")
    private fun ensureAdapterOn(): Boolean {
        val a = probe.adapter
        if (a == null) {
            append("本机没有蓝牙适配器")
            return false
        }
        if (a.isEnabled) return true
        append("蓝牙未开启，正在请求打开…")
        try {
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE)
        } catch (e: Exception) {
            append("无法请求打开蓝牙：${e.message}")
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private fun connectSelected() {
        if (!ensurePerms()) return
        if (!ensureAdapterOn()) return
        val pos = deviceSpinner.selectedItemPosition
        val r = devices.getOrNull(pos)
        if (r == null) {
            append("先扫描并在列表里选一个设备")
            return
        }
        probe.connect(r.device)
    }

    // ---------------- 列表 ----------------

    private var lastDeviceKey = ""

    @SuppressLint("MissingPermission")
    override fun onScanResults(list: List<ScanResult>) {
        val key = list.joinToString("|") { it.device.address }
        if (key == lastDeviceKey) return
        lastDeviceKey = key
        runOnUiThread {
            devices = list
            val labels = list.map { r ->
                val n = r.scanRecord?.deviceName
                    ?: runCatching { r.device.name }.getOrNull() ?: "?"
                "$n   ${r.rssi}dBm   ${r.device.address}"
            }
            val keep = deviceSpinner.selectedItemPosition
            deviceSpinner.adapter = ArrayAdapter(
                this, android.R.layout.simple_spinner_item, labels
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            if (keep in labels.indices) deviceSpinner.setSelection(keep)
        }
    }

    override fun onServices(list: List<CharInfo>) {
        runOnUiThread {
            chars = list
            charSpinner.adapter = ArrayAdapter(
                this, android.R.layout.simple_spinner_item, list.map { it.toString() }
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            val idx = list.indexOfFirst { it.canWrite }
            if (idx >= 0) {
                charSpinner.setSelection(idx)
                append("默认选中第 ${idx + 1} 个可写特征：${list[idx].uuid}")
            }
        }
    }

    private fun selectedInfo(): CharInfo? {
        val pos = charSpinner.selectedItemPosition
        val info = chars.getOrNull(pos)
        if (info == null) append("还没有特征，请先连接手表")
        return info
    }

    // ---------------- 操作 ----------------

    private fun subscribeAll() {
        if (chars.isEmpty()) {
            append("还没有特征，请先连接手表")
            return
        }
        val targets = chars.filter { it.canNotify }
        append("准备订阅 ${targets.size} 个通知特征")
        targets.forEach { probe.enableNotify(it) }
    }

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(i, REQ_FILE)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        try {
            val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            fileBytes = bytes
            fileName = queryName(uri)
            fileLabel.text = "$fileName   ${bytes.size}B"
            append("已载入 $fileName，${bytes.size} 字节，前 32B：${Hex.encode(bytes.copyOf(minOf(32, bytes.size)))}")
        } catch (e: Exception) {
            append("读取文件失败：${e.message}")
        }
    }

    private fun queryName(uri: Uri): String {
        var name = uri.lastPathSegment ?: "file"
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) name = c.getString(i)
            }
        } catch (_: Exception) {
        }
        return name
    }

    private fun sendFile() {
        val info = selectedInfo() ?: return
        val data = fileBytes
        if (data == null) {
            append("先点「选择文件」载入要发的文件")
            return
        }
        if (!info.canWrite) {
            append("选中的特征不可写：${info.uuid}")
            return
        }
        val chunk = chunkInput.text.toString().toIntOrNull() ?: 240
        val gap = gapInput.text.toString().toLongOrNull() ?: 15L
        probe.send(info.characteristic, data, chunk, info.preferResponse, gap)
    }

    private fun sendHex() {
        val info = selectedInfo() ?: return
        val data = Hex.parse(hexInput.text.toString())
        if (data == null) {
            append("HEX 格式不对，需要偶数位十六进制，如 01 02 FF")
            return
        }
        probe.send(info.characteristic, data, data.size, info.preferResponse, 0L)
    }

    // ---------------- BleProbe.Listener ----------------

    override fun log(msg: String) {
        runOnUiThread { append(msg) }
    }

    override fun onConnected(name: String?, address: String) {
        runOnUiThread { append("连接成功：${name ?: "(无名)"}") }
    }

    override fun onDisconnected() {
        runOnUiThread { append("已断开，可重新扫描连接") }
    }

    override fun onWriteProgress(
        sent: Int,
        total: Int,
        done: Boolean,
        ok: Boolean,
        note: String
    ) {
        runOnUiThread {
            progressLabel.text = if (done) {
                "${if (ok) "完成" else "失败"}：$sent/$total  $note"
            } else {
                val pct = if (total > 0) sent * 100 / total else 0
                "发送中 $sent/$total ($pct%)"
            }
        }
    }

    // ---------------- 日志 ----------------

    private fun initLogFile() {
        try {
            val dir = getExternalFilesDir(null) ?: filesDir
            val f = File(dir, "ble-${System.currentTimeMillis()}.log")
            logFile = f
            fileWriter = BufferedWriter(FileWriter(f, true))
            append("日志文件：${f.absolutePath}")
        } catch (e: Exception) {
            append("日志文件不可用：${e.message}")
        }
    }

    private fun append(line: String) {
        val full = "${timeFmt.format(Date())}  $line"
        logView.append("$full\n")
        logLines++
        if (logLines > 1200) {
            val t = logView.text.toString()
            val half = t.substring(t.length / 2)
            logView.setText(half)
            logLines = half.count { it == '\n' }
        }
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        try {
            fileWriter?.run {
                write(full)
                newLine()
                flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun clearLog() {
        logView.setText("")
        logLines = 0
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        append(msg)
    }

    companion object {
        private const val REQ_PERM = 1
        private const val REQ_FILE = 2
        private const val REQ_ENABLE = 3
    }
}
